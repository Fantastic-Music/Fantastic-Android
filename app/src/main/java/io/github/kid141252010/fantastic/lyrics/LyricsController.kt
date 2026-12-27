package io.github.kid141252010.fantastic.lyrics

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.View
import io.github.kid141252010.fantastic.data.AppleAccountTokenMissingException
import io.github.kid141252010.fantastic.data.AppleCatalogTokenMissingException
import io.github.kid141252010.fantastic.data.AppleCatalogHttpException
import io.github.kid141252010.fantastic.data.AppleLyricsOptions
import io.github.kid141252010.fantastic.data.FantasticServerConfig
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.ProviderHttpException
import io.github.kid141252010.fantastic.data.SourceStatus
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.playback.mediaId
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.isValidAppleLyricsTag
import io.github.kid141252010.fantastic.playback.PlayerConnection
import io.github.kid141252010.fantastic.playback.PlayerState
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

/** Preload the lyric document on track change; only an attached surface receives clock updates. */
class LyricsController internal constructor(
    context: Context,
    private val repository: LyricsRepository,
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
    private var appleOptions = repository.appleOptions
    private var loadGeneration = 0L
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
    private var loadedFileId: String? = null
    private var loadedAccount: String? = null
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

    private val manualStore = ManualLyricSelectionStore(context.applicationContext)
    private val directBackup = repository.directBackup(::recordSourceDiagnostic)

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
            combine(player.state, prefs.serverState, prefs.storefrontState, repository.selectionState) { state, _, _, _ -> state }.collect { state ->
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

    internal fun onAppleOptionsChanged() {
        repository.refreshOptions()
        if (appleOptions == repository.appleOptions) return
        appleOptions = repository.appleOptions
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
            repository.country(state.currentTrack, state.offlineDownloadFileId) else null
        val account = if (country != null) repository.selectionState.value.accountKey else null
        val server = prefs.serverState.value
        if (loadedMediaId == mediaId && loadedOccurrence == state.trackOccurrence && loadedCountry == country &&
            loadedFileId == state.offlineDownloadFileId && loadedAccount == account &&
            loadedRepeatGeneration == state.repeatGeneration && loadedServer == server && !(refresh && state.isPlaying)) return
        loadedMediaId = mediaId
        loadedOccurrence = state.trackOccurrence
        loadedCountry = country
        loadedFileId = state.offlineDownloadFileId
        loadedAccount = account
        loadedServer = server
        loadedRepeatGeneration = state.repeatGeneration
        pendingAppleRefreshId = null
        load(mediaId, country = country)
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
        _manualSelection.value = false
        _candidateSheetVisible.value = false
        val track = player.state.value.currentTrack?.takeIf { it.mediaId == mediaId }
        if (track == null || mediaId == null) {
            _status.value = Status.None
            return
        }
        val kind = track.source.mediaPrefix
        val options = if (kind == "apple") appleOptions else AppleLyricsOptions.DEFAULT
        fun isCurrentLoad() = generation == loadGeneration && prefs.serverState.value == server &&
            isCurrent(mediaId, occurrence, country) && (kind != "apple" || options == appleOptions)
        _status.value = Status.Loading
        note(mediaId, if (kind == "apple") BackendText.lyricParallelRequest("") else BackendText.lyricRequest(kind, "", ""))
        loadJob = scope.launch {
            val loadStartedAt = SystemClock.elapsedRealtime()
            val manualKey = manualSelectionKey(mediaId)
            val manual = manualKey?.let { manualStore.find(it) }
            if (!isActive || !isCurrentLoad()) return@launch
            if (manual != null) {
                _manualSelection.value = true
                val resolved = repository.manual(manualKey, manual, directBackup, ::isCurrentLoad)
                if (!isActive || !isCurrentLoad()) return@launch
                if (resolved != null) {
                    currentSourceKey = "${manual.platform}:${manual.platformId}"
                    publishSong(resolved.song)
                    note(mediaId, BackendText.lyricManualHit(manual.platform, manual.platformId))
                    recordSourceDiagnostic("decision=5")
                    refreshCandidates()
                    return@launch
                }
                recordSourceDiagnostic("decision=8")
                recordSourceDiagnostic(BackendText.lyricManualFallback)
            }
            val observer = LyricObserver(
                diagnostic = ::recordSourceDiagnostic,
                result = ::reportSourceResult,
                decision = ::reportSourceDecision,
                direct = { resolution ->
                    if (resolution == null) recordSourceDiagnostic("decision=7") else {
                        recordSourceDiagnostic("decision=6")
                        val best = "${resolution.winner.platform}:${resolution.winner.platformId}"
                        publishCandidates(track, resolution.scored, resolution.formats, best)
                    }
                },
                publish = { value, parsed ->
                    currentSourceKey = value.candidateKey
                    refreshCandidates()
                    if (value.song != currentSong) publishSong(value.song) else _status.value = Status.Ready
                    val info = if (parsed == null) BackendText.lyricCacheHit(value.source, value.song.lines.size)
                    else BackendText.lyricSuccess(value.source, parsed.requestMs, parsed.parseMs,
                        SystemClock.elapsedRealtime() - loadStartedAt, value.song.lines.size, parsed.chars, "")
                    note(mediaId, info + if (kind == "apple") lyricLanguageNote(value.source, value.song, options) else "")
                },
            )
            repository.load(track, country, loadedFileId, observer, isCurrent = ::isCurrentLoad)
            if (!isActive || !isCurrentLoad()) return@launch
            if (currentSong == null) {
                publishSong(null)
                note(mediaId, BackendText.lyricNoResult(kind))
            }
        }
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
            repository.country(state.currentTrack, state.offlineDownloadFileId) else null
        return loadedMediaId == mediaId && loadedOccurrence == occurrence && loadedCountry == country &&
            state.mediaId == mediaId && state.trackOccurrence == occurrence &&
            state.offlineDownloadFileId == loadedFileId && (country == null || loadedAccount == repository.selectionState.value.accountKey) &&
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
