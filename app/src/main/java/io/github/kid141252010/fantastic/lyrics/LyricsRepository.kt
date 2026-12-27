package io.github.kid141252010.fantastic.lyrics

import android.util.LruCache
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.NetworkCoordinator
import io.github.kid141252010.fantastic.data.AppleLyricsOptions
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.SourceStatus
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.localization.AppLanguages
import io.github.kid141252010.fantastic.playback.DownloadStatus
import io.github.kid141252010.fantastic.playback.OfflineDownload
import io.github.kid141252010.fantastic.playback.OfflineDownloadSelection
import io.github.kid141252010.fantastic.playback.mediaId
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class LyricObserver(
    val diagnostic: (String) -> Unit,
    val result: (String, Int, Exception?) -> Unit,
    val decision: (String, Int) -> Unit,
    val direct: (DirectLyricResolution?) -> Unit,
    val publish: (CachedLyrics, ParsedLyrics?) -> Unit,
)

/** One automatic lookup per recording and configuration, shared by playback and downloads. */
internal class LyricsRepository(private val app: FantasticApp) {
    private val scope = MainScope()
    private val prefs = app.prefs
    private val downloads = app.downloads
    private val cache = LyricsCache(app) { it in downloads.lyricTargets.value }
    private val fetcher = LyricsFetcher(app.api, app.apple, app.netease, prefs)
    private val options = MutableStateFlow(currentOptions())
    private val active = mutableMapOf<String, Lookup>()
    private val checked = LruCache<String, Long>(128)
    val selectionState get() = downloads.selection
    val appleOptions get() = options.value

    fun directBackup(diagnostic: (String) -> Unit) = fetcher.directBackup(diagnostic)

    private fun currentOptions() = AppleLyricsOptions(AppLanguages.effective(app).tag, prefs.appleLyricsScript)

    fun refreshOptions() {
        options.value = currentOptions()
    }

    fun country(track: Track?, fileId: String?): String? {
        val record = fileId?.let { downloads.lyricTargets.value[it] }
        return track?.country.normalizedAppleCountry()
            ?: record?.takeIf { it.track.mediaId == track?.mediaId }?.storefront.normalizedAppleCountry()
            ?: prefs.storefront.normalizedAppleCountry()
    }

    suspend fun manual(
        key: String,
        selection: ManualLyricSelection,
        direct: DirectLyricBackup,
        current: () -> Boolean,
    ): CachedLyrics? {
        val cacheKey = "$key\u0000${selection.platform}:${selection.platformId}\u0000${selection.secondaryId}"
        val cached = cache.find(cacheKey)
        if (cached != null) {
            withContext(Dispatchers.Default) { LyricTextWrapEngine.prepare(cached.song) }
            return cached
        }
        if (!current() || !NetworkCoordinator.isAvailable) return null
        val parsed = direct.fetchBySelection(selection) ?: return null
        val value = CachedLyrics(parsed.source, parsed.song, savedAt = System.currentTimeMillis())
        if (current()) cache.store(cacheKey, value)
        return value
    }

    private fun selection() = OfflineDownloadSelection(app.appleRuntime.state.value.accountKey,
        prefs.serverState.value, prefs.storefront)

    private fun matches(record: OfflineDownload, selected: OfflineDownloadSelection): Boolean =
        record.track.source != Source.Apple || selected.copy(storefront = record.storefront).matches(record, record.track) ||
            record.appleSourceKey == null && record.appleAccountKey.isNullOrBlank() && selected.accountKey == null &&
            SourceStatus.normalizeBaseUrl(record.server) == SourceStatus.normalizeBaseUrl(selected.server.baseUrl)

    fun start() {
        scope.launch {
            cache.prune()
            var previous = emptySet<String>()
            downloads.lyricTargets.collect { entries ->
                for (id in previous) if (id !in entries) cache.remove(id)
                previous = entries.keys
            }
        }
        scope.launch {
            combine(downloads.selection, options, NetworkCoordinator.available) { selected, _, online ->
                selected to online
            }.collectLatest { (selected, online) ->
                coroutineScope {
                    suspend fun fill(entry: OfflineDownload) {
                        val id = entry.fileId
                        if (id !in downloads.lyricTargets.value || !matches(entry, selected)) return
                        if (selected != selection()) return
                        val region = if (entry.track.source == Source.Apple) country(entry.track, id) else null
                        load(entry.track, region, id, observer = null, online = online) {
                            id in downloads.lyricTargets.value && selected == downloads.selection.value
                        }
                    }

                    // One serial backlog. New transfers need not wait for the old library.
                    val initial = downloads.lyricTargets.value
                    launch {
                        for (entry in initial.values) if (entry.status == DownloadStatus.Ready) fill(entry)
                    }
                    val slots = Semaphore(2)
                    var known: Set<String> = initial.filterValues { it.status == DownloadStatus.Ready }.keys
                    downloads.lyricTargets.collect { entries ->
                        for ((id, entry) in entries) if (id !in known) {
                            launch { slots.withPermit { fill(entry) } }
                        }
                        known = entries.keys
                    }
                }
            }
        }
    }

    private class Subscriber(val fileId: String?, val observer: LyricObserver?, val current: () -> Boolean)

    suspend fun load(
        track: Track,
        country: String?,
        fileId: String?,
        observer: LyricObserver?,
        online: Boolean = NetworkCoordinator.isAvailable,
        isCurrent: () -> Boolean,
    ) {
        val selected = selection()
        val apple = track.source == Source.Apple
        val options = if (apple) appleOptions else AppleLyricsOptions.DEFAULT
        val kind = track.source.mediaPrefix
        val server = SourceStatus.normalizeBaseUrl(selected.server.baseUrl).orEmpty()
        val account = selected.accountKey?.takeIf { apple }
        val namespace = if (account != null) "device:$account\u0000$server" else server
        val key = "api-lb-primary-parallel-v1\u0000$namespace\u0000${country.orEmpty()}\u0000$kind\u0000${track.id}\u0000${options.language}\u0000${options.script}\u0000$apple"
        val id = if (fileId != null) downloads.lyricTargets.value[fileId]?.takeIf {
            it.track.mediaId == track.mediaId && matches(it, selected)
        }?.fileId else downloads.preferred(downloads.entries.value, track)?.fileId?.takeIf {
            it in downloads.lyricTargets.value
        }
        if (observer == null && (id == null || cache.hasDownload(key, id) || !isCurrent())) return
        val subscriber = Subscriber(id, observer) {
            isCurrent() && selected.server == prefs.serverState.value &&
                (!apple || account == app.appleRuntime.state.value.accountKey && options == appleOptions)
        }
        val lookup = active[key]?.takeIf { it.current() && it.job.isActive && it.online == online }
            ?: Lookup(track, country, options, key, online).also { active[key] = it }
        lookup.subscribers.add(subscriber)
        try {
            // A download can join after the first result was published but before other sources finish.
            val replay = lookup.latest
            if (replay != null && subscriber.current()) {
                if (observer != null) observer.publish(replay, null)
                else if (id != null) cache.store(key, replay, id, onlyIfMissing = true)
            }
            lookup.job.join()
        } finally {
            lookup.subscribers.remove(subscriber)
            if (lookup.subscribers.isEmpty()) {
                active.remove(key, lookup)
                lookup.job.cancel()
            }
        }
    }

    private inner class Lookup(
        val track: Track,
        val country: String?,
        val options: AppleLyricsOptions,
        val key: String,
        val online: Boolean,
    ) {
        val subscribers = mutableListOf<Subscriber>()
        val job = scope.launch(start = CoroutineStart.LAZY) { resolve() }
        var latest: CachedLyrics? = null
        private var directKey: String? = null
        private val observer get() = subscribers.firstOrNull { it.observer != null && it.current() }?.observer
        fun current() = subscribers.any { it.current() }

        private suspend fun save(lyrics: CachedLyrics, streaming: Boolean) {
            if (!current()) return
            if (streaming && subscribers.none { it.fileId != null && it.current() }) cache.store(key, lyrics)
            if (subscribers.none { it.fileId != null && it.current() }) return
            val saved = hashSetOf<String>()
            while (current()) {
                val id = subscribers.firstOrNull { it.fileId != null && it.fileId !in saved && it.current() }?.fileId ?: break
                cache.store(key, lyrics, id)
                saved.add(id)
            }
        }

        private suspend fun resolve() {
            val id = subscribers.firstNotNullOfOrNull { it.fileId }
            val offline = id?.let { cache.find(key, it) }
            val cached = offline ?: cache.find(key)
            if (!current()) return
            fun publishCached(value: CachedLyrics) {
                latest = value
                observer?.publish(value, null)
            }
            if (cached != null) {
                if (observer != null) withContext(Dispatchers.Default) { LyricTextWrapEngine.prepare(cached.song) }
                if (offline == null) save(cached, streaming = false)
                val age = System.currentTimeMillis() - maxOf(cached.savedAt, checked.get(key) ?: 0L)
                if (!online || observer == null || age in 0 until REFRESH_COOLDOWN_MS) {
                    publishCached(cached)
                    return
                }
            }
            if (!online || !current()) return
            val direct = directBackup { observer?.diagnostic(it) }
            val loader = LyricsSourceLoader(
                timeoutMs = app.api.client.callTimeoutMillis.toLong(),
                request = { source ->
                    fetcher.requestCandidate(source, track, options, country, direct) { resolution ->
                        directKey = resolution?.winner?.let { "${it.platform}:${it.platformId}" }
                        observer?.direct(resolution)
                    }
                },
                report = { source, result, error -> observer?.result(source, result, error) },
                reportDecision = { source, decision -> observer?.decision(source, decision) },
                rank = { source, song -> lyricFormatRank(effectiveLyricFormat(declaredLyricFormat(source), song)) },
            )
            val accept: suspend (ParsedLyrics) -> Unit = { parsed ->
                val value = CachedLyrics(parsed.source, parsed.song, savedAt = System.currentTimeMillis(),
                    candidateKey = directKey.takeIf { parsed.source.endsWith("Direct") })
                latest = value
                observer?.publish(value, parsed)
                save(value, streaming = observer != null)
            }
            if (track.source == Source.Apple) loader.loadApple(cached, ::publishCached, accept, ::current)
            else loader.loadProvider(track.source.mediaPrefix, cached, ::publishCached, accept, ::current)
            if (current() && latest != null) checked.put(key, System.currentTimeMillis())
        }
    }

    /** 仲裁用的声明格式；与直连层内部选候选用同一套阶梯，缺逐词时间的按逐行计。 */
    private fun declaredLyricFormat(source: String): String = when (source) {
        "1412", "community", "AMLL", "apple" -> "ttml"
        "qq", "qqDirect" -> "qrc"
        "ncm", "ncmDirect" -> "yrc"
        else -> ""
    }
    private companion object {
        const val REFRESH_COOLDOWN_MS = 5L * 60 * 1000
    }
}
