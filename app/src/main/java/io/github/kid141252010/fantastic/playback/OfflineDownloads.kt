package io.github.kid141252010.fantastic.playback

import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.R
import android.content.Context
import android.content.Intent
import android.util.AtomicFile
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.FantasticServerConfig
import io.github.kid141252010.fantastic.data.SourceStatus
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.FantasticApp
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import io.github.kid141252010.fantastic.data.compatibleLibraryCountries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal enum class DownloadStatus {
    Queued, Downloading, Ready, Failed, Cancelled;

    val label: String get() = AppText.get(when (this) {
        Queued -> R.string.backend_download_status_queued
        Downloading -> R.string.backend_download_status_downloading
        Ready -> R.string.backend_download_status_ready
        Failed -> R.string.backend_download_status_failed
        Cancelled -> R.string.backend_download_status_cancelled
    })
}

@Serializable
internal data class OfflineDownload(
    val track: Track,
    val fileId: String,
    val server: String,
    val storefront: String,
    val quality: String,
    val status: DownloadStatus = DownloadStatus.Queued,
    val percent: Int? = null,
    val error: String? = null,
    val appleAccountKey: String? = null,
    val completedAt: Long = 0L,
) {
    val appleSourceKey: PlaybackCacheKey? get() = if (track.source != Source.Apple) null
        else appleAccountKey?.takeIf(String::isNotBlank)?.let { PlaybackCacheKey.device(it, storefront, track.id) }
            ?: if (appleAccountKey.isNullOrBlank()) PlaybackCacheKey.from(server, storefront, Source.Apple, track.id) else null

    // Operation IDs name a record, not just a song: legacy duplicates and other sources cannot be removed accidentally.
    val key: String get() = if (track.source != Source.Apple) track.mediaId else appleSourceKey?.let {
        "${it.appleAccountKey?.let { account -> "device:$account" } ?: "server:${it.server}"}:${it.storefront}:${track.mediaId}:$fileId"
    } ?: "legacy:$fileId"
}

/** Generation belongs to an attempt, never to the persistent file/source key. */
internal data class OfflineDownloadSelection(
    val accountKey: String?,
    val server: FantasticServerConfig,
    val storefront: String,
) {
    fun keyFor(track: Track): PlaybackCacheKey? {
        if (track.source != Source.Apple) return null
        val region = track.country.normalizedAppleCountry() ?: storefront.normalizedAppleCountry() ?: return null
        return if (accountKey != null) PlaybackCacheKey.device(accountKey, region, track.id)
        else PlaybackCacheKey.from(server.baseUrl, region, Source.Apple, track.id)
    }

    fun matches(entry: OfflineDownload, track: Track): Boolean = entry.track.mediaId == track.mediaId &&
        (track.source != Source.Apple || entry.appleSourceKey != null && entry.appleSourceKey == keyFor(track))
}


internal data class OfflineAudio(val file: File, val quality: String, val fileId: String, val storefront: String)

internal interface OfflineAudioPin : AutoCloseable {
    val audio: OfflineAudio
    fun acquire(): OfflineAudioLease?
}

internal interface OfflineAudioLease : AutoCloseable {
    val file: File
}

/** Durable files are separate from the evictable streaming cache. One worker owns the active file. */
internal class OfflineDownloads(private val context: Context, private val prefs: Prefs, private val transfer: AudioFileTransfer) {
    private val directory = File(context.noBackupFilesDir, "offline-audio")
    private val index = AtomicFile(File(directory, "downloads.json"))
    private val json = Json { ignoreUnknownKeys = true }
    private val state = MutableStateFlow(load())
    val entries = state.asStateFlow()
    private fun lyricTargets(entries: List<OfflineDownload>) = entries.asSequence()
        .filter { it.status == DownloadStatus.Downloading || it.status == DownloadStatus.Ready }
        .associateBy { it.fileId }
    private val targets = MutableStateFlow(lyricTargets(state.value))
    val lyricTargets = targets.asStateFlow()
    private val updates = Channel<List<OfflineDownload>>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lifetimeLock = Any()
    private val lifetimes = mutableMapOf<String, FileLifetime>()
    private val active = mutableMapOf<String, Job>()
    private val queuedSelections = mutableMapOf<String, OfflineDownloadSelection>()
    private var workerRunning = false
    private val app get() = context.applicationContext as FantasticApp
    private val runtime get() = app.appleRuntime
    private fun selectionNow() = OfflineDownloadSelection(runtime.state.value.accountKey,
        prefs.serverState.value, prefs.storefront)
    val selection = combine(runtime.state, prefs.serverState, prefs.storefrontState) { snapshot, server, storefront ->
        OfflineDownloadSelection(snapshot.accountKey, server, storefront)
    }.stateIn(scope, SharingStarted.Eagerly, selectionNow())
    val currentEntries = combine(state, selection) { entries, selected ->
        val current = LinkedHashMap<String, OfflineDownload>()
        val region = selected.storefront.normalizedAppleCountry()
        for (entry in entries) {
            if (entry.track.source == Source.Apple && (entry.appleSourceKey?.storefront != region ||
                entry.appleSourceKey == null || !selected.matches(entry, entry.track))) continue
            val previous = current[entry.track.mediaId]
            if (previous == null || entry.status == DownloadStatus.Ready && previous.status != DownloadStatus.Ready ||
                entry.status == previous.status && entry.storefront == selected.storefront) current[entry.track.mediaId] = entry
        }
        current.values.toList()
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    fun canDownload(source: Source): Boolean = source != Source.Apple || selectionNow().let {
        it.accountKey != null || SourceStatus.normalizeBaseUrl(it.server.baseUrl) != null
    }

    fun canDownload(track: Track): Boolean = track.source.validSongId(track.id) &&
        (track.source != Source.Apple || selectionNow().keyFor(track) != null)

    fun preferred(entries: List<OfflineDownload>, track: Track): OfflineDownload? {
        val selected = selectionNow()
        var candidate: OfflineDownload? = null
        for (entry in entries) {
            if (!selected.matches(entry, track)) continue
            if (candidate == null || entry.status == DownloadStatus.Ready && candidate.status != DownloadStatus.Ready)
                candidate = entry
        }
        return candidate
    }

    fun canRetry(entry: OfflineDownload): Boolean = entry.status in setOf(DownloadStatus.Failed, DownloadStatus.Cancelled) &&
        canDownload(entry.track) && selectionNow().matches(entry, entry.track)

    private fun selectionCurrent(job: OfflineDownload, selected: OfflineDownloadSelection): Boolean {
        if (job.track.source != Source.Apple) return true
        val current = selectionNow()
        return selected.matches(job, job.track) && current.matches(job, job.track) &&
            (job.appleSourceKey?.appleAccountKey != null || current.server == selected.server)
    }

    private fun requireSelection(job: OfflineDownload, selected: OfflineDownloadSelection) {
        if (!selectionCurrent(job, selected)) throw IOException(BackendText.appleCacheSourceMismatch)
    }

    private class FileLifetime(val audio: OfflineAudio) {
        var pins = 0
        var leases = 0
        var retired = false
        var deleteQueued = false
    }

    init {
        scope.launch(Dispatchers.IO) {
            for (snapshot in updates) {
                try {
                    val stream = index.startWrite()
                    try {
                        stream.write(json.encodeToString(snapshot).toByteArray(Charsets.UTF_8))
                        index.finishWrite(stream)
                    } catch (error: Exception) {
                        index.failWrite(stream)
                        throw error
                    }
                } catch (error: IOException) {
                    Log.e("FantasticDownloads", "无法保存下载列表", error)
                }
            }
        }
        scope.launch {
            selection.collect {
                state.value.filter { job -> job.track.source == Source.Apple &&
                    job.status in setOf(DownloadStatus.Downloading, DownloadStatus.Queued) &&
                    !selectionCurrent(job, queuedSelections[job.fileId] ?: selectionNow()) }
                    .forEach { cancel(it.key) }
            }
        }
    }
    fun audio(track: Track, requestedQuality: String?): OfflineAudio? = synchronized(lifetimeLock) {
        val job = preferred(state.value, track)
            ?.takeIf { it.status == DownloadStatus.Ready } ?: return@synchronized null
        if (requestedQuality != null && requestedQuality != job.quality &&
            track.source.losslessFallback(requestedQuality) != job.quality) return@synchronized null
        val file = completed(job).takeIf(File::isFile) ?: return@synchronized null
        OfflineAudio(file, job.quality, job.fileId, job.storefront)
    }

    fun recordById(fileId: String): OfflineDownload? =
        if (FILE_ID.matches(fileId)) state.value.firstOrNull { it.fileId == fileId } else null

    /** Only an explicit file selection may access an ambiguous legacy record. */
    fun audioById(fileId: String, track: Track? = null): OfflineAudio? = synchronized(lifetimeLock) {
        val job = recordById(fileId)?.takeIf { it.status == DownloadStatus.Ready } ?: return@synchronized null
        if (track != null && (track.mediaId != job.track.mediaId || track.source == Source.Apple &&
            track.country.normalizedAppleCountry() != null && !compatibleLibraryCountries(track.country, job.storefront)))
            return@synchronized null
        if (job.track.source == Source.Apple && !job.appleAccountKey.isNullOrBlank() &&
            job.appleAccountKey != runtime.state.value.accountKey) return@synchronized null
        val file = completed(job).takeIf(File::isFile) ?: return@synchronized null
        OfflineAudio(file, job.quality, job.fileId, job.storefront)
    }

    fun pin(fileId: String): OfflineAudioPin? = synchronized(lifetimeLock) {
        val audio = audioById(fileId) ?: return@synchronized null
        val lifetime = lifetimes.getOrPut(fileId) { FileLifetime(audio) }
        if (lifetime.retired || lifetime.audio.file != audio.file) return@synchronized null
        lifetime.pins++
        object : OfflineAudioPin {
            private var closed = false
            override val audio = lifetime.audio

            override fun acquire(): OfflineAudioLease? = synchronized(lifetimeLock) {
                if (closed || lifetime.pins <= 0 || lifetimes[fileId] !== lifetime || !lifetime.audio.file.isFile) {
                    return@synchronized null
                }
                lifetime.leases++
                object : OfflineAudioLease {
                    private var leaseClosed = false
                    override val file: File = lifetime.audio.file

                    override fun close() {
                        synchronized(lifetimeLock) {
                            if (leaseClosed) return
                            leaseClosed = true
                            lifetime.leases--
                            deleteRetiredWhenIdle(lifetime)
                        }
                    }
                }
            }

            override fun close() {
                synchronized(lifetimeLock) {
                    if (closed) return
                    closed = true
                    lifetime.pins--
                    deleteRetiredWhenIdle(lifetime)
                }
            }
        }
    }

    fun enqueue(tracks: List<Track>, quality: String? = null) {
        val selected = selectionNow()
        val new = tracks.distinctBy { it.mediaId }.mapNotNull { track ->
            if (!canDownload(track)) return@mapNotNull null
            val old = preferred(state.value, track)
            if (old?.status in setOf(DownloadStatus.Queued, DownloadStatus.Downloading, DownloadStatus.Ready)) return@mapNotNull null
            val requested = quality?.takeIf { q -> track.source.qualities.any { it.id == q } }
                ?: prefs.preferredQuality(track.source)
            val apple = track.source == Source.Apple
            val key = if (apple) selected.keyFor(track) ?: return@mapNotNull null else null
            OfflineDownload(track, UUID.randomUUID().toString(),
                if (apple && key?.appleAccountKey != null) "" else selected.server.baseUrl,
                key?.storefront ?: selected.storefront, requested, appleAccountKey = key?.appleAccountKey)
        }
        if (new.isEmpty()) return
        val replaced = new.mapNotNullTo(hashSetOf()) { preferred(state.value, it.track)?.fileId }
        new.filter { it.track.source == Source.Apple }.forEach { queuedSelections[it.fileId] = selected }
        publish(state.value.filterNot { it.fileId in replaced } + new)
        launchService()
    }

    fun retry(key: String) {
        val job = find(key) ?: return
        if (!canRetry(job)) return
        val selected = selectionNow()
        scope.launch {
            // A cancelled writer must finish closing its file before the same checkpoint can be resumed.
            synchronized(lifetimeLock) { active[job.fileId] }?.cancelAndJoin()
            if (find(key) != job || !canRetry(job)) return@launch
            try { requireSelection(job, selected) } catch (_: IOException) { return@launch }
            queuedSelections[job.fileId] = selected
            update(job.copy(status = DownloadStatus.Queued, error = null, percent = null))
            launchService()
        }
    }

    fun cancel(key: String) {
        val job = find(key) ?: return
        if (job.status !in setOf(DownloadStatus.Queued, DownloadStatus.Downloading)) return
        update(job.copy(status = DownloadStatus.Cancelled, percent = null))
        if (job.status == DownloadStatus.Downloading) synchronized(lifetimeLock) { active[job.fileId]?.cancel() }
    }

    fun remove(key: String) {
        val job = find(key) ?: return
        if (job.status == DownloadStatus.Downloading) synchronized(lifetimeLock) { active[job.fileId]?.cancel() }
        publish(state.value.filterNot { it.fileId == job.fileId })
    }
    fun removeAll(expected: List<OfflineDownload>) {
        if (expected.isEmpty()) return
        val expectedByKey = expected.associateBy(OfflineDownload::key)
        synchronized(lifetimeLock) {
            val current = state.value
            val removedFileIds = current.asSequence().filter { job -> expectedByKey[job.key] == job }
                .onEach { job -> if (job.status == DownloadStatus.Downloading) active[job.fileId]?.cancel() }
                .mapTo(hashSetOf()) { it.fileId }
            if (removedFileIds.isEmpty()) return@synchronized
            publish(current.filterNot { it.fileId in removedFileIds })
        }
    }

    fun failQueued(reason: String) = publish(state.value.map { job ->
        if (job.status == DownloadStatus.Queued) job.copy(status = DownloadStatus.Failed, error = reason) else job
    })

    suspend fun runPending() = coroutineScope {
        val started = synchronized(lifetimeLock) {
            if (workerRunning) false else { workerRunning = true; true }
        }
        if (!started) return@coroutineScope
        val workers = linkedMapOf<String, Pair<OfflineDownload, Job>>()
        try {
            while (true) {
                val activeApple = workers.values.any { it.first.track.source == Source.Apple }
                val queued = state.value.filter { it.status == DownloadStatus.Queued && it.fileId !in workers }
                val next = if (workers.size == 1 && activeApple) queued.firstOrNull { it.track.source == Source.Apple }
                    else queued.firstOrNull()
                val mayStart = next != null && (workers.isEmpty() ||
                    workers.size == 1 && activeApple && next.track.source == Source.Apple)
                if (mayStart) {
                    val job = checkNotNull(next)
                    val worker = launch { transfer(job) }
                    workers[job.fileId] = job to worker
                    synchronized(lifetimeLock) { active[job.fileId] = worker }
                    continue
                }
                val first = workers.entries.firstOrNull() ?: break
                first.value.second.join()
                workers.remove(first.key)
                synchronized(lifetimeLock) {
                    if (active[first.key] === first.value.second) active.remove(first.key)
                }
            }
        } finally {
            synchronized(lifetimeLock) {
                for ((fileId, pair) in workers) if (active[fileId] === pair.second) active.remove(fileId)
                workerRunning = false
            }
        }
    }

    private suspend fun transfer(job: OfflineDownload) {
        val attempt = kotlinx.coroutines.currentCoroutineContext()[Job]
        if (find(job.key)?.status != DownloadStatus.Queued) return
        val selected = queuedSelections.getOrPut(job.fileId) { selectionNow() }
        val partial = File(directory, job.fileId + ".part")
        val lease = "download:${job.fileId}"
        var leased = false
        var authorization: ApplePlaybackAuthorization? = null
        update(job.copy(status = DownloadStatus.Downloading), durable = false)
        try {
            val apple = job.track.source == Source.Apple
            requireSelection(job, selected)
            val appleKey = if (apple) job.appleSourceKey ?: throw IOException(BackendText.appleCacheSourceMismatch) else null
            if (appleKey != null) {
                authorization = if (appleKey.appleAccountKey != null) {
                    // Keep the runtime alive before resolving the immutable download session.
                    runtime.retainLease(lease)
                    leased = true
                    val session = runtime.playbackSession()
                    if (session.accountKey != appleKey.appleAccountKey) throw IOException(BackendText.appleCacheSourceMismatch)
                    ApplePlaybackAuthorization.Device(app, session)
                } else ApplePlaybackAuthorization.Server(app, selected.server)
                requireSelection(job, selected)
                authorization.requireCurrent()
            }
            withContext(Dispatchers.IO) {
                directory.mkdirs()
                if (!apple) partial.delete()
                else if (!partial.exists() && completed(job).isFile && File(partial.path + ".checkpoint").isFile) {
                    Files.move(completed(job).toPath(), partial.toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
            }
            val report: (Int?) -> Unit = { percent ->
                scope.launch {
                    val current = find(job.key)
                    if (attempt?.isActive == true && current?.fileId == job.fileId &&
                        current.status == DownloadStatus.Downloading && current.percent != percent) {
                        update(current.copy(percent = percent), durable = false, progressOnly = true)
                    }
                }
            }
            val info = transfer.transfer(
                FullAudioRequest(job.track, job.server, job.storefront, job.quality, MAX_AUDIO_BYTES,
                    appleSegmentPriority = AppleSegmentPriority.Download, appleKey = appleKey,
                    appleAuthorization = authorization),
                partial,
                reserve = {},
                progress = report,
            )
            requireSelection(job, selected)
            authorization?.requireCurrent()
            withContext(Dispatchers.IO) {
                Files.move(partial.toPath(), completed(job).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            requireSelection(job, selected)
            authorization?.requireCurrent()
            updateActive(job.copy(quality = info.quality, status = DownloadStatus.Ready, percent = 100,
                completedAt = System.currentTimeMillis()))
        } catch (error: CancellationException) {
            updateActive(job.copy(status = DownloadStatus.Failed, error = BackendText.downloadInterrupted))
            throw error
        } catch (error: Exception) {
            updateActive(job.copy(status = DownloadStatus.Failed, error = error.localizedMessage?.take(200) ?: BackendText.downloadFailed))
        } finally {
            val saved = find(job.key)?.let { it.fileId == job.fileId && it.status == DownloadStatus.Ready } == true
            try {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    val current = find(job.key)
                    val keepCheckpoint = job.track.source == Source.Apple && current?.fileId == job.fileId && !saved
                    if (keepCheckpoint && !partial.exists() && completed(job).isFile) {
                        Files.move(completed(job).toPath(), partial.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    }
                    if (!keepCheckpoint) {
                        partial.delete()
                        File(partial.path + ".checkpoint").delete()
                    }
                    if (!saved) completed(job).delete()
                }
            } finally { if (leased) runtime.releaseLease(lease) }
        }
    }

    private fun launchService() {
        try { ContextCompat.startForegroundService(context, Intent(context, OfflineDownloadService::class.java)) }
        catch (_: IllegalStateException) { failQueued(BackendText.systemDownloadRetry) }
    }

    private fun find(key: String) = state.value.firstOrNull { it.key == key }
    private fun updateActive(job: OfflineDownload) {
        val existing = find(job.key)
        if (existing?.fileId == job.fileId && existing.status == DownloadStatus.Downloading) update(job)
    }
    private fun update(job: OfflineDownload, durable: Boolean = true, progressOnly: Boolean = false) =
        publish(state.value.map { if (it.fileId == job.fileId) job else it }, durable, progressOnly)

    private fun publish(list: List<OfflineDownload>, durable: Boolean = true, progressOnly: Boolean = false) {
        synchronized(lifetimeLock) {
            val old = state.value
            val retained = list.asSequence().filter { it.status == DownloadStatus.Ready }.mapTo(hashSetOf()) { it.fileId }
            old.filter { it.status == DownloadStatus.Ready && it.fileId !in retained }.forEach(::retireLocked)
            state.value = list
            if (!progressOnly) targets.value = lyricTargets(list)
            val fileIds = list.mapTo(hashSetOf()) { it.fileId }
            queuedSelections.keys.retainAll(fileIds)
            old.filter { it.fileId !in fileIds && it.status != DownloadStatus.Ready }.forEach { removed ->
                scope.launch(Dispatchers.IO) {
                    val running = synchronized(lifetimeLock) { active[removed.fileId] }
                    running?.join()
                    File(directory, removed.fileId + ".part").delete()
                    File(directory, removed.fileId + ".part.checkpoint").delete()
                }
            }
            if (durable) updates.trySend(list)
        }
    }

    private fun retireLocked(job: OfflineDownload) {
        val fileId = job.fileId
        val lifetime = lifetimes.getOrPut(fileId) {
            FileLifetime(OfflineAudio(completed(job), job.quality, fileId, job.storefront))
        }
        lifetime.retired = true
        deleteRetiredWhenIdle(lifetime)
    }

    private fun deleteRetiredWhenIdle(lifetime: FileLifetime) {
        if (!lifetime.retired || lifetime.pins != 0 || lifetime.leases != 0 || lifetime.deleteQueued) return
        lifetime.deleteQueued = true
        scope.launch(Dispatchers.IO) {
            val removed = !lifetime.audio.file.exists() || lifetime.audio.file.delete()
            synchronized(lifetimeLock) {
                if (lifetimes[lifetime.audio.fileId] !== lifetime) return@synchronized
                if (removed) lifetimes.remove(lifetime.audio.fileId)
                else {
                    lifetime.deleteQueued = false
                    Log.w("FantasticDownloads", BackendText.downloadFileDeleteFailed(lifetime.audio.fileId))
                }
            }
        }
    }

    private fun completed(job: OfflineDownload) = File(directory, job.fileId + ".audio")
    private fun load(): List<OfflineDownload> = runCatching {
        json.decodeFromString<List<OfflineDownload>>(index.readFully().decodeToString()).mapNotNull { job ->
            if (!FILE_ID.matches(job.fileId)) return@mapNotNull null
            when {
                job.status == DownloadStatus.Ready -> {
                    val file = completed(job)
                    when {
                        !file.isFile -> job.copy(status = DownloadStatus.Failed, percent = null, error = BackendText.offlineFileMissing)
                        job.completedAt == 0L -> job.copy(completedAt = file.lastModified())
                        else -> job
                    }
                }
                job.status == DownloadStatus.Downloading || job.status == DownloadStatus.Queued -> {
                    if (job.track.source != Source.Apple) File(directory, job.fileId + ".part").delete()
                    job.copy(status = DownloadStatus.Failed, percent = null, error = BackendText.downloadInterruptedRetry)
                }
                else -> job
            }
        }
    }.getOrDefault(emptyList())

    companion object {
        const val MAX_AUDIO_BYTES = 512L * 1024 * 1024
        private val FILE_ID = Regex("[0-9a-f-]{36}")
    }
}
