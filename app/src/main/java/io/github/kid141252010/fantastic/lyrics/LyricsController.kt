package io.github.kid141252010.fantastic.lyrics

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.View
import io.github.kid141252010.fantastic.data.AppleAccountTokenMissingException
import io.github.kid141252010.fantastic.data.AppleCatalogTokenMissingException
import io.github.kid141252010.fantastic.data.AppleCatalogHttpException
import io.github.kid141252010.fantastic.data.AppleCatalogApi
import io.github.kid141252010.fantastic.data.AppleLyricsOptions
import io.github.kid141252010.fantastic.data.FantasticApi
import io.github.kid141252010.fantastic.data.FantasticServerConfig
import io.github.kid141252010.fantastic.data.NeteaseApi
import io.github.kid141252010.fantastic.data.NeteaseLyrics
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.ProviderHttpException
import io.github.kid141252010.fantastic.data.QqLyricsDocument
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.SourceStatus
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.toTrack
import io.github.kid141252010.fantastic.playback.PlaybackCacheKey
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.isValidAppleLyricsTag
import io.github.kid141252010.fantastic.localization.AppLanguages
import io.github.kid141252010.fantastic.playback.PlayerConnection
import io.github.kid141252010.fantastic.playback.PlayerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/** Preload the lyric document on track change; only an attached surface receives clock updates. */
class LyricsController(
    context: Context,
    private val api: FantasticApi,
    private val apple: AppleCatalogApi,
    private val netease: NeteaseApi,
    private val player: PlayerConnection,
    private val prefs: Prefs,
) {
    enum class Status {
        None, Loading, Ready, Missing, Failed;
        val label: String get() = when (this) {
            None -> BackendText.lyricsStatusNone
            Loading -> BackendText.lyricsStatusLoading
            Ready -> BackendText.lyricsStatusReady
            Missing -> BackendText.lyricsStatusMissing
            Failed -> BackendText.lyricsStatusFailed
        }
    }

    private val scope = MainScope()
    private val parser = LyricParser()
    private val cache = LyricsCache(context)
    private val appContext = context.applicationContext
    private var appleOptions = AppleLyricsOptions(
        language = AppLanguages.effective(context).tag,
        script = prefs.appleLyricsScript,
    )
    private var loadGeneration = 0L
    private val qqJson = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val _status = MutableStateFlow(Status.None)
    val status = _status.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    private val _diag = MutableStateFlow("")
    val diag = _diag.asStateFlow()
    private var diagnosticSummary = ""
    private val sourceDiagnostics = ArrayList<String>(10)
    internal data class Annotations(
        val translation: Boolean = false,
        val pronunciation: Boolean = false,
        val agentNames: Boolean = false,
    )
    private val _annotations = MutableStateFlow(Annotations())
    internal val annotations = _annotations.asStateFlow()
    private val _currentLyricMediaId = MutableStateFlow<String?>(null)
    internal val currentLyricMediaId = _currentLyricMediaId.asStateFlow()
    private var loadJob: Job? = null
    private var loadedMediaId: String? = null
    private var loadedCountry: String? = null
    private var loadedServer: FantasticServerConfig? = null
    private var pendingAppleRefreshId: String? = null
    private var lastSeekGeneration = -1
    private var lyricSeekTarget = Long.MIN_VALUE
    private var lyricSeekEchoPosition = -1L
    private var currentSong: LyricSong? = null
    private var displayedSong: LyricSong? = null
    private var surface: NativeLyricsView? = null
    internal val attachedView get() = surface
    private var translation = true
    private var pronunciation = false
    private var agentNames = prefs.lyricAgentNames
    private val visibleAgentNames get() = agentNames && _annotations.value.agentNames

    private val directClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()
    private val neteaseDirectClient by lazy {
        directClient.newBuilder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).build()
    }
    private val manualStore = ManualLyricSelectionStore(context.applicationContext)
    private val qqClient = QqLyricClient(directClient)
    private val directBackup = DirectLyricBackup(
        qqClient,
        NeteaseLyricClient(neteaseDirectClient, netease.mobileUserAgent, netease::requestCookieHeader),
    ) { event -> recordSourceDiagnostic(event) }

    private val _candidates = MutableStateFlow<List<LyricCandidate>>(emptyList())
    val candidates = _candidates.asStateFlow()
    private val _candidatesLoading = MutableStateFlow(false)
    val candidatesLoading = _candidatesLoading.asStateFlow()
    private val _manualSelection = MutableStateFlow(false)
    val manualSelection = _manualSelection.asStateFlow()
    private val _candidateSheetVisible = MutableStateFlow(false)
    val candidateSheetVisible = _candidateSheetVisible.asStateFlow()
    private var candidateTrack: Track? = null
    private var candidateScored: List<ScoredLyricCandidate> = emptyList()
    private var candidateFormats: Map<String, String> = emptyMap()
    private var candidateBestKey: String? = null
    private var currentSourceKey: String? = null
    private var pendingDirectKey: String? = null

    internal fun createView(context: Context): NativeLyricsView = NativeLyricsView(context).apply {
        onSeek = { target ->
            lyricSeekEchoPosition = player.position()
            lyricSeekTarget = target
            player.seekLyric(target)
        }
        playbackPosition = { lyricPosition(player.position()) }
        setSong(displayedSong, visibleAgentNames)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                surface = this@apply
                setSong(displayedSong, visibleAgentNames)
                setTailAcceleration(prefs.lyricTailAccelerationEnabled)
                showAnnotations(this@LyricsController.translation, this@LyricsController.pronunciation, visibleAgentNames)
                lastSeekGeneration = -1
                lyricSeekTarget = Long.MIN_VALUE
                lyricSeekEchoPosition = -1L
                sync()
            }

            override fun onViewDetachedFromWindow(v: View) {
                if (surface != v) return
                surface = null
            }
        })
    }

    fun showAnnotations(translation: Boolean, pronunciation: Boolean, agentNames: Boolean) {
        this.translation = translation
        this.pronunciation = pronunciation
        this.agentNames = agentNames
        surface?.showAnnotations(translation, pronunciation, visibleAgentNames)
    }

    internal fun onPinyinFilterChanged() {
        val song = currentSong ?: return
        if (visibleSong(song) == displayedSong) return
        publishSong(song)
    }

    init {
        scope.launch {
            prefs.lyricTailAccelerationState.collect { surface?.setTailAcceleration(it) }
        }
        scope.launch {
            var first = true
            var lastPlaying = false
            var lastGeneration = -1
            combine(player.state, prefs.serverState, prefs.storefrontState) { state, _, _ -> state }.collect { state ->
                reconcileLoad(state)
                if (first || state.isPlaying != lastPlaying || state.seekGeneration != lastGeneration) {
                    first = false
                    lastPlaying = state.isPlaying
                    lastGeneration = state.seekGeneration
                    sync()
                }
            }
        }
    }

    internal fun onAppleLyricsScriptChanged() {
        val script = prefs.appleLyricsScript
        if (script == appleOptions.script) return
        appleOptions = appleOptions.copy(script = script)
        requestAppleRefresh()
    }

    internal fun onAppLanguageChanged() {
        val language = AppLanguages.effective(appContext).tag
        if (language == appleOptions.language) return
        appleOptions = appleOptions.copy(language = language)
        requestAppleRefresh()
    }

    private fun requestAppleRefresh() {
        val state = player.state.value
        val id = state.mediaId ?: return
        if (!id.startsWith("apple:") || id.length == "apple:".length) return
        pendingAppleRefreshId = id
        loadGeneration++
        loadJob?.cancel()
        reconcileLoad(state)
    }

    private var loadedOccurrence = -1
    private var loadedRepeatGeneration = 0

    private fun reconcileLoad(state: PlayerState) {
        val mediaId = state.mediaId
        if (pendingAppleRefreshId != mediaId) {
            pendingAppleRefreshId = null
        }
        val refresh = pendingAppleRefreshId != null
        val country = if (mediaId?.startsWith("apple:") == true)
            state.currentTrack?.country.normalizedAppleCountry() ?: prefs.storefront.normalizedAppleCountry() else null
        val server = prefs.serverState.value
        if (loadedMediaId == mediaId && loadedOccurrence == state.trackOccurrence && loadedCountry == country &&
            loadedRepeatGeneration == state.repeatGeneration && loadedServer == server && !(refresh && state.isPlaying)) return
        loadedMediaId = mediaId
        loadedOccurrence = state.trackOccurrence
        loadedCountry = country
        loadedServer = server
        loadedRepeatGeneration = state.repeatGeneration
        pendingAppleRefreshId = null
        load(mediaId, country = country)
    }

    private class LyricRequest(
        val result: Result<String?>,
        val startedAt: Long,
        val finishedAt: Long,
        val qq: QqLyricsDocument? = null,
        val source: String,
    )
    private suspend fun requestLyrics(
        source: String,
        id: String,
        options: AppleLyricsOptions,
        matchingTrack: Track? = null,
        country: String? = null,
        kind: String = "apple",
    ): LyricRequest {
        val startedAt = SystemClock.elapsedRealtime()
        var qq: QqLyricsDocument? = null
        var resolvedSource = source
        val result: Result<String?> = try {
            Result.success(when (source) {
                "community" -> {
                    resolvedSource = "AMLL"
                    apple.communitySongTtml(id)
                }
                "1412" -> when (kind) {
                    "qq" -> api.qqLyricsLibrary(id)
                    "ncm" -> api.ncmLyricsLibrary(id)
                    else -> api.appleLyrics(id, options.language, options.script)
                }
                "apple" -> apple.songTtml(id, options, storefront = country ?: prefs.storefront)
                "ncm" -> {
                    val lyricId = if (matchingTrack == null) id else matchLyrics(matchingTrack,
                        netease.search("${matchingTrack.title} ${matchingTrack.artist}", resolveMissingCovers = false)
                            .songs.asSequence().map { it.toTrack() })?.id
                    lyricId?.let { Json.encodeToString(NeteaseLyrics.serializer(), netease.lyrics(it)) }
                }
                "qq" -> {
                    val lyricId = if (matchingTrack == null) id else matchLyrics(matchingTrack,
                        api.qqSearch("${matchingTrack.title} ${matchingTrack.artist}").asSequence())?.id
                    lyricId?.let { api.qqLyrics(it).also { document -> qq = document }.payload }
                }
                else -> null
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        return LyricRequest(result, startedAt, SystemClock.elapsedRealtime(), qq, resolvedSource)
    }

    /** Provider IDs are not interchangeable; ambiguous recordings cannot supply Apple lyrics. */
    private fun matchLyrics(seed: Track, candidates: Sequence<Track>): Track? {
        fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
        val title = normalized(seed.title)
        val artist = normalized(seed.artist)
        val album = normalized(seed.album)
        if (title.isEmpty() || artist.isEmpty()) return null
        return candidates.filter {
            normalized(it.title) == title && normalized(it.artist) == artist &&
                (album.isEmpty() || normalized(it.album) == album)
        }.distinctBy { it.id }.singleOrNull()
    }

    private suspend fun requestCandidate(
        source: String,
        kind: String,
        id: String,
        options: AppleLyricsOptions,
        matchingTrack: Track?,
        country: String?,
        isCurrentLoad: () -> Boolean,
    ): ParsedLyrics? {
        if (kind == "apple" && (source == "qq" || source == "ncm") && matchingTrack == null) return null
        if (isDirectSlot(source, kind)) {
            val seed = matchingTrack ?: player.state.value.currentTrack
            if (seed != null) {
                val resolution = directBackup.resolve(seed)
                if (resolution != null) {
                    if (isCurrentLoad()) {
                        recordSourceDiagnostic("decision=6")
                        pendingDirectKey = "${resolution.winner.platform}:${resolution.winner.platformId}"
                        publishCandidates(seed, resolution.scored, resolution.formats, pendingDirectKey)
                    }
                    return resolution.parsed
                }
            }
            if (isCurrentLoad()) recordSourceDiagnostic("decision=7")
        }
        val response = requestLyrics(source, id, options, matchingTrack, country, kind)
        val payload = response.result.getOrThrow()?.takeUnless { it.isBlank() } ?: return null
        val started = SystemClock.elapsedRealtime()
        val song = when (source) {
            "1412", "community", "apple" -> parser.parse("apple", payload, language = options.language)
            "qq" -> response.qq?.let { parseQqLyrics(it) }
            else -> parser.parse("ncm", payload)
        } ?: return null
        return ParsedLyrics(response.source, song, response.finishedAt - response.startedAt,
            SystemClock.elapsedRealtime() - started, payload.length)
    }

    private fun reportSourceResult(source: String, result: Int, error: Exception?) {
        // Keep fixed numeric outcomes in the copyable report, including Release builds.
        val sourceCode = lyricSourceCode(source)
        val http = when (error) {
            is AppleCatalogHttpException -> error.statusCode
            is ProviderHttpException -> error.statusCode
            else -> 0
        }
        val failure = when (error) {
            null -> 0
            is AppleAccountTokenMissingException -> 1
            is AppleCatalogTokenMissingException -> 2
            is AppleCatalogHttpException, is ProviderHttpException -> 3
            is IOException -> 4
            else -> 5
        }
        val appleCode = (error as? AppleCatalogHttpException)?.appleErrorCode ?: 0
        recordSourceDiagnostic("source=$sourceCode result=${if (http in 400..499) 5 else result} http=$http apple=$appleCode failure=$failure")
    }

    private fun lyricSourceCode(source: String): Int = when (source) {
        "1412" -> 1; "community", "AMLL" -> 2; "qq" -> 3; "ncm" -> 4
        "qqDirect" -> 6; "ncmDirect" -> 7; "manual" -> 8; "apple" -> 9; else -> 5
    }

    /** 仲裁用的声明格式；与直连层内部选候选用同一套阶梯，缺逐词时间的按逐行计。 */
    private fun declaredLyricFormat(source: String): String = when (source) {
        "1412", "community", "AMLL", "apple" -> "ttml"
        "qq", "qqDirect" -> "qrc"
        "ncm", "ncmDirect" -> "yrc"
        else -> ""
    }

    /** 直连层只在备份槽位里运行：Apple 曲目走 qq 槽位，平台曲目走自身槽位。 */
    private fun isDirectSlot(source: String, kind: String): Boolean =
        if (kind == "apple") source == "qq" else source == kind

    private fun reportSourceDecision(source: String, decision: Int) {
        recordSourceDiagnostic("source=${lyricSourceCode(source)} decision=$decision")
    }

    private fun recordSourceDiagnostic(event: String) {
        sourceDiagnostics.add(event)
        updateDiagnostic()
        Log.d("FantasticLyrics", event)
    }

    private fun updateDiagnostic() {
        _diag.value = buildString {
            append(diagnosticSummary)
            sourceDiagnostics.forEach { event ->
                if (isNotEmpty()) append('\n')
                append(event)
            }
        }
    }


    private fun load(mediaId: String?, country: String?) {
        val occurrence = loadedOccurrence
        val generation = ++loadGeneration
        val server = prefs.serverState.value
        val matchingTrack = player.state.value.currentTrack?.takeIf { it.source == Source.Apple && mediaId == "apple:${it.id}" }
        loadJob?.cancel()
        _currentLyricMediaId.value = mediaId
        currentSong = null
        displayedSong = null
        _annotations.value = Annotations()
        surface?.setSong(null, false)
        _error.value = null
        diagnosticSummary = ""
        sourceDiagnostics.clear()
        _diag.value = ""
        _candidates.value = emptyList()
        candidateTrack = null
        candidateScored = emptyList()
        candidateFormats = emptyMap()
        candidateBestKey = null
        currentSourceKey = null
        pendingDirectKey = null
        _manualSelection.value = false
        _candidateSheetVisible.value = false
        val parts = mediaId?.split(':', limit = 2)
        val kind = parts?.firstOrNull()
        val id = parts?.getOrNull(1)
        if (kind !in setOf("qq", "apple", "ncm") || id.isNullOrEmpty()) {
            _status.value = Status.None
            return
        }
        val options = if (kind == "apple") appleOptions else AppleLyricsOptions.DEFAULT
        val preferCommunity = kind == "apple"
        val cacheKey = lyricCacheKey(kind!!, id, options, preferCommunity, country)
        fun isCurrentLoad() = generation == loadGeneration && prefs.serverState.value == server &&
            isCurrent(mediaId, occurrence, country) && (kind != "apple" || options == appleOptions)
        _status.value = Status.Loading
        note(mediaId, if (kind == "apple") BackendText.lyricParallelRequest("") else BackendText.lyricRequest(kind, "", ""))
        loadJob = scope.launch {
            val loadStartedAt = SystemClock.elapsedRealtime()
            val manualKey = manualSelectionKey(mediaId)
            val manual = manualKey?.let { manualStore.find(it) }
            if (manual != null) {
                // 手动选择高于权威来源：命中即直接发布，不进入来源仲裁。
                _manualSelection.value = true
                val resolved = directBackup.fetchBySelection(manual)
                if (resolved != null && isActive && isCurrentLoad()) {
                    currentSourceKey = "${manual.platform}:${manual.platformId}"
                    pendingDirectKey = currentSourceKey
                    publishSong(resolved.song)
                    note(mediaId, BackendText.lyricSuccess(resolved.source, resolved.requestMs, resolved.parseMs,
                        SystemClock.elapsedRealtime() - loadStartedAt, resolved.song.lines.size, resolved.chars, ""))
                    recordSourceDiagnostic("decision=5")
                    recordSourceDiagnostic(BackendText.lyricManualHit(manual.platform, manual.platformId))
                    refreshCandidates()
                    return@launch
                }
                recordSourceDiagnostic("decision=8")
                recordSourceDiagnostic(BackendText.lyricManualFallback)
            }
            var cachePublished = false
            val cached = cacheKey?.let { cache.find(it) }
            if (!isActive || !isCurrentLoad()) return@launch
            fun publishCached(value: CachedLyrics) {
                if (!isActive || !isCurrentLoad()) return
                currentSourceKey = null
                publishSong(value.song)
                cachePublished = true
                note(mediaId, BackendText.lyricCacheHit(value.source, value.song.lines.size) +
                    if (kind == "apple") lyricLanguageNote(value.source, value.song, options) else "")
            }
            val sources = LyricsSourceLoader(
                timeoutMs = api.client.callTimeoutMillis.toLong(),
                request = { source ->
                    requestCandidate(source, kind, id, options, matchingTrack, country, ::isCurrentLoad)
                },
                report = { source, result, error ->
                    if (isCurrentLoad()) reportSourceResult(source, result, error)
                },
                reportDecision = { source, decision ->
                    if (isCurrentLoad()) reportSourceDecision(source, decision)
                },
                rank = { value ->
                    lyricFormatRank(effectiveLyricFormat(declaredLyricFormat(value.source), value.song))
                },
            )
            val publishResolved: suspend (ParsedLyrics) -> Unit = { value ->
                if (isActive && isCurrentLoad()) {
                    if (value.source == "1412") pendingDirectKey = null
                    currentSourceKey = if (value.source.endsWith("Direct")) pendingDirectKey else null
                    refreshCandidates()
                    if (value.song != currentSong) publishSong(value.song) else _status.value = Status.Ready
                    note(mediaId, BackendText.lyricSuccess(value.source, value.requestMs, value.parseMs,
                        SystemClock.elapsedRealtime() - loadStartedAt, value.song.lines.size, value.chars, "") +
                        if (kind == "apple") lyricLanguageNote(value.source, value.song, options) else "")
                    if (cacheKey != null && cacheKey == lyricCacheKey(kind, id, options, preferCommunity, country) && isCurrentLoad()) {
                        cache.store(cacheKey, CachedLyrics(value.source, value.song))
                    }
                }
            }
            val resolved = if (kind == "apple") {
                sources.loadApple(cached, ::publishCached, publishResolved, ::isCurrentLoad)
            } else {
                sources.loadProvider(kind, cached, ::publishCached, publishResolved, ::isCurrentLoad)
            }
            if (!isActive || !isCurrentLoad()) return@launch
            if (resolved == null && !cachePublished) {
                publishSong(null)
                note(mediaId, BackendText.lyricNoResult(kind))
            }
        }
    }

    private fun lyricCacheKey(kind: String, id: String, options: AppleLyricsOptions, preferCommunity: Boolean, country: String?): String? {
        val source = Source.entries.firstOrNull { it.mediaPrefix == kind } ?: return null
        val key = PlaybackCacheKey.from(prefs.baseUrl, country.orEmpty(), source, id) ?: return null
        val policy = "api-lb-primary-parallel-v1\u0000"
        return "$policy${key.server}\u0000${key.storefront}\u0000$kind\u0000$id\u0000${options.language}\u0000${options.script}\u0000$preferCommunity"
    }

    private fun lyricLanguageNote(source: String, song: LyricSong, options: AppleLyricsOptions): String {
        fun display(language: String) = language.takeIf(::isValidAppleLyricsTag) ?: BackendText.lyricLanguageUnknown
        val wantedScript = chineseLyricScript(options.language)
        val mismatch = (source == "1412" || source == "AMLL") && wantedScript.isNotEmpty() &&
            song.primaryLanguages.any { chineseLyricScript(it).let { script -> script.isNotEmpty() && script != wantedScript } }
        return " " + BackendText.lyricLanguageDetails(
            options.language,
            display(song.declaredLanguage),
            song.primaryLanguages.takeIf { it.isNotEmpty() }?.joinToString(",", transform = ::display)
                ?: BackendText.lyricLanguageUnknown,
            if (mismatch) " " + BackendText.lyricLanguageMismatchKept else "",
        )
    }

    private fun isCurrent(mediaId: String?, occurrence: Int, country: String?): Boolean {
        val state = player.state.value
        val currentCountry = if (mediaId?.startsWith("apple:") == true)
            state.currentTrack?.country.normalizedAppleCountry() ?: prefs.storefront.normalizedAppleCountry() else null
        return loadedMediaId == mediaId && loadedOccurrence == occurrence && loadedCountry == country &&
            state.mediaId == mediaId && state.trackOccurrence == occurrence &&
            state.repeatGeneration == loadedRepeatGeneration && currentCountry == country
    }

    private fun publishSong(song: LyricSong?) {
        currentSong = song
        val visible = visibleSong(song)
        displayedSong = visible
        _annotations.value = visible?.availableAnnotations() ?: Annotations()
        surface?.setSong(visible, visibleAgentNames)
        lastSeekGeneration = -1
        lyricSeekTarget = Long.MIN_VALUE
        lyricSeekEchoPosition = -1L
        sync()
        _status.value = if (visible == null) Status.Missing else Status.Ready
    }

    private fun visibleSong(song: LyricSong?): LyricSong? =
        song?.let { if (prefs.lyricRejectPinyin) it.withoutPinyinTransliteration() else it }

    private suspend fun parseQqLyrics(document: QqLyricsDocument): LyricSong? {
        val root = try {
            qqJson.parseToJsonElement(document.payload) as? JsonObject
        } catch (_: Exception) {
            null
        }
        val candidates = root?.get("candidates") as? JsonArray
        val validCandidates = candidates?.filter(::isValidQqCandidate)
        val rawRoma = root?.get("rawRoma")?.let(::isTrueJsonBoolean) == true
        val rawTrans = root?.get("rawTrans")?.let(::isTrueJsonBoolean) == true
        val qrcCandidates = validCandidates?.filter { qqCandidateSource(it) == "qrc" }.orEmpty()
        if (root == null || validCandidates == null || qrcCandidates.isEmpty()) {
            return parser.parse("qq", document.payload)
        }

        val amllCandidates = validCandidates.filter { qqCandidateSource(it) == "amll" }
        if (amllCandidates.isNotEmpty()) {
            val amllSong = tryParseQqSummary(root, amllCandidates)
            if (amllSong != null) return amllSong
        }

        // 只有真正进入 QRC 后备才补取起唱时间；与原始注释并行，不阻塞 AMLL。
        val needsStart = root["startTs"] == null && qrcCandidates.any { (it as JsonObject)["startTs"] == null }
        if (!needsStart && !rawRoma && !rawTrans) return parser.parse("qq", root)
        val enriched = coroutineScope {
            val start = if (needsStart) async {
                withTimeoutOrNull(2500L) {
                    try {
                        qqClient.startTime(document.mid)
                    } catch (_: DirectLyricFailure) {
                        null
                    }
                }
            } else null
            val annotations = api.qqQrcAnnotations(document, rawRoma, rawTrans)
            val startTs = start?.await()
            if (annotations.isEmpty() && startTs == null) root else JsonObject(root.toMutableMap().apply {
                putAll(annotations)
                if (startTs != null) put("startTs", JsonPrimitive(startTs))
            })
        }
        return parser.parse("qq", enriched)
    }

    private suspend fun tryParseQqSummary(root: JsonObject, candidates: List<JsonElement>): LyricSong? {
        val payload = JsonObject(root.toMutableMap().apply { put("candidates", JsonArray(candidates)) })
        return try {
            parser.parse("qq", payload = payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun isValidQqCandidate(element: JsonElement): Boolean {
        val candidate = element as? JsonObject ?: return false
        return qqCandidateSource(candidate) != null && !qqCandidateText(candidate).isNullOrBlank()
    }

    private fun qqCandidateSource(element: JsonElement): String? =
        (element as? JsonObject)?.get("source")?.let(::qqString)

    private fun qqCandidateText(element: JsonObject): String? = element["text"]?.let(::qqString)

    private fun qqString(element: JsonElement): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun isTrueJsonBoolean(element: JsonElement): Boolean {
        val primitive = element as? JsonPrimitive ?: return false
        return !primitive.isString && primitive.booleanOrNull == true
    }

    /** 打开候选面板并刷新一次候选检索。 */
    fun showCandidateSheet() {
        _candidateSheetVisible.value = true
        reloadCandidates()
    }

    fun hideCandidateSheet() {
        _candidateSheetVisible.value = false
    }

    /** 重新检索两个直连平台的候选；只更新候选列表，不发布歌词。 */
    fun reloadCandidates() {
        val track = player.state.value.currentTrack ?: return
        val mediaId = loadedMediaId ?: return
        val generation = loadGeneration
        scope.launch {
            _candidatesLoading.value = true
            try {
                val inspection = directBackup.inspect(track)
                if (!isActive || generation != loadGeneration || loadedMediaId != mediaId) return@launch
                publishCandidates(track, inspection.scored, inspection.formats, inspection.bestKey)
            } finally {
                if (generation == loadGeneration) _candidatesLoading.value = false
            }
        }
    }

    /** 记住用户选定的来源并重载歌词；选择按曲目永久保留。 */
    fun applyCandidate(candidate: LyricCandidate) {
        val mediaId = loadedMediaId ?: return
        val key = manualSelectionKey(mediaId) ?: return
        val selection = ManualLyricSelection(
            platform = candidate.platform,
            platformId = candidate.platformId,
            secondaryId = candidate.secondaryId,
            name = candidate.name,
            artist = candidate.artist,
            album = candidate.album,
            durationMs = candidate.durationMs,
            pickedAt = System.currentTimeMillis(),
        )
        scope.launch {
            manualStore.put(key, selection)
            load(mediaId, loadedCountry)
        }
    }

    /** 清除手动选择，回到自动匹配。 */
    fun restoreAutoSelection() {
        val mediaId = loadedMediaId ?: return
        val key = manualSelectionKey(mediaId) ?: return
        scope.launch {
            manualStore.clear(key)
            load(mediaId, loadedCountry)
        }
    }

    private fun manualSelectionKey(mediaId: String?): String? {
        val parts = mediaId?.split(':', limit = 2) ?: return null
        val kind = parts.firstOrNull() ?: return null
        val id = parts.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        if (kind !in setOf("qq", "apple", "ncm")) return null
        val server = SourceStatus.normalizeBaseUrl(prefs.baseUrl) ?: prefs.baseUrl
        return manualLyricSelectionKey(server, prefs.storefront, kind, id)
    }

    private fun publishCandidates(
        track: Track,
        scored: List<ScoredLyricCandidate>,
        formats: Map<String, String>,
        bestKey: String?,
    ) {
        candidateTrack = track
        candidateScored = scored
        candidateFormats = formats
        candidateBestKey = bestKey
        refreshCandidates()
    }

    private fun refreshCandidates() {
        val track = candidateTrack
        if (track == null || candidateScored.isEmpty()) {
            _candidates.value = emptyList()
            return
        }
        _candidates.value = candidateScored.map { candidate ->
            val key = "${candidate.hit.platform}:${candidate.hit.platformId}"
            candidate.toUiCandidate(
                track,
                candidateFormats[key].orEmpty(),
                key == candidateBestKey,
                key == currentSourceKey,
            )
        }
    }

    private fun sync() {
        val view = surface ?: return
        val state = player.state.value
        val seek = state.seekGeneration != lastSeekGeneration
        lastSeekGeneration = state.seekGeneration
        val reported = player.position()
        if (lyricSeekTarget != Long.MIN_VALUE && reported < lyricSeekEchoPosition) lyricSeekTarget = Long.MIN_VALUE
        val position = lyricPosition(reported)
        view.sync(position, state.isPlaying, seek)
    }

    /**
     * A lyric tap adopts its target immediately and never reports a position behind it. A forward tap
     * releases the anchor once playback reaches the target. A backward tap cannot use that test: the
     * position captured at the tap is already ahead of the target, so releasing there would report the
     * pre-tap position and drag the lyric clock back. It holds the target until playback reports a
     * position behind the captured one, then adopts the landed position instead of clamping it.
     */
    private fun lyricPosition(reported: Long): Long {
        val target = lyricSeekTarget
        if (target == Long.MIN_VALUE) return reported
        val echo = lyricSeekEchoPosition
        if (echo >= 0L && target < echo) {
            if (reported >= echo) return target
            lyricSeekTarget = Long.MIN_VALUE
            lyricSeekEchoPosition = -1L
            return reported
        }
        if (reported >= target) {
            lyricSeekTarget = Long.MIN_VALUE
            lyricSeekEchoPosition = -1L
            return reported
        }
        return target
    }


    private fun LyricSong.availableAnnotations(): Annotations {
        var translated = false
        var pronounced = false
        var firstName: String? = null
        var multipleNames = false
        fun inspect(voice: LyricVoice) {
            translated = translated || voice.hasTranslation()
            pronounced = pronounced || voice.hasPronunciation()
            if (!multipleNames && voice.agentName.isNotBlank() && voice.hasLyricText()) {
                if (firstName == null) firstName = voice.agentName
                else if (firstName != voice.agentName) multipleNames = true
            }
        }
        for (line in lines) {
            inspect(line.main)
            inspect(line.background)
            if (translated && pronounced && multipleNames) break
        }
        return Annotations(translated, pronounced, multipleNames)
    }

    private fun LyricVoice.hasTranslation() = translation.isNotBlank() && !translation.equals(text, ignoreCase = true)
    private fun LyricVoice.hasPronunciation() = pronunciation.isNotBlank() || tokens.any { token ->
        token.pronunciation.isNotBlank() || token.ruby.any { it.text.isNotBlank() }
    }

    private fun note(id: String?, event: String) {
        val safeEvent = event.replace(DIAGNOSTIC_URL, BackendText.addressRedacted)
            .replace(DIAGNOSTIC_BEARER) { "${it.groupValues[1]}${BackendText.credentialRedacted}" }
        val diagnostic = BackendText.lyricDiagnostic(id ?: "-", _status.value.label, safeEvent)
        diagnosticSummary = diagnostic
        updateDiagnostic()
        Log.d("FantasticLyrics", diagnostic)
    }

    private companion object {
        val DIAGNOSTIC_URL = Regex("(?i)https?://\\S+")
        val DIAGNOSTIC_BEARER = Regex("(?i)(bearer\\s+)\\S+")
    }
}
