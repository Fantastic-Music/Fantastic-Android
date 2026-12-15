package io.github.kid141252010.fantastic.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import okhttp3.OkHttpClient
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.reportedAudioDetails
import io.github.kid141252010.fantastic.data.nativeAudioPresentation
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.FantasticServerConfig
import io.github.kid141252010.fantastic.data.SourceStatus
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

internal data class ApplePlaybackProfile(val network: String, val quality: String, val spatial: String)

internal sealed interface ApplePlaybackInput {
    data class Device(val storefront: String, val accountKey: String) : ApplePlaybackInput
    data class Server(val storefront: String, val config: FantasticServerConfig) : ApplePlaybackInput
    data class Cached(val entry: PlaybackCacheEntry, val origin: ApplePlaybackInput,
        val fallback: AppleResolvedSource? = null) : ApplePlaybackInput
    data class Downloaded(val audio: OfflineAudio) : ApplePlaybackInput
}

internal fun String.appleLogToken(): String = takeIf { length in 1..80 && APPLE_LOG_TOKEN.matches(this) } ?: "-"

private val APPLE_LOG_TOKEN = Regex("[A-Za-z0-9.,_-]+")

internal fun applePlaybackNetwork(context: Context): String? {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val network = manager.activeNetwork ?: return null
    val cellular = manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
    return if (cellular) "cellular" else "wifi"
}

internal fun applePlaybackProfile(context: Context, prefs: Prefs, offlineNetwork: String? = null): ApplePlaybackProfile {
    val network = applePlaybackNetwork(context) ?: if (offlineNetwork == "cellular") "cellular" else "wifi"
    val quality = if (network == "cellular") prefs.appleCellularQuality else prefs.appleWifiQuality
    return ApplePlaybackProfile(network, quality, prefs.appleSpatial)
}


@UnstableApi
internal class ApplePlaybackEngine(
    context: Context,
    private val prefs: Prefs,
    private val appleMediaClient: OkHttpClient,
    private val cache: PlaybackCache,
    private val downloads: OfflineDownloads,
) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val alacAudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()
    internal var completedLoops: Long = 0L
        private set
    internal var onRendition: (PlaybackRendition) -> Unit = {}

    @Volatile private var closed = false
    @Volatile private var requestSerial = 0L
    @Volatile private var activeSerial = -1L
    private var songs = emptyList<QueuedSong>()
    private var occurrence = -1
    private var mediaPlayer: ExoPlayer? = null
    private var media3Segments: AppleMedia3Segments? = null
    private var mediaBufferMonitor: Job? = null
    private var stallStarted = 0L
    private var requestJob: Job? = null
    private var alacJob: Job? = null
    private val alacRunMutex = Mutex()
    private var sessionMonitorJob: Job? = null
    private var deviceLease: String? = null
    private sealed interface AlacSource {
        data class Online(val source: AppleResolvedSource) : AlacSource
        data class Cached(val entry: PlaybackCacheEntry, val fallback: AppleResolvedSource? = null) : AlacSource
        data class Downloaded(val audio: OfflineAudio, val pin: OfflineAudioPin) : AlacSource
    }
    private var activeAlacSource: AlacSource? = null
    private var activeInput: ApplePlaybackInput? = null
    private var activeResolvedSource: AppleResolvedSource? = null
    private var activeCachedAudio: PlaybackCacheEntry? = null
    private var emittedRenditionSerial = -1L
    private var emittedReplayOnly = false
    private var boundCacheOrigin: AppleResolvedTrack? = null
    private var media3OutputSerial = -1L
    private var activeDownloadedAudio: OfflineAudio? = null
    private var activeDownloadPin: OfflineAudioPin? = null
    private var activeDownloadSerial = -1L
    private var downloadedFormat: Format? = null
    private var activeTrack: AppleResolvedTrack? = null
    private var activeProfile = ApplePlaybackProfile("wifi", "hires", "auto")
    private var activeStorefront = ""
    private var requestedQuality: String? = null
    private var pendingPositionMs = 0L
    private var timelineInstalled = false
    private data class PendingSeek(
        val requestSerial: Long,
        val seekGeneration: Int,
        val targetMs: Long,
    )
    private var pendingSeek: PendingSeek? = null
    private val mediaWindow = Timeline.Window()
    private class AlacRun(
        val serial: Long,
        val generation: Int,
        var output: AudioSink,
        val handle: Long,
        val sampleRate: Int,
        val channels: Int,
        val bits: Int,
        val cacheFileId: String?,
        val startPositionMs: Long,
        val stream: AppleAlacStreamReader?,
    ) {
        val startPositionUs = Math.multiplyExact(startPositionMs, 1000L)
        var submittedFrames = 0L
        var previousOutputSamplePositionMs = startPositionMs
        var sourceEnded = false
        var outputStarted = false
        var floatFallbackAttempted = false
    }

    private var alacRun: AlacRun? = null
    private enum class AlacFocusResult { GRANTED, DELAYED, FAILED }
    private var alacFocusRequest: AudioFocusRequest? = null
    private var alacFocusActive = false
    private var alacFocusGranted = false
    private var alacFocusDelayed = false
    private var alacResumeOnFocusGain = false
    private var alacFocusDucked = false
    private var alacFocusEpoch = 0L
    private var loggedOutputSerial = -1L
    private var loggedOutputStage = false
    private var pendingSeekLogGeneration: Int? = null
    private var pendingSeekStartedAtMs: Long? = null
    private val loggedSeekStages = mutableSetOf<String>()

    internal val currentUid: Int get() = songs.getOrNull(occurrence)?.uid ?: -1


    fun position(): Long {
        if (pendingSeekFor(requestSerial) != null) return pendingPositionMs
        if (activeSerial != requestSerial) return pendingPositionMs
        val currentSong = songs.getOrNull(occurrence) ?: return pendingPositionMs
        if (_state.value.queueIndex != occurrence || _state.value.mediaId != "apple:${currentSong.track.id}") return pendingPositionMs
        val duration = _state.value.durationMs.takeIf { it > 0L } ?: currentSong.track.durationMs.takeIf { it > 0L }
        val position = if (activeAlacSource != null) {
            val run = alacRun?.takeIf { isCurrentAlac(it.serial, it.generation) }
                ?: return pendingPositionMs
            val outputPositionUs = run.output.getCurrentPositionUs(run.sourceEnded)
            if (outputPositionUs == AudioSink.CURRENT_POSITION_NOT_SET || outputPositionUs == C.TIME_UNSET) {
                return pendingPositionMs
            }
            (outputPositionUs / 1000L).coerceIn(run.startPositionMs, duration ?: Long.MAX_VALUE)
        } else {
            if (!timelineInstalled || !hasRealMedia3Timeline(activeSerial)) return pendingPositionMs
            (mediaPlayer?.currentPosition ?: pendingPositionMs).coerceAtLeast(0L)
        }
        return position.coerceAtMost(duration ?: Long.MAX_VALUE)
    }

    fun playQueue(
        songs: List<QueuedSong>, index: Int, startPositionMs: Long = 0L,
        playWhenReady: Boolean = true, quality: String? = null,
        input: ApplePlaybackInput,
    ) = onMain {
        if (closed) return@onMain
        val selected = songs.getOrNull(index) ?: return@onMain
        require(songs.all { it.track.source == Source.Apple })
        val previous = _state.value
        val serial = ++requestSerial
        cancelActive(releasePlayer = false, keepDeviceLease = input is ApplePlaybackInput.Device)
        activeInput = input
        this.songs = if (quality == null || selected.quality == quality) songs.toList()
            else songs.toMutableList().apply { this[index] = selected.copy(quality = quality) }
        occurrence = index
        requestedQuality = quality ?: selected.quality
        activeStorefront = when (input) {
            is ApplePlaybackInput.Downloaded -> input.audio.storefront
            is ApplePlaybackInput.Cached -> input.entry.key.storefront
            is ApplePlaybackInput.Device -> input.storefront.normalizedAppleCountry().orEmpty()
            is ApplePlaybackInput.Server -> input.storefront.normalizedAppleCountry().orEmpty()
        }
        activeDownloadedAudio = null
        downloadedFormat = null
        pendingPositionMs = startPositionMs.coerceIn(0L, selected.track.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE)
        timelineInstalled = false
        pendingSeek = null
        loggedOutputSerial = -1L
        loggedOutputStage = false
        pendingSeekLogGeneration = null
        pendingSeekStartedAtMs = null
        loggedSeekStages.clear()
        _state.value = previous.copy(
            connected = false,
            mediaId = "apple:${selected.track.id}",
            title = selected.track.title,
            artist = selected.track.artist,
            artworkUri = selected.track.artwork(600),
            isPlaying = false,
            buffering = playWhenReady,
            durationMs = selected.track.durationMs,
            hasNext = index < this.songs.lastIndex || previous.repeatMode == Player.REPEAT_MODE_ALL,
            hasPrevious = index > 0,
            error = null,
            seekGeneration = previous.seekGeneration + 1,
            queue = this.songs.map { it.track },
            queueIndex = index,
            currentTrack = selected.track,
            quality = null,
            playWhenReady = playWhenReady,
            ended = false,
            bufferedPositionMs = pendingPositionMs,
            qualityLabel = null,
            audioDetails = null,
        )
        if (playWhenReady && (input is ApplePlaybackInput.Server || input is ApplePlaybackInput.Device)) {
            AppleBufferPolicy.update(this, 0L, stalled = false)
        }
        when (input) {
            is ApplePlaybackInput.Downloaded -> startDownloaded(input.audio, serial)
            is ApplePlaybackInput.Cached -> {
                if (!input.entry.isCompleteAppleAudio || input.entry.key.trackId != selected.track.id) {
                    publishError(BackendText.appleCacheSongMismatch)
                    return@onMain
                }
                startCached(input, serial)
            }
            is ApplePlaybackInput.Device -> {
                if (activeStorefront.isEmpty()) {
                    publishError(BackendText.appleCountryInvalid)
                    return@onMain
                }
                if (!playWhenReady) return@onMain
                requestJob = scope.launch {
                    try {
                        val runtime = (appContext as FantasticApp).appleRuntime
                        if (deviceLease == null) {
                            val lease = "playback:${java.util.UUID.randomUUID()}"
                            deviceLease = lease
                            runtime.retainLease(lease)
                        }
                        val deviceSession = runtime.playbackSession()
                        if (input.accountKey.isNotEmpty() && input.accountKey != deviceSession.accountKey) {
                            throw IOException(BackendText.appleCacheSourceMismatch)
                        }
                        if (closed || serial != requestSerial) return@launch
                        val key = PlaybackCacheKey.device(deviceSession.accountKey, activeStorefront, selected.track.id)
                            ?: throw IOException(BackendText.applePlaybackSourceInvalid)
                        val profile = applePlaybackProfile(appContext, prefs)
                        activeProfile = profile
                        val choice = requestedQuality ?: profile.quality
                        activeInput = ApplePlaybackInput.Device(activeStorefront, deviceSession.accountKey)
                        val authorization = ApplePlaybackAuthorization.Device(appContext as FantasticApp, deviceSession)
                        startAuthorizationMonitor(serial, authorization)
                        if (closed || serial != requestSerial) return@launch
                        val decrypt = AppleNativeDecrypt(appContext, appleMediaClient, authorization)
                        val resolved = decrypt.prepare(selected.track.id, choice, profile)
                        if (closed || serial != requestSerial) return@launch
                        authorization.requireCurrent()
                        activateResolved(resolved, decrypt, key, serial)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (!closed && serial == requestSerial) {
                            PlaybackDebugDiagnostics.audio("Apple", selected.track.id, requestedQuality ?: activeProfile.quality,
                                "authorize", "failed", businessCode = 1)
                            publishError(playbackFailureMessage(error, BackendText.applePlaybackFailed))
                        }
                    }
                }
            }
            is ApplePlaybackInput.Server -> {
                if (activeStorefront.isEmpty()) {
                    publishError(BackendText.appleCountryInvalid)
                    return@onMain
                }
                if (SourceStatus.normalizeBaseUrl(input.config.baseUrl) == null) {
                    publishError(BackendText.applePlaybackSourceMissing)
                    return@onMain
                }
                if (!playWhenReady) return@onMain
                requestJob = scope.launch {
                    try {
                        val authorization = ApplePlaybackAuthorization.Server(appContext as FantasticApp, input.config)
                        val key = authorization.cacheKey(activeStorefront, selected.track.id)
                            ?: throw IOException(BackendText.applePlaybackSourceInvalid)
                        activeProfile = applePlaybackProfile(appContext, prefs)
                        val choice = requestedQuality ?: activeProfile.quality
                        startAuthorizationMonitor(serial, authorization)
                        val decrypt = AppleNativeDecrypt(appContext, appleMediaClient, authorization)
                        val resolved = decrypt.prepare(selected.track.id, choice, activeProfile)
                        if (closed || serial != requestSerial) return@launch
                        authorization.requireCurrent()
                        activateResolved(resolved, decrypt, key, serial)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (!closed && serial == requestSerial) {
                            publishError(playbackFailureMessage(error, BackendText.applePlaybackFailed))
                        }
                    }
                }
            }
        }
    }

    fun replaceUpcoming(tail: List<QueuedSong>) = onMain {
        if (occurrence !in songs.indices) return@onMain
        songs = songs.take(occurrence + 1) + tail
        _state.value = _state.value.copy(
            queue = songs.map { it.track },
            hasNext = tail.isNotEmpty() || _state.value.repeatMode == Player.REPEAT_MODE_ALL,
        )
    }

    fun pause() = onMain {
        alacResumeOnFocusGain = false
        val previous = _state.value
        if (!previous.playWhenReady) return@onMain
        clearBufferDemand()
        mediaPlayer?.pause()
        runCatching { alacRun?.output?.pause() }
        pendingPositionMs = position()
        abandonAlacAudioFocus()
        _state.value = previous.copy(playWhenReady = false, isPlaying = false, buffering = false)
    }

    fun seekTo(ms: Long) = onMain {
        val state = _state.value
        if (state.queueIndex !in state.queue.indices) return@onMain
        val duration = state.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
        val downloadedInput = activeInput as? ApplePlaybackInput.Downloaded
        if (downloadedInput != null && activeDownloadPin == null && requestJob?.isActive != true) {
            playQueue(songs, state.queueIndex, ms.coerceIn(0L, duration), state.playWhenReady,
                requestedQuality, downloadedInput)
            return@onMain
        }
        pendingPositionMs = ms.coerceIn(0L, duration)
        clearBufferDemand()
        if (state.playWhenReady && activeResolvedSource != null) AppleBufferPolicy.update(this, 0L, stalled = false)
        val seek = PendingSeek(requestSerial, state.seekGeneration + 1, pendingPositionMs)
        pendingSeek = seek
        pendingSeekStartedAtMs = SystemClock.elapsedRealtime()
        loggedSeekStages.clear()
        val currentAlac = activeAlacSource
        val resolved = when (currentAlac) {
            is AlacSource.Online -> currentAlac.source
            is AlacSource.Cached -> currentAlac.fallback
            else -> null
        }
        val source = if (resolved != null) {
            val index = appleAlacSegmentIndex(resolved.track, pendingPositionMs)
            val completed = resolved.completedCache?.takeIf { it.isCompleteAppleAlac && it.key == resolved.key }
            when {
                resolved.decrypt.hasReplaySegment(resolved.track, index) -> AlacSource.Online(resolved)
                currentAlac is AlacSource.Online && completed != null -> AlacSource.Cached(completed, resolved)
                else -> currentAlac
            }
        } else currentAlac
        val alac = source != null
        val readyTimeline = !alac && timelineInstalled && hasRealMedia3Timeline(activeSerial)
        _state.value = state.copy(ended = false, seekGeneration = seek.seekGeneration,
            isPlaying = if (readyTimeline) state.isPlaying else false,
            buffering = if (readyTimeline) state.buffering else state.playWhenReady,
            bufferedPositionMs = pendingPositionMs)
        pendingSeekLogGeneration = _state.value.seekGeneration
        val id = songs.getOrNull(occurrence)?.track?.id.orEmpty().appleLogToken()
        Log.i("FantasticPlayback", "apple-seek id=$id occurrence=$currentUid request=$requestSerial " +
            "seek=${_state.value.seekGeneration} targetMs=$pendingPositionMs")
        if (activeSerial != requestSerial) return@onMain
        if (source != null) {
            activeAlacSource = source
            activeCachedAudio = (source as? AlacSource.Cached)?.entry
            startAlac(source, requestSerial)
        } else {
            publishMedia3State(requestSerial)
        }
    }

    /** Queue advancement is owned by FantasticSessionPlayer; never consume its prepared UP transition. */
    fun skipTo(index: Int): Boolean = false

    fun setPlaying(playing: Boolean) = onMain {
        val state = _state.value
        if (!playing) {
            pause()
        } else if (state.queueIndex in state.queue.indices && !state.playWhenReady) {
            if (state.ended || state.error != null) {
                val input = when (val previous = activeInput ?: return@onMain) {
                    is ApplePlaybackInput.Device -> previous.copy(accountKey = "")
                    is ApplePlaybackInput.Server -> previous.copy(config = prefs.serverState.value)
                    else -> previous
                }
                playQueue(songs, state.queueIndex, if (state.ended) 0L else pendingPositionMs,
                    true, requestedQuality, input)
            } else {
                _state.value = state.copy(playWhenReady = true, buffering = true, ended = false)
                if (isCurrent(activeSerial)) {
                    mediaPlayer?.play()
                    if (mediaPlayer != null) publishMedia3State(activeSerial)
                }
                val run = alacRun?.takeIf { isCurrentAlac(it.serial, it.generation) }
                if (run != null) {
                    when (requestAlacAudioFocus()) {
                        AlacFocusResult.GRANTED -> run.output.play()
                        AlacFocusResult.DELAYED -> Unit
                        AlacFocusResult.FAILED -> {
                            publishError(BackendText.audioFocusUnavailable)
                            return@onMain
                        }
                    }
                    publishAlacState(run)
                }
                if (run == null && (mediaPlayer == null || !isCurrent(activeSerial)) &&
                    requestJob?.isActive != true && alacJob?.isActive != true) {
                    val source = activeAlacSource
                    if (source != null && isCurrent(requestSerial)) {
                        startAlac(source, requestSerial)
                    } else {
                        val input = activeInput ?: return@onMain
                        playQueue(songs, state.queueIndex, pendingPositionMs, true, requestedQuality, input)
                    }
                }
            }
        }
    }

    fun stop() = onMain {
        val repeatMode = _state.value.repeatMode
        ++requestSerial
        cancelActive(releasePlayer = true)
        activeInput = null
        activeDownloadedAudio = null
        downloadedFormat = null
        songs = emptyList()
        occurrence = -1
        requestedQuality = null
        pendingPositionMs = 0L
        _state.value = PlayerState(connected = false, repeatMode = repeatMode)
    }

    fun setRepeatMode(mode: Int) = onMain {
        if (_state.value.repeatMode != mode) _state.value = _state.value.copy(repeatMode = mode)
    }


    fun close() = onMain {
        if (closed) return@onMain
        closed = true
        ++requestSerial
        cancelActive(releasePlayer = true)
        activeInput = null
        activeDownloadedAudio = null
        downloadedFormat = null
        songs = emptyList()
        occurrence = -1
        _state.value = PlayerState()
        scope.cancel()
    }

    private fun activateResolved(resolved: AppleResolvedTrack, decrypt: AppleNativeDecrypt, key: PlaybackCacheKey,
        serial: Long) {
        val song = songs.getOrNull(occurrence) ?: return
        val source = AppleResolvedSource(resolved, decrypt, key)
        activeResolvedSource = source
        activeTrack = resolved
        activeSerial = serial
        emittedRenditionSerial = -1L
        bindOriginCache(source)
        decrypt.onOriginRestored = {
            scope.launch {
                if (isCurrent(serial) && activeResolvedSource === source) {
                    bindOriginCache(source)
                    if (loggedOutputSerial == serial) emitRendition(source, serial)
                }
            }
        }
        val duration = resolved.media.durationMs.takeIf { it > 0L } ?: song.track.durationMs
        _state.value = _state.value.copy(connected = true, buffering = _state.value.playWhenReady, durationMs = duration,
            quality = resolved.variant.audioQuality, qualityLabel = resolved.variant.audioQualityLabel(),
            audioDetails = reportedAudioDetails(resolved.variant.codecs, resolved.variant.sampleRate,
                resolved.variant.bitDepth, resolved.variant.channels, resolved.variant.bandwidth, "变体带宽"))
        if (resolved.variant.isAlac && !resolved.variant.widevine) {
            releaseMediaPlayer()
            startAlac(AlacSource.Online(source), serial)
        } else {
            activeAlacSource = null
            startMedia3(resolved, decrypt, serial)
        }
    }

    private fun bindOriginCache(source: AppleResolvedSource) {
        val origin = source.decrypt.originTrack(source.track) ?: return
        if (boundCacheOrigin === origin) return
        boundCacheOrigin = origin
        source.decrypt.bindSegmentCache(cache.openAppleSegments(source.key, origin))
    }

    private fun emitRendition(source: AppleResolvedSource, serial: Long) {
        if (!isCurrent(serial) || activeResolvedSource !== source) return
        val song = songs.getOrNull(occurrence) ?: return
        val track = source.track
        val replayOnly = source.decrypt.originTrack(track) == null
        if (emittedRenditionSerial == serial && (!emittedReplayOnly || replayOnly)) return
        if (replayOnly && (track.variant.widevine || track.media.segments.indices.any {
                !source.decrypt.hasReplaySegment(track, it)
            })) return
        emittedRenditionSerial = serial
        emittedReplayOnly = replayOnly
        onRendition(PlaybackRendition(song.track, song.uid, requestedQuality ?: activeProfile.quality,
            track.variant.audioQuality, _state.value.durationMs, serial.toString(),
            appleGroup = track.variant.groupId, appleCodecs = track.variant.codecs, appleProfile = activeProfile,
            appleMode = if (track.variant.isAlac && !track.variant.widevine) "alac" else "mse",
            resolvedApple = source, appleReplayOnly = replayOnly, key = source.key))
    }

    private fun startCached(input: ApplePlaybackInput.Cached, serial: Long) {
        activeSerial = serial
        activeCachedAudio = input.entry
        cache.pinCurrent(input.entry.fileId)
        requestJob = scope.launch {
            var preparedReader: AppleAlacFileReader? = null
            try {
                val lease = cache.acquire(input.entry.fileId) ?: throw AppleAlacCacheException(BackendText.alacCacheReadFailed)
                when (val audio = AppleAlacFileReader.openAudio(lease.file, lease)) {
                    is AppleAudioFile.Alac -> {
                        preparedReader = audio.reader
                        if (!isCurrent(serial)) throw CancellationException()
                        if (!input.entry.isCompleteAppleAlac) throw AppleAlacCacheException(BackendText.alacCacheFormatInvalid)
                        releaseMediaPlayer()
                        startAlac(AlacSource.Cached(input.entry, input.fallback), serial, preparedReader)
                        preparedReader = null
                    }
                    is AppleAudioFile.Media3 -> {
                        if (!isCurrent(serial)) throw CancellationException()
                        if (input.entry.isCompleteAppleAlac || !MimeTypes.isAudio(audio.format.sampleMimeType) ||
                            input.entry.durationMs > 10_000L && audio.durationMs + 5_000L < input.entry.durationMs) {
                            throw AppleAlacCacheException(BackendText.alacCacheFormatInvalid)
                        }
                        downloadedFormat = audio.format
                        val item = MediaItem.Builder().setMediaId("apple:${input.entry.key.trackId}")
                            .setUri(playbackCacheUri(input.entry.fileId)).setTag(serial).build()
                        val media = ProgressiveMediaSource.Factory(DataSource.Factory {
                            CachedAudioDataSource(cache, androidx.media3.datasource.FileDataSource())
                        }).createMediaSource(item)
                        val player = ensureMediaPlayer()
                        timelineInstalled = false
                        _state.value = _state.value.copy(connected = true, durationMs = audio.durationMs,
                            isPlaying = false, buffering = _state.value.playWhenReady)
                        player.playWhenReady = _state.value.playWhenReady
                        player.setMediaSource(media, if (pendingSeekFor(serial) != null) 0L else pendingPositionMs)
                        player.prepare()
                        publishMedia3State(serial)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                if (isCurrent(serial)) recoverCached(input.entry, serial)
            } finally {
                preparedReader?.let { reader -> withContext(NonCancellable + Dispatchers.IO) { reader.close() } }
            }
        }
    }

    private fun recoverCached(entry: PlaybackCacheEntry, serial: Long) {
        if (!isCurrent(serial)) return
        val input = activeInput as? ApplePlaybackInput.Cached
        val source = (activeAlacSource as? AlacSource.Cached)?.fallback ?: input?.fallback
        val targetMs = position()
        val playing = _state.value.playWhenReady
        cache.invalidate(entry.fileId)
        cache.pinCurrent(null)
        activeCachedAudio = null
        if (source != null) {
            source.completedCache = null
            val restoredSerial = ++requestSerial
            cancelActive(releasePlayer = true,
                keepDeviceLease = source.decrypt.authorization is ApplePlaybackAuthorization.Device)
            activeInput = input?.origin ?: activeInput
            pendingPositionMs = targetMs
            _state.value = _state.value.copy(isPlaying = false, buffering = playing,
                seekGeneration = _state.value.seekGeneration + 1, bufferedPositionMs = targetMs)
            loggedOutputSerial = -1L
            activateResolved(source.track, source.decrypt, source.key, restoredSerial)
            startAuthorizationMonitor(restoredSerial, source.decrypt.authorization)
        } else if (input != null) {
            playQueue(songs, occurrence, targetMs, playing, requestedQuality, input.origin)
        } else {
            publishError(BackendText.appleCacheSourceMismatch)
        }
    }

    /** Segment or generated-playlist failures continue the preparation's cursor, not a fresh chain. */
    private fun retryAppleQuality(error: Throwable): Boolean {
        val source = activeResolvedSource ?: return false
        val failure = error.appleQualityFailure() ?: return false
        if (!source.decrypt.canFallBack(source.track, failure)) return false
        val position = position()
        val serial = ++requestSerial
        cancelActive(releasePlayer = true, keepDeviceLease = true)
        pendingPositionMs = position
        _state.value = _state.value.copy(isPlaying = false, buffering = _state.value.playWhenReady,
            quality = null, qualityLabel = null, audioDetails = null, error = null,
            bufferedPositionMs = position, seekGeneration = _state.value.seekGeneration + 1)
        requestJob = scope.launch {
            try {
                val (decrypt, track) = source.decrypt.fallBack(source.track, failure, AppleSegmentPriority.Playback)
                if (closed || serial != requestSerial) return@launch
                decrypt.authorization.requireCurrent()
                startAuthorizationMonitor(serial, decrypt.authorization)
                activateResolved(track, decrypt, source.key, serial)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (next: Exception) {
                if (!closed && serial == requestSerial) publishError(playbackFailureMessage(next, BackendText.applePlaybackFailed))
            }
        }
        return true
    }

    private fun playbackFailureMessage(error: Throwable, fallback: String): String {
        val local = error.appleQualityFailure() as? AppleLocalVerificationFailure
        return local?.let { BackendText.appleLocalVerificationFailed(it.point.code) }
            ?: error.message?.takeIf(String::isNotBlank) ?: fallback
    }

    private fun startMedia3(track: AppleResolvedTrack, decrypt: AppleNativeDecrypt, serial: Long) {
        abandonAlacAudioFocus()
        if (finishAtResolvedEnd(track)) return
        val playWhenReady = _state.value.playWhenReady
        val mediaItemBuilder = MediaItem.Builder()
            .setMediaId("apple:${songs.getOrNull(occurrence)?.track?.id.orEmpty()}")
            .setUri(Uri.parse("apple-native://$serial/playlist.m3u8"))
            .setTag(serial)
        val drmManager = if (track.variant.widevine) appleWidevineSessionManager(track, decrypt.authorization) else null
        if (drmManager != null) {
            mediaItemBuilder.setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                .setLicenseUri("https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense")
                .setMultiSession(false).build())
        }
        media3Segments?.close()
        val segments = AppleMedia3Segments(decrypt.segmentSource(track, AppleSegmentPriority.Playback))
            .also { media3Segments = it }
        val sourceFactory = HlsMediaSource.Factory(DataSource.Factory {
            AppleNativeDataSource(appContext, decrypt, track, serial, segments)
        }).setAllowChunklessPreparation(false)
        if (drmManager != null) sourceFactory.setDrmSessionManagerProvider { drmManager }
        val source = sourceFactory.createMediaSource(mediaItemBuilder.build())
        val player = ensureMediaPlayer()
        timelineInstalled = false
        val startPositionMs = if (pendingSeekFor(serial) != null) 0L else pendingPositionMs
        _state.value = _state.value.copy(connected = true, isPlaying = false, buffering = playWhenReady)
        player.playWhenReady = playWhenReady
        player.setMediaSource(source, startPositionMs)
        player.prepare()
        mediaBufferMonitor = scope.launch {
            while (isCurrent(serial) && media3Segments === segments && !_state.value.ended) {
                delay(500L)
                if (!player.playWhenReady) state.first { it.playWhenReady || it.ended }
                if (isCurrent(serial) && player.playWhenReady) publishMedia3State(serial)
            }
        }
        publishMedia3State(serial)
    }
    private fun startDownloaded(audio: OfflineAudio, serial: Long) {
        val pin = downloads.pin(audio.fileId)
        if (pin == null || pin.audio.fileId != audio.fileId) {
            pin?.close()
            Log.w("FantasticPlayback", "apple-download-open id=${audio.fileId.appleLogToken()} reason=unavailable")
            publishError(BackendText.offlineFileUnavailable)
            return
        }
        activeDownloadPin = pin
        activeDownloadSerial = serial
        activeDownloadedAudio = pin.audio
        activeSerial = serial
        activeTrack = null
        activeAlacSource = null
        _state.value = _state.value.copy(connected = true, buffering = _state.value.playWhenReady)
        requestJob = scope.launch {
            var preparedReader: AppleAlacFileReader? = null
            try {
                val lease = pin.acquire() ?: throw IOException(BackendText.offlineFileUnavailable)
                when (val file = AppleAlacFileReader.openAudio(pin.audio.file, lease)) {
                    is AppleAudioFile.Alac -> {
                        preparedReader = file.reader
                        if (!isCurrent(serial)) throw CancellationException()
                        val source = AlacSource.Downloaded(pin.audio, pin)
                        activeAlacSource = source
                        _state.value = _state.value.copy(durationMs = file.reader.durationMs)
                        startAlac(source, serial, preparedReader)
                        preparedReader = null
                    }
                    is AppleAudioFile.Media3 -> {
                        if (!isCurrent(serial)) throw CancellationException()
                        activeAlacSource = null
                        downloadedFormat = file.format
                        _state.value = _state.value.copy(durationMs = file.durationMs)
                        startDownloadedMedia3(pin.audio, pin, file.format, file.durationMs, serial)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isCurrent(serial)) {
                    Log.w("FantasticPlayback", "apple-download-open id=${audio.fileId.appleLogToken()} " +
                        "reason=${error.javaClass.simpleName}")
                    publishError(downloadFailureMessage(error, audio))
                }
            } finally {
                preparedReader?.let { reader ->
                    withContext(NonCancellable) { runCatching { reader.close() } }
                }
            }
        }
    }

    private fun startDownloadedMedia3(
        audio: OfflineAudio,
        pin: OfflineAudioPin,
        format: Format,
        durationMs: Long,
        serial: Long,
    ) {
        val mime = format.sampleMimeType ?: throw IOException(BackendText.offlineAudioFormatInvalid)
        val item = MediaItem.Builder()
            .setMediaId("apple:${songs.getOrNull(occurrence)?.track?.id.orEmpty()}")
            .setUri(Uri.Builder().scheme("downloaded-audio").authority(audio.fileId).build())
            .setMimeType(mime)
            .setTag(serial)
            .build()
        val source = ProgressiveMediaSource.Factory(DataSource.Factory { DownloadedAudioDataSource(pin) })
            .createMediaSource(item)
        val player = ensureMediaPlayer()
        timelineInstalled = false
        val startPositionMs = if (pendingSeekFor(serial) != null) 0L else pendingPositionMs
        _state.value = _state.value.copy(connected = true, durationMs = durationMs,
            isPlaying = false, buffering = _state.value.playWhenReady)
        player.playWhenReady = _state.value.playWhenReady
        player.setMediaSource(source, startPositionMs)
        player.prepare()
        publishMedia3State(serial)
    }

    private fun ensureMediaPlayer(): ExoPlayer {
        mediaPlayer?.let { return it }
        val player = ExoPlayer.Builder(appContext)
            .setAudioAttributes(
                androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(mediaListener)
        player.addAnalyticsListener(mediaAnalyticsListener)
        mediaPlayer = player
        return player
    }

    private fun ownsMediaItem(player: ExoPlayer, serial: Long): Boolean =
        player.currentMediaItem?.localConfiguration?.tag == serial

    private val mediaAnalyticsListener = object : AnalyticsListener {
        override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) = onMain {
            if (eventTime.windowIndex !in 0 until eventTime.timeline.windowCount) return@onMain
            val item = eventTime.timeline.getWindow(eventTime.windowIndex, Timeline.Window()).mediaItem
            val serial = item.localConfiguration?.tag as? Long ?: return@onMain
            val player = mediaPlayer ?: return@onMain
            if (!isCurrent(serial) || !ownsMediaItem(player, serial)) return@onMain
            media3OutputSerial = serial
            publishMedia3State(serial)
        }
    }

    private val mediaListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = onMain { publishMedia3State(activeSerial) }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = onMain {
            publishMedia3State(activeSerial)
        }

        override fun onPlaybackStateChanged(playbackState: Int) = onMain { publishMedia3State(activeSerial) }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) = onMain { publishMedia3State(activeSerial) }

        override fun onPlayerError(error: PlaybackException) = onMain {
            val serial = activeSerial
            val player = mediaPlayer ?: return@onMain
            if (!isCurrent(serial) || !ownsMediaItem(player, serial)) return@onMain
            val cached = activeCachedAudio
            if (cached != null && (error.errorCode in 2000..3999 ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED)) {
                recoverCached(cached, serial)
                return@onMain
            }
            if (retryAppleQuality(error)) return@onMain
            pendingPositionMs = position()
            val audio = activeDownloadedAudio
            val message = when {
                activeTrack?.variant?.widevine == true -> AppleWidevineCallback.LICENSE_REJECTED
                audio != null -> downloadFailureMessage(error, audio)
                else -> playbackFailureMessage(error, BackendText.applePlaybackFailed)
            }
            publishError(message)
        }
    }

    private fun hasRealMedia3Timeline(serial: Long): Boolean {
        val player = mediaPlayer ?: return false
        if (!isCurrent(serial) || !ownsMediaItem(player, serial)) return false
        val timeline = player.currentTimeline
        val index = player.currentMediaItemIndex
        return index in 0 until timeline.windowCount && !timeline.getWindow(index, mediaWindow).isPlaceholder
    }

    private fun publishMedia3State(serial: Long) {
        val player = mediaPlayer ?: return
        if (!isCurrent(serial) || !ownsMediaItem(player, serial)) return
        if (!hasRealMedia3Timeline(serial)) {
            timelineInstalled = false
            val state = _state.value
            _state.value = state.copy(isPlaying = false, buffering = state.playWhenReady,
                bufferedPositionMs = pendingPositionMs)
            return
        }
        timelineInstalled = true
        val seek = pendingSeekFor(serial)
        if (seek != null) {
            pendingSeek = null
            media3Segments?.seek()
            player.seekTo(seek.targetMs)
        }
        pendingPositionMs = player.currentPosition.coerceAtLeast(0L)
        val downloaded = activeDownloadedAudio != null
        val mode = when { activeCachedAudio != null -> "cache-media3"; downloaded -> "download-media3"; else -> "mse" }
        if (player.playbackState == Player.STATE_READY) logSeekOutput(serial, mode)
        if (player.isPlaying && media3OutputSerial == serial) publishOutputStarted(serial, mode)
        val ended = player.playbackState == Player.STATE_ENDED
        val loaded = player.bufferedPosition.coerceAtLeast(pendingPositionMs)
        val buffered = if (activeTrack?.variant?.widevine == false) media3Segments?.bufferedUntil(loaded) ?: loaded else loaded
        val buffering = player.playbackState == Player.STATE_BUFFERING
        updateBufferDemand(media3Segments != null && player.playWhenReady && !ended &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            pendingPositionMs, buffered, buffering, player.isPlaying)
        _state.value = _state.value.copy(
            connected = true,
            isPlaying = player.isPlaying,
            playWhenReady = player.playWhenReady,
            buffering = buffering,
            ended = ended,
            bufferedPositionMs = buffered,
        )
        if (ended && downloaded) releaseDownloadedPin(serial)
    }

    private fun finishAtResolvedEnd(track: AppleResolvedTrack): Boolean {
        val duration = track.media.durationMs.takeIf { it > 0L } ?: _state.value.durationMs.takeIf { it > 0L }
        pendingPositionMs = pendingPositionMs.coerceIn(0L, duration ?: Long.MAX_VALUE)
        if (duration == null || pendingPositionMs < duration || track.media.segments.isEmpty()) return false
        clearBufferDemand()
        _state.value = _state.value.copy(isPlaying = false, buffering = false, ended = true,
            bufferedPositionMs = pendingPositionMs)
        return true
    }

    private fun startAlac(
        source: AlacSource,
        serial: Long,
        preparedReader: AppleAlacFileReader? = null,
    ) {
        val generation = _state.value.seekGeneration
        val prepared = AtomicReference(preparedReader)
        if (!isCurrentAlac(serial, generation)) {
            prepared.getAndSet(null)?.let(::closePreparedReader)
            return
        }
        val target = pendingSeekFor(serial)?.targetMs ?: pendingPositionMs
        pendingSeek = null
        activeAlacSource = source
        cancelAlacRun()
        if (source is AlacSource.Online && _state.value.playWhenReady) AppleBufferPolicy.update(this, 0L, stalled = false)
        else clearBufferDemand()
        val job = scope.launch {
            try {
                alacRunMutex.withLock {
                    if (!isCurrentAlac(serial, generation)) return@withLock
                    logSeekStage(serial, generation, "cleanup")
                    try {
                        playAlac(source, serial, generation, target, prepared)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (isCurrentAlac(serial, generation)) {
                            if (error is AppleAlacCacheException && source is AlacSource.Cached) {
                                recoverCached(source.entry, serial)
                            } else if (!retryAppleQuality(error)) {
                                val message = if (source is AlacSource.Downloaded)
                                    downloadFailureMessage(error, source.audio)
                                else playbackFailureMessage(error, BackendText.alacPlaybackFailed)
                                publishError(message)
                            }
                        }
                    }
                }
            } finally {
                prepared.getAndSet(null)?.let { reader ->
                    withContext(NonCancellable + Dispatchers.IO) { reader.close() }
                }
            }
        }
        alacJob = job
        job.invokeOnCompletion { prepared.getAndSet(null)?.let(::closePreparedReader) }
    }

    private fun closePreparedReader(reader: AppleAlacFileReader) {
        scope.launch(NonCancellable + Dispatchers.IO) { reader.close() }
    }

    private suspend fun playAlac(
        source: AlacSource,
        serial: Long,
        generation: Int,
        startAtMs: Long,
        preparedReader: AtomicReference<AppleAlacFileReader?>,
    ) = supervisorScope {
        var reader: AppleAlacReader? = null
        var handle = 0L
        var output: AudioSink? = null
        var run: AlacRun? = null
        var monitor: Job? = null
        var targetSeek: Deferred<Long>? = null
        var failure: Throwable? = null
        var normalEnd = false
        fun decodeFailure(message: String): Nothing {
            if (source is AlacSource.Cached) throw AppleAlacCacheException(BackendText.alacCacheFormatInvalid, IOException(message))
            throw IOException(message)
        }
        try {
            awaitPlayWhenReady(serial, generation)
            val opened = when (source) {
                is AlacSource.Online -> AppleAlacStreamReader(source.source, this)
                is AlacSource.Cached -> {
                    preparedReader.getAndSet(null) ?: run {
                        val lease = cache.acquire(source.entry.fileId) ?: throw AppleAlacCacheException(BackendText.alacCacheReadFailed)
                        AppleAlacFileReader.open(lease.file, lease)
                    }
                }
                is AlacSource.Downloaded -> preparedReader.getAndSet(null) ?: run {
                    val lease = source.pin.acquire() ?: throw IOException(BackendText.offlineFileUnavailable)
                    AppleAlacFileReader.openKnownAlac(source.audio.file, lease)
                }
            }
            reader = opened
            if (!isCurrentAlac(serial, generation)) throw CancellationException()
            if (source is AlacSource.Cached) {
                val expected = maxOf(source.entry.durationMs, songs.getOrNull(occurrence)?.track?.durationMs ?: 0L)
                if (expected > 10_000L && opened.durationMs + 5_000L < expected) {
                    throw AppleAlacCacheException(BackendText.alacCacheFormatInvalid, IOException(BackendText.previewOnly))
                }
                Log.i("FantasticPlayback", "apple-route id=${source.entry.key.trackId.appleLogToken()} " +
                    "occurrence=$currentUid request=$serial path=cache-alac file=${source.entry.fileId}")
            }
            if (source is AlacSource.Downloaded) {
                Log.i("FantasticPlayback", "apple-route id=${songs.getOrNull(occurrence)?.track?.id.orEmpty().appleLogToken()} " +
                    "occurrence=$currentUid request=$serial path=download-alac file=${source.audio.fileId}")
            }
            val duration = opened.durationMs.takeIf { it > 0L }
            val target = startAtMs.coerceIn(0L, duration ?: Long.MAX_VALUE)
            pendingPositionMs = target
            if (duration != null) _state.value = _state.value.copy(durationMs = duration)
            if (duration != null && target == duration) {
                clearBufferDemand()
                _state.value = _state.value.copy(isPlaying = false, buffering = false, ended = true,
                    bufferedPositionMs = target)
                normalEnd = true
                return@supervisorScope
            }
            handle = AlacDecoder.openSafe(opened.cookie)
            if (handle == 0L) decodeFailure(BackendText.alacQualityMissing)
            val channels = AlacDecoder.channels(handle)
            val sampleRate = AlacDecoder.sampleRate(handle)
            val bits = AlacDecoder.bits(handle)
            if (channels !in 1..8 || sampleRate <= 0 || bits != 16 && bits != 20 && bits != 24 && bits != 32) {
                decodeFailure(BackendText.alacDecoderInitFailed)
            }
            val createdOutput = buildAlacOutput(sampleRate, channels, bits)
            output = createdOutput
            if (requestAlacAudioFocus() == AlacFocusResult.FAILED) throw IOException(BackendText.audioFocusUnavailable)
            // A delayed focus grant may overlap target I/O, but a denied grant must not fetch it.
            targetSeek = async { opened.seekTo(target) }
            val cacheFileId = (source as? AlacSource.Cached)?.entry?.fileId
            val currentRun = AlacRun(serial, generation, createdOutput, handle, sampleRate, channels, bits, cacheFileId,
                target, opened as? AppleAlacStreamReader)
            run = currentRun
            val frameBytes = channels * if (bits == 16) 2 else 4
            val direct = ByteBuffer.allocateDirect(Math.multiplyExact(opened.maxBlock, frameBytes))
                .order(ByteOrder.LITTLE_ENDIAN)
            val firstPacketTimeUs = targetSeek.await()
            logSeekStage(serial, generation, "target-ready")
            var skipFrames = Math.multiplyExact(maxOf(0L, Math.subtractExact(currentRun.startPositionUs, firstPacketTimeUs)),
                sampleRate.toLong()) / 1_000_000L
            awaitPlayWhenReady(serial, generation)
            alacRun = currentRun
            if (cacheFileId != null) cache.pinCurrent(cacheFileId)
            // A user pause during target I/O may have abandoned the first focus request.
            if (requestAlacAudioFocus() == AlacFocusResult.FAILED) throw IOException(BackendText.audioFocusUnavailable)
            if (alacFocusDucked) createdOutput.setVolume(0.2f)
            publishAlacState(currentRun)
            awaitPlayWhenReady(serial, generation)
            createdOutput.play()
            monitor = launch {
                while (isCurrentAlac(serial, generation)) {
                    publishAlacState(currentRun)
                    delay(100L)
                }
            }
            while (true) {
                awaitPlayWhenReady(serial, generation)
                val packet = opened.readPacket() ?: break
                val decoderHandle = currentRun.handle
                direct.clear()
                val frames = withContext(Dispatchers.Default) { AlacDecoder.decodeIntoSafe(decoderHandle, packet, direct) }
                if (frames <= 0 || frames > opened.maxBlock) {
                    decodeFailure(BackendText.alacSegmentDecodeFailed)
                }
                val skipped = minOf(skipFrames, frames.toLong()).toInt()
                skipFrames -= skipped
                if (skipped == frames) continue
                direct.limit(Math.multiplyExact(frames, frameBytes))
                direct.position(Math.multiplyExact(skipped, frameBytes))
                if (currentRun.submittedFrames == 0L) logSeekStage(serial, generation, "first-pcm")
                writeAlacPcm(currentRun, frames - skipped, direct)
            }
            if (currentRun.submittedFrames == 0L) decodeFailure(BackendText.appleAudioTrackEmpty)
            currentRun.sourceEnded = true
            // Source EOF is not output EOF: repeatedly drain the processors and platform output.
            while (true) {
                awaitPlayWhenReady(serial, generation)
                currentRun.output.playToEndOfStream()
                if (currentRun.output.isEnded) break
                delay(10L)
            }
            pendingPositionMs = position()
            clearBufferDemand()
            _state.value = _state.value.copy(isPlaying = false, buffering = false, ended = true,
                bufferedPositionMs = pendingPositionMs)
            normalEnd = true
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    monitor?.cancelAndJoin()
                    targetSeek?.cancelAndJoin()
                    val currentOutput = run?.output ?: output
                    try {
                        val ownsFocus = isCurrentAlac(serial, generation) && (run == null || alacRun === run)
                        if (run != null && alacRun === run) {
                            if (isCurrentAlac(serial, generation)) pendingPositionMs = position()
                            alacRun = null
                            if (run.cacheFileId != null) cache.pinCurrent(null)
                        }
                        if (source is AlacSource.Downloaded && normalEnd && isCurrentAlac(serial, generation) &&
                            activeDownloadPin === source.pin) {
                            releaseDownloadedPin(serial)
                        }
                        runCatching { currentOutput?.pause() }
                        if (ownsFocus) abandonAlacAudioFocus()
                        withContext(Dispatchers.IO) { reader?.close() }
                    } finally {
                        try { currentOutput?.let(::releaseAlacOutput) }
                        finally { AlacDecoder.closeSafe(handle) }
                    }
                }
            } catch (cleanup: Throwable) {
                val original = failure
                if (original != null) original.addSuppressed(cleanup) else throw cleanup
            }
        }
    }

    private fun publishAlacState(run: AlacRun) {
        if (alacRun !== run || !isCurrentAlac(run.serial, run.generation)) return
        val state = _state.value
        if (state.ended) return
        val absolutePosition = position()
        val playing = state.playWhenReady && alacFocusGranted && run.outputStarted &&
            run.output.hasPendingData() && absolutePosition > run.previousOutputSamplePositionMs
        run.previousOutputSamplePositionMs = absolutePosition
        val buffering = state.playWhenReady && alacFocusGranted && !playing
        pendingPositionMs = absolutePosition
        if (playing && !state.isPlaying) publishOutputStarted(run.serial, "alac")
        val buffered = run.stream?.bufferedUntil(absolutePosition) ?: maxOf(absolutePosition, state.durationMs)
        updateBufferDemand(run.stream != null && state.playWhenReady && alacFocusGranted,
            absolutePosition, buffered, buffering, playing)
        // Publish clock corrections even when the playing/buffering flags did not change.
        _state.value = _state.value.copy(isPlaying = playing, buffering = buffering,
            bufferedPositionMs = buffered, outputPositionMs = absolutePosition)
    }

    private fun clearBufferDemand() {
        stallStarted = 0L
        AppleBufferPolicy.clear(this)
    }

    private fun updateBufferDemand(online: Boolean, at: Long, buffered: Long, buffering: Boolean, playing: Boolean) {
        val state = _state.value
        if (!online) {
            clearBufferDemand()
            return
        }
        // Count only interruptions after output advanced. Initial preparation and seeks are not stalls.
        if (buffering && state.isPlaying && stallStarted == 0L) {
            stallStarted = SystemClock.elapsedRealtime()
            AppleBufferPolicy.slowRead()
        } else if (playing && stallStarted != 0L) {
            PlaybackDebugDiagnostics.timing("apple-stall", SystemClock.elapsedRealtime() - stallStarted)
            stallStarted = 0L
        }
        val complete = state.durationMs > 0L && buffered >= state.durationMs
        AppleBufferPolicy.update(this, if (complete) null else buffered - at, buffering)
    }

    private suspend fun awaitPlayWhenReady(serial: Long, generation: Int) {
        while (true) {
            coroutineContext.ensureActive()
            if (!isCurrentAlac(serial, generation)) throw CancellationException()
            if (_state.value.playWhenReady && (!alacFocusActive || alacFocusGranted)) return
            delay(40L)
        }
    }

    private fun requestAlacAudioFocus(): AlacFocusResult {
        if (alacFocusActive) {
            if (alacFocusGranted) return AlacFocusResult.GRANTED
            if (alacFocusDelayed || alacResumeOnFocusGain) return AlacFocusResult.DELAYED
        }
        abandonAlacAudioFocus()
        val epoch = alacFocusEpoch
        val serial = requestSerial
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(alacAudioAttributes)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener({ change ->
                onMain {
                    if (epoch == alacFocusEpoch && alacFocusActive && isCurrent(serial)) {
                        handleAlacAudioFocusChange(change)
                    }
                }
            }, main)
            .build()
        alacFocusRequest = request
        alacFocusActive = true
        return when (audioManager.requestAudioFocus(request)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                alacFocusGranted = true
                Log.i("FantasticPlayback", "apple-focus request=granted")
                AlacFocusResult.GRANTED
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                alacFocusDelayed = true
                Log.i("FantasticPlayback", "apple-focus request=delayed")
                AlacFocusResult.DELAYED
            }
            else -> {
                abandonAlacAudioFocus()
                Log.i("FantasticPlayback", "apple-focus request=failed")
                AlacFocusResult.FAILED
            }
        }
    }

    private fun abandonAlacAudioFocus() {
        val request = alacFocusRequest
        ++alacFocusEpoch
        alacFocusRequest = null
        alacFocusActive = false
        alacFocusGranted = false
        alacFocusDelayed = false
        alacResumeOnFocusGain = false
        if (alacFocusDucked) runCatching { alacRun?.output?.setVolume(1.0f) }
        alacFocusDucked = false
        if (request != null) audioManager.abandonAudioFocusRequest(request)
    }

    private fun handleAlacAudioFocusChange(change: Int) {
        if (!alacFocusActive) return
        val run = alacRun?.takeIf { isCurrentAlac(it.serial, it.generation) }
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                Log.i("FantasticPlayback", "apple-focus change=gain")
                val resume = alacFocusGranted || alacFocusDelayed || alacResumeOnFocusGain
                alacFocusGranted = true
                alacFocusDelayed = false
                alacResumeOnFocusGain = false
                alacFocusDucked = false
                run?.output?.setVolume(1.0f)
                if (run != null) {
                    if (resume && _state.value.playWhenReady) run.output.play()
                    publishAlacState(run)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                clearBufferDemand()
                Log.i("FantasticPlayback", "apple-focus change=loss")
                pendingPositionMs = position()
                run?.output?.pause()
                _state.value = _state.value.copy(playWhenReady = false, isPlaying = false,
                    buffering = false, bufferedPositionMs = pendingPositionMs)
                // Flushing discards queued frames; reopen the decoder at the saved head on manual play.
                cancelAlacRun()
                abandonAlacAudioFocus()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                clearBufferDemand()
                Log.i("FantasticPlayback", "apple-focus change=loss-transient")
                pendingPositionMs = position()
                alacFocusGranted = false
                alacFocusDelayed = false
                alacResumeOnFocusGain = _state.value.playWhenReady
                run?.output?.pause()
                _state.value = _state.value.copy(isPlaying = false, buffering = false,
                    bufferedPositionMs = pendingPositionMs)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                Log.i("FantasticPlayback", "apple-focus change=loss-transient-duck")
                alacFocusDucked = true
                run?.output?.setVolume(0.2f)
            }
        }
    }

    private fun buildAlacOutput(sampleRate: Int, channels: Int, bits: Int, enableFloatOutput: Boolean = true): AudioSink {
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setSampleRate(sampleRate)
            .setChannelCount(channels)
            .setPcmEncoding(if (bits == 16) C.ENCODING_PCM_16BIT else C.ENCODING_PCM_FLOAT)
            .build()
        val sink = DefaultAudioSink.Builder(appContext)
            .setEnableFloatOutput(enableFloatOutput)
            .build()
        try {
            sink.setAudioAttributes(androidx.media3.common.AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build())
            sink.configure(format, 0, null)
            return sink
        } catch (error: Throwable) {
            try { releaseAlacOutput(sink) } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    private fun releaseAlacOutput(output: AudioSink) {
        try { output.reset() }
        finally { output.release() }
    }

    private suspend fun writeAlacPcm(
        run: AlacRun,
        frames: Int,
        direct: ByteBuffer,
    ) {
        val frameBytes = run.channels * if (run.bits == 16) 2 else 4
        val startPosition = direct.position()
        val presentationTimeUs = Math.addExact(run.startPositionUs,
            Math.multiplyExact(run.submittedFrames, 1_000_000L) / run.sampleRate)
        var floatFailure: AudioSink.InitializationException? = null
        while (true) {
            awaitPlayWhenReady(run.serial, run.generation)
            val before = direct.position()
            val handled = try {
                run.output.handleBuffer(direct, presentationTimeUs, 1)
            } catch (error: AudioSink.InitializationException) {
                if (run.bits == 16 || run.floatFallbackAttempted || run.outputStarted ||
                    run.submittedFrames != 0L || direct.position() != startPosition) {
                    floatFailure?.let(error::addSuppressed)
                    throw error
                }
                run.floatFallbackAttempted = true
                floatFailure = error
                try {
                    releaseAlacOutput(run.output)
                    run.output = buildAlacOutput(run.sampleRate, run.channels, run.bits, enableFloatOutput = false)
                    run.output.setVolume(if (alacFocusDucked) 0.2f else 1.0f)
                    run.output.play()
                } catch (fallback: Throwable) {
                    fallback.addSuppressed(error)
                    throw fallback
                }
                continue
            }
            val consumed = direct.position() - before
            if (consumed < 0 || consumed % frameBytes != 0) throw IOException(BackendText.alacPcmFrameInvalid)
            if (consumed > 0) run.outputStarted = true
            if (handled) {
                if (direct.hasRemaining()) throw IOException(BackendText.alacPcmUnconsumed)
                run.submittedFrames = Math.addExact(run.submittedFrames, frames.toLong())
                return
            }
            // The same buffer and PTS remain owned by the sink until it accepts the whole packet.
            delay(10L)
        }
    }

    private fun publishOutputStarted(serial: Long, mode: String) {
        if (!isCurrent(serial) || !_state.value.playWhenReady) return
        val song = songs.getOrNull(occurrence) ?: return
        if (_state.value.queueIndex != occurrence || _state.value.mediaId != "apple:${song.track.id}") return
        val run = alacRun?.takeIf { mode == "alac" && it.outputStarted && isCurrentAlac(it.serial, it.generation) }
        if (mode == "alac" && run == null) return
        if (!loggedOutputStage) {
            loggedOutputStage = true
            PlaybackDebugDiagnostics.audio("Apple", song.track.id, requestedQuality ?: _state.value.quality ?: "",
                "output", "started", businessCode = 3)
        }
        if (mode == "download-media3" || mode == "cache-media3") {
            val format = downloadedFormat ?: return
            val (label, details) = nativeAudioPresentation(format)
            _state.value = _state.value.copy(connected = true, quality = activeCachedAudio?.actualQuality ?: "download", qualityLabel = label,
                audioDetails = details, isPlaying = true, buffering = false, ended = false)
            logSeekOutput(serial, mode)
            if (loggedOutputSerial != serial) {
                loggedOutputSerial = serial
                activeCachedAudio?.let { cache.markPlayed(it.key) }
                Log.i("FantasticPlayback", "native-apple id=${song.track.id.appleLogToken()} mode=$mode " +
                    "file=${(activeCachedAudio?.fileId ?: activeDownloadedAudio?.fileId)?.appleLogToken() ?: "-"}")
            }
            return
        }
        if (mode == "alac" && activeAlacSource is AlacSource.Downloaded) {
            val rate = run?.sampleRate ?: 0
            val details = reportedAudioDetails("alac", rate, run?.bits ?: 0, run?.channels?.toString())
            _state.value = _state.value.copy(connected = true, quality = "alac",
                qualityLabel = if (rate > 48_000) "Hi-Res 无损" else "无损", audioDetails = details,
                isPlaying = true, buffering = false, ended = false)
            logSeekOutput(serial, mode)
            if (loggedOutputSerial != serial) {
                loggedOutputSerial = serial
                Log.i("FantasticPlayback", "native-apple id=${song.track.id.appleLogToken()} mode=download-alac " +
                    "rate=$rate bits=${run?.bits ?: 0} channels=${run?.channels ?: 0} file=${activeDownloadedAudio?.fileId?.appleLogToken() ?: "-"}")
            }
            return
        }
        val variant = activeTrack?.variant
        val cached = (activeAlacSource as? AlacSource.Cached)?.entry
        val group = cached?.appleGroup ?: variant?.groupId ?: return
        val quality = if (cached != null) "alac" else variant?.audioQuality
        val codecs = if (cached != null) "alac" else variant?.codecs.orEmpty()
        val reportedCodec = if (group.contains("alac", true)) "alac" else codecs
        val duration = _state.value.durationMs.takeIf { it > 0L } ?: song.track.durationMs
        val rate = run?.sampleRate ?: variant?.sampleRate ?: 0
        val details = reportedAudioDetails(
            codec = reportedCodec,
            sampleRate = rate,
            bitDepth = run?.bits ?: variant?.bitDepth ?: 0,
            channels = run?.channels?.toString() ?: variant?.channels,
            bitrate = variant?.bandwidth ?: 0L,
            bitrateLabel = "变体带宽",
        )
        _state.value = _state.value.copy(
            connected = true,
            mediaId = "apple:${song.track.id}",
            title = song.track.title,
            artist = song.track.artist,
            artworkUri = song.track.artwork(600),
            isPlaying = true,
            buffering = false,
            ended = false,
            durationMs = duration,
            quality = quality,
            qualityLabel = if (cached != null) { if (rate > 48_000) "Hi-Res 无损" else "无损" } else variant?.audioQualityLabel(rate),
            audioDetails = details,
        )
        logSeekOutput(serial, mode)
        if (loggedOutputSerial != serial) {
            loggedOutputSerial = serial
            (cached?.key ?: activeResolvedSource?.key)?.let(cache::markPlayed)
            Log.i("FantasticPlayback", "native-apple id=${song.track.id.appleLogToken()} group=${group.appleLogToken()} " +
                "codecs=${codecs.appleLogToken()} mode=$mode rate=$rate bits=${run?.bits ?: variant?.bitDepth ?: 0} " +
                "channels=${run?.channels ?: variant?.channels} file=${run?.cacheFileId ?: "-"}")
            if (cached == null) activeResolvedSource?.let { emitRendition(it, serial) }
        }
    }

    private fun logSeekOutput(serial: Long, mode: String) {
        val generation = pendingSeekLogGeneration ?: return
        if (!isCurrent(serial) || generation != _state.value.seekGeneration) return
        pendingSeekLogGeneration = null
        val id = songs.getOrNull(occurrence)?.track?.id.orEmpty().appleLogToken()
        Log.i("FantasticPlayback", "apple-seek-output id=$id occurrence=$currentUid request=$serial " +
            "seek=$generation mode=$mode positionMs=${position()}")
    }
    private fun logSeekStage(serial: Long, generation: Int, stage: String) {
        if (!BuildConfig.DEBUG || !isCurrent(serial) || generation != _state.value.seekGeneration || !loggedSeekStages.add(stage)) return
        val elapsed = pendingSeekStartedAtMs?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) } ?: 0L
        val id = songs.getOrNull(occurrence)?.track?.id.orEmpty().appleLogToken()
        Log.i("FantasticPlayback", "apple-seek-stage id=$id occurrence=$currentUid request=$serial seek=$generation stage=$stage ms=$elapsed")
    }

    private fun releaseDownloadedPin(serial: Long) {
        if (serial != activeDownloadSerial) return
        val pin = activeDownloadPin
        activeDownloadPin = null
        activeDownloadSerial = -1L
        activeDownloadedAudio = null
        pin?.close()
    }

    private fun downloadFailureMessage(error: Throwable, audio: OfflineAudio): String {
        Log.w("FantasticPlayback", "apple-download-error id=${audio.fileId.appleLogToken()} " +
            "type=${error.javaClass.simpleName}")
        val details = buildString {
            var cause: Throwable? = error
            val seen = HashSet<Throwable>()
            while (cause != null && seen.add(cause)) {
                cause.message?.takeIf(String::isNotBlank)?.let {
                    if (isNotEmpty()) append("；")
                    append(it)
                }
                cause = cause.cause
            }
        }
        return if (details.isEmpty()) BackendText.offlineAudioPlaybackFailed else "${BackendText.offlineAudioPlaybackFailed}: $details"
    }



    private fun startAuthorizationMonitor(serial: Long, authorization: ApplePlaybackAuthorization) {
        sessionMonitorJob?.cancel()
        fun rejectSource() {
            if (!closed && serial == requestSerial) {
                ++requestSerial
                cancelActive(releasePlayer = true)
                _state.value = _state.value.copy(connected = false, isPlaying = false, playWhenReady = false,
                    buffering = false, error = if (authorization is ApplePlaybackAuthorization.Device)
                        BackendText.appleDeviceRuntimeUnavailable else BackendText.appleCacheSourceMismatch)
            }
        }
        val monitor = scope.launch(start = CoroutineStart.LAZY) {
            when (authorization) {
                is ApplePlaybackAuthorization.Device -> {
                    val runtime = (appContext as FantasticApp).appleRuntime
                    runtime.state.collect { if (!runtime.isCurrent(authorization.session)) rejectSource() }
                }
                is ApplePlaybackAuthorization.Server -> prefs.serverState.collect {
                    if (it != authorization.config) rejectSource()
                }
            }
        }
        sessionMonitorJob = monitor
        monitor.start()
    }


    private fun publishError(message: String) {
        cancelActive(releasePlayer = true)
        activeSerial = -1L
        val displayMessage = if (message == AppleWidevineCallback.LICENSE_REJECTED) BackendText.licenseRejected else message
        _state.value = _state.value.copy(connected = false, isPlaying = false, playWhenReady = false,
            buffering = false, error = displayMessage)
    }

    private fun cancelActive(releasePlayer: Boolean, keepDeviceLease: Boolean = false) {
        clearBufferDemand()
        mediaBufferMonitor?.cancel()
        mediaBufferMonitor = null
        requestJob?.cancel()
        requestJob = null
        sessionMonitorJob?.cancel()
        sessionMonitorJob = null
        activeSerial = -1L
        media3Segments?.close()
        media3Segments = null
        activeCachedAudio = null
        cache.pinCurrent(null)
        activeResolvedSource?.decrypt?.onOriginRestored = null
        boundCacheOrigin = null
        media3OutputSerial = -1L
        activeResolvedSource?.decrypt?.detachSegmentCache()
        activeResolvedSource = null
        activeAlacSource = null
        activeTrack = null
        timelineInstalled = false
        pendingSeek = null
        val player = mediaPlayer
        if (player != null) {
            runCatching { player.stop() }
            runCatching { player.clearMediaItems() }
            if (releasePlayer) {
                player.removeListener(mediaListener)
                player.removeAnalyticsListener(mediaAnalyticsListener)
                player.release()
                mediaPlayer = null
            }
        }
        cancelAlacRun()
        releaseDownloadedPin(activeDownloadSerial)
        abandonAlacAudioFocus()
        if (!keepDeviceLease) {
            deviceLease?.let { (appContext as FantasticApp).appleRuntime.releaseLease(it) }
            deviceLease = null
        }
    }

    private fun releaseMediaPlayer() {
        val player = mediaPlayer ?: return
        runCatching { player.stop() }
        runCatching { player.clearMediaItems() }
        player.removeListener(mediaListener)
        player.removeAnalyticsListener(mediaAnalyticsListener)
        player.release()
        mediaPlayer = null
    }

    private fun cancelAlacRun() {
        val run = alacRun
        alacRun = null
        if (run != null) {
            runCatching { run.output.pause() }
            runCatching { run.output.flush() }
            if (run.cacheFileId != null) cache.pinCurrent(null)
        }
        alacJob?.cancel()
        alacJob = null
    }

    private fun pendingSeekFor(serial: Long): PendingSeek? = pendingSeek?.takeIf {
        it.requestSerial == serial && serial == requestSerial && it.seekGeneration == _state.value.seekGeneration
    }

    private fun isCurrent(serial: Long): Boolean = !closed && serial > 0L && serial == requestSerial && serial == activeSerial

    private fun isCurrentAlac(serial: Long, generation: Int): Boolean =
        isCurrent(serial) && _state.value.seekGeneration == generation

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }


}
