package io.github.kid141252010.fantastic.playback

import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import android.util.Base64
import android.util.Log
import android.os.SystemClock
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.apple.hiro.HiroSubsample
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Response
import okhttp3.OkHttpClient
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.LinkedHashMap
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil

internal data class AppleVariant(
    val url: String?,
    val groupId: String,
    val codecs: String,
    val bandwidth: Long,
    val channels: String?,
    val sampleRate: Int,
    val bitDepth: Int,
    val quality: String? = null,
    val widevine: Boolean = false,
)

internal data class AppleByteRange(val start: Long, val end: Long) {
    val length: Long get() = end - start + 1
}

internal data class AppleMediaSegment(
    val range: AppleByteRange,
    val startMs: Long,
    val durationMs: Long,
    val keyUri: String?,
    val keyKind: KeyKind?,
)

internal enum class KeyKind { PREFETCH, TRACK, WIDEVINE }

internal data class AppleMediaPlaylist(
    val playlistUrl: HttpUrl?,
    val resourceUrl: HttpUrl?,
    val adamId: String,
    val init: AppleByteRange,
    val segments: List<AppleMediaSegment>,
    val durationMs: Long,
    val totalBytes: Long,
    val sourceText: String?,
)

internal data class AppleEncryptedSample(
    val start: Int,
    val end: Int,
    val startTicks: Long = -1L,
    val durationTicks: Long = -1L,
    val iv: ByteArray? = null,
    val cryptBlocks: Int = 0,
    val skipBlocks: Int = 0,
    val subsamples: List<HiroSubsample> = emptyList(),
) {
    val size: Int get() = end - start
}

internal class AppleTrackEncryption(val ivSize: Int, val constantIv: ByteArray?, val cryptBlocks: Int, val skipBlocks: Int)

internal data class AppleAlacTiming(val trackId: Long, val timescale: Long, val defaultSampleDuration: Long)

internal data class AppleAlacConfig(val channels: Int, val bits: Int, val maxBlock: Int)

internal data class AppleResolvedTrack(
    val variant: AppleVariant,
    val media: AppleMediaPlaylist,
    val initBytes: ByteArray,
    val alacCookie: ByteArray?,
    val alacConfig: AppleAlacConfig?,
    val widevineUri: String?,
    val widevinePssh: ByteArray?,
    val alacTiming: AppleAlacTiming? = null,
    val encryption: Map<Long, Map<Int, AppleTrackEncryption>> = emptyMap(),
)

internal const val APPLE_ALAC_SEGMENT_BUFFER_BYTES = 8L * 1024 * 1024
internal const val APPLE_DOWNLOAD_SEGMENT_BUFFER_BYTES = 24L * 1024 * 1024
private const val APPLE_PLAYBACK_SEGMENT_LOOKAHEAD = 6
internal const val APPLE_DOWNLOAD_SEGMENT_LOOKAHEAD = 6
internal const val APPLE_RANGE_REQUESTS_MAX = 16
internal const val APPLE_RANGE_REQUESTS_BACKGROUND_MAX = 12
private const val APPLE_RANGE_PARALLEL_MIN_BYTES = 1L * 1024 * 1024
private const val APPLE_RANGE_PARALLEL_CHUNK_BYTES = 512L * 1024
private const val APPLE_RANGE_PARALLEL_MAX_CHUNKS_PLAYBACK = 4
private const val APPLE_RANGE_PARALLEL_MAX_CHUNKS_DOWNLOAD = 8
private const val APPLE_RANGE_PARALLEL_MAX_CHUNKS_BACKGROUND = 4

internal data class AppleResolvedSource(val track: AppleResolvedTrack, val decrypt: AppleNativeDecrypt, val key: PlaybackCacheKey) {
    @Volatile var completedCache: PlaybackCacheEntry? = null
}

private data class AppleSegmentKey(
    val adamId: String,
    val groupId: String,
    val codecs: String,
    val sampleRate: Int,
    val bitDepth: Int,
    val range: AppleByteRange,
)

internal enum class AppleSegmentPriority { Playback, Download, Background }

private enum class AppleTicketState { Queued, Active, Finished }

private class AppleSegmentTicket(var priority: AppleSegmentPriority, val job: Long) {
    var state = AppleTicketState.Queued
    var enqueued = false
    val granted = CompletableDeferred<Unit>()
    val queuedAt = if (BuildConfig.DEBUG) SystemClock.elapsedRealtime() else 0L
    var admittedAt = 0L
}

private object AppleSegmentAdmission {
    private val lock = Any()
    private val playback = ArrayDeque<AppleSegmentTicket>()
    private val download = ArrayDeque<AppleSegmentTicket>()
    private val background = ArrayDeque<AppleSegmentTicket>()
    private val jobs = AtomicLong()
    private var active = 0
    private var nonPlaybackActive = 0

    fun ticket(priority: AppleSegmentPriority) = AppleSegmentTicket(priority, if (BuildConfig.DEBUG) jobs.incrementAndGet() else 0L)

    suspend fun acquire(ticket: AppleSegmentTicket) {
        currentCoroutineContext().ensureActive()
        val grants = synchronized(lock) {
            check(ticket.state == AppleTicketState.Queued && !ticket.enqueued)
            ticket.enqueued = true
            queue(ticket.priority).addLast(ticket)
            drain()
        }
        notify(grants)
        ticket.granted.await()
        currentCoroutineContext().ensureActive()
    }

    fun promote(ticket: AppleSegmentTicket) {
        val grants = synchronized(lock) {
            if (ticket.state == AppleTicketState.Queued && ticket.priority != AppleSegmentPriority.Playback) {
                if (ticket.enqueued) queue(ticket.priority).remove(ticket)
                ticket.priority = AppleSegmentPriority.Playback
                if (ticket.enqueued) playback.addLast(ticket)
            }
            drain()
        }
        notify(grants)
    }

    fun release(ticket: AppleSegmentTicket) {
        val grants = synchronized(lock) {
            when (ticket.state) {
                AppleTicketState.Queued -> if (ticket.enqueued) queue(ticket.priority).remove(ticket)
                AppleTicketState.Active -> {
                    active--
                    if (ticket.priority != AppleSegmentPriority.Playback) nonPlaybackActive--
                }
                AppleTicketState.Finished -> return
            }
            ticket.state = AppleTicketState.Finished
            ticket.enqueued = false
            drain()
        }
        notify(grants)
    }

    fun trace(ticket: AppleSegmentTicket, track: AppleResolvedTrack, index: Int, event: String, bytes: Int, status: String?) {
        if (!BuildConfig.DEBUG) return
        val now = SystemClock.elapsedRealtime()
        val state = synchronized(lock) { Triple(ticket.priority, active, nonPlaybackActive) }
        val queueMs = (ticket.admittedAt.takeIf { it > 0L } ?: now) - ticket.queuedAt
        val elapsedMs = if (ticket.admittedAt > 0L) now - ticket.admittedAt else 0L
        Log.d("FantasticPlayback", "apple-segment-$event job=${ticket.job} id=${track.media.adamId.appleLogToken()} " +
            "group=${track.variant.groupId.appleLogToken()} index=$index priority=${state.first} " +
            "active=${state.second} nonPlayback=${state.third} queueMs=$queueMs elapsedMs=$elapsedMs bytes=$bytes" +
            (if (status == null) "" else " status=$status"))
    }

    private fun queue(priority: AppleSegmentPriority) = when (priority) {
        AppleSegmentPriority.Playback -> playback
        AppleSegmentPriority.Download -> download
        AppleSegmentPriority.Background -> background
    }

    private fun drain(): List<AppleSegmentTicket> {
        var grants: MutableList<AppleSegmentTicket>? = null
        while (active < APPLE_RANGE_REQUESTS_MAX) {
            val ticket = when {
                playback.isNotEmpty() -> playback.removeFirst()
                nonPlaybackActive < APPLE_RANGE_REQUESTS_BACKGROUND_MAX && download.isNotEmpty() -> download.removeFirst()
                nonPlaybackActive < APPLE_RANGE_REQUESTS_BACKGROUND_MAX && background.isNotEmpty() -> background.removeFirst()
                else -> break
            }
            ticket.enqueued = false
            ticket.state = AppleTicketState.Active
            active++
            if (ticket.priority != AppleSegmentPriority.Playback) nonPlaybackActive++
            if (grants == null) grants = ArrayList()
            grants.add(ticket)
        }
        return grants ?: emptyList()
    }

    private fun notify(grants: List<AppleSegmentTicket>) {
        for (ticket in grants) {
            if (BuildConfig.DEBUG) ticket.admittedAt = SystemClock.elapsedRealtime()
            ticket.granted.complete(Unit)
        }
    }
}

private class AppleRequestTicket(val priority: AppleSegmentPriority) {
    var state = AppleTicketState.Queued
    var enqueued = false
    val granted = CompletableDeferred<Unit>()
}

internal class AppleRequestAdmission(private val limit: Int, private var nonPlaybackLimit: Int) {
    private val lock = Any()
    private val playback = ArrayDeque<AppleRequestTicket>()
    private val download = ArrayDeque<AppleRequestTicket>()
    private val background = ArrayDeque<AppleRequestTicket>()
    private var active = 0
    private var nonPlaybackActive = 0

    fun setNonPlaybackLimit(maximum: Int) {
        val grants = synchronized(lock) {
            if (nonPlaybackLimit == maximum) return
            nonPlaybackLimit = maximum
            drain()
        }
        grants.forEach { it.granted.complete(Unit) }
    }

    suspend fun <T> withRequest(priority: AppleSegmentPriority, block: suspend () -> T): T {
        val ticket = AppleRequestTicket(priority)
        try {
            acquire(ticket)
            return block()
        } finally {
            release(ticket)
        }
    }

    private suspend fun acquire(ticket: AppleRequestTicket) {
        currentCoroutineContext().ensureActive()
        val grants = synchronized(lock) {
            ticket.enqueued = true
            queue(ticket.priority).addLast(ticket)
            drain()
        }
        grants.forEach { it.granted.complete(Unit) }
        ticket.granted.await()
        currentCoroutineContext().ensureActive()
    }

    private fun release(ticket: AppleRequestTicket) {
        val grants = synchronized(lock) {
            when (ticket.state) {
                AppleTicketState.Queued -> if (ticket.enqueued) queue(ticket.priority).remove(ticket)
                AppleTicketState.Active -> {
                    active--
                    if (ticket.priority != AppleSegmentPriority.Playback) nonPlaybackActive--
                }
                AppleTicketState.Finished -> return
            }
            ticket.state = AppleTicketState.Finished
            ticket.enqueued = false
            drain()
        }
        grants.forEach { it.granted.complete(Unit) }
    }

    private fun queue(priority: AppleSegmentPriority) = when (priority) {
        AppleSegmentPriority.Playback -> playback
        AppleSegmentPriority.Download -> download
        AppleSegmentPriority.Background -> background
    }

    private fun drain(): List<AppleRequestTicket> {
        val grants = ArrayList<AppleRequestTicket>()
        while (active < limit) {
            val ticket = when {
                playback.isNotEmpty() -> playback.removeFirst()
                // At low water the window admits no new background producers. Drain those already
                // shared with playback before bulk downloads can take the sole non-playback slot.
                limit > 1 && nonPlaybackLimit == 1 && nonPlaybackActive == 0 && background.isNotEmpty() -> background.removeFirst()
                nonPlaybackActive < nonPlaybackLimit && download.isNotEmpty() -> download.removeFirst()
                nonPlaybackActive < nonPlaybackLimit && background.isNotEmpty() -> background.removeFirst()
                else -> break
            }
            ticket.enqueued = false
            ticket.state = AppleTicketState.Active
            active++
            if (ticket.priority != AppleSegmentPriority.Playback) nonPlaybackActive++
            grants.add(ticket)
        }
        return grants
    }
}

internal val appleRangeAdmission = AppleRequestAdmission(APPLE_RANGE_REQUESTS_MAX, APPLE_RANGE_REQUESTS_BACKGROUND_MAX)
// Keep only one sample RPC in the existing serial actor; queued playback overtakes queued exports.
internal val appleSampleProcessing = AppleRequestAdmission(1, 1)

private class AppleSegmentFlight(val ticket: AppleSegmentTicket) {
    val result = CompletableDeferred<ByteArray>()
}

private enum class AppleRangeMode { Unknown, Verified, Serial, Failed }
private data class AppleRangeIdentity(
    val mode: AppleRangeMode,
    val total: Long = 0L,
    val etag: String? = null,
    val finalResource: HttpUrl? = null,
)
private data class AppleRangeReply(
    val code: Int,
    val body: ByteArray?,
    val contentRange: String?,
    val etag: String?,
    val finalResource: HttpUrl,
)
private data class AppleFetchedRange(val bytes: ByteArray, val cacheIdentity: AppleSegmentRangeIdentity?)
private data class AppleFetchedSegment(val bytes: ByteArray, val cacheIdentity: AppleSegmentRangeIdentity)
private val EMPTY_APPLE_RANGE_BODY = ByteArray(0)
private val appleStrongTag = Regex("\"[\\x21\\x23-\\x7e\\x80-\\xff]*\"")
private val appleContentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)

/** Only tagged media requests emit wire events; never log URLs, headers or exception messages. */
private class AppleSegmentHttpTrace(private val job: Long, private val index: Int, private val range: AppleByteRange) : EventListener() {
    private var code = 0
    private fun trace(event: String, bytes: Long = 0L) {
        if (BuildConfig.DEBUG) Log.d("FantasticPlayback", "apple-segment-http event=$event job=$job index=$index " +
            "offset=${range.start} length=${range.length} code=$code bytes=$bytes")
    }
    override fun requestHeadersEnd(call: Call, request: Request) { code = 0; trace("headers") }
    override fun responseHeadersEnd(call: Call, response: Response) { code = response.code; trace("status") }
    override fun responseBodyEnd(call: Call, byteCount: Long) { trace("end", byteCount) }
    override fun callFailed(call: Call, ioe: IOException) { trace("failed") }
}

/** Resolves Apple HLS and performs length-preserving FairPlay sample decryption in-process. */
@UnstableApi
internal class AppleNativeDecrypt(
    context: Context,
    appleMediaClient: OkHttpClient,
    internal val authorization: ApplePlaybackAuthorization,
) {
    private val appContext = context.applicationContext

    private val client = appleMediaClient.newBuilder()
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .apply {
            if (BuildConfig.DEBUG) eventListenerFactory { call ->
                call.request().tag(AppleSegmentHttpTrace::class.java) ?: EventListener.NONE
            }
        }
        .build()
    private val segmentLock = Any()
    private val inFlight = mutableMapOf<AppleSegmentKey, AppleSegmentFlight>()
    private val urgentSegments = mutableSetOf<AppleSegmentKey>()
    private val rangeLock = Any()
    private val rangeIdentities = mutableMapOf<HttpUrl, AppleRangeIdentity>()
    @Volatile private var segmentCache: AppleSegmentCache? = null
    @Volatile private var loggedPrepare = false
    @Volatile private var loggedDecrypt = false
    private val replayCache = authorization.replayCache
    private val replaySession = authorization.replaySession
    private var replayPreparation: AppleReplayPreparation<AppleResolvedTrack>? = null
    private var preparationProfile: ApplePlaybackProfile? = null
    private var preparationSelection: AppleReplaySelection? = null
    private var preparationDownload = false
    private val originMutex = Mutex()
    @Volatile private var restoredOrigin: AppleResolvedTrack? = null
    private var restoredReplayTrack: AppleResolvedTrack? = null
    @Volatile internal var onOriginRestored: ((AppleResolvedTrack) -> Unit)? = null
    private var qualitySelection: AppleQualitySelection? = null

    internal fun canFallBack(track: AppleResolvedTrack, error: IOException): Boolean =
        error.appleQualityCanFallBack() && (qualitySelection?.canReject(track.variant, error) == true ||
            qualitySelection == null && replayPreparation?.value === track)

    internal suspend fun fallBack(track: AppleResolvedTrack, error: IOException,
        priority: AppleSegmentPriority): Pair<AppleNativeDecrypt, AppleResolvedTrack> {
        check(canFallBack(track, error))
        reportMediaFailure(error)
        val next = AppleNativeDecrypt(appContext, client, authorization)
        val profile = checkNotNull(preparationProfile)
        val selection = checkNotNull(preparationSelection)
        next.preparationProfile = profile
        next.preparationSelection = selection
        next.preparationDownload = preparationDownload
        val cursor = qualitySelection
        val resolved = if (cursor != null) {
            cursor.reject(track.variant, error)
            next.qualitySelection = cursor
            next.resolveSelection(track.media.adamId, cursor, priority)
        } else {
            next.prepareRemote(track.media.adamId, selection.quality, profile, priority, preparationDownload,
                rejected = track.variant to error)
        }
        next.replayPreparation = resolved.replayPreparation(selection)
        return next to resolved
    }

    internal fun bindSegmentCache(cache: AppleSegmentCache) {
        authorization.requireCurrent()
        val namespace = cache.namespace
        require(namespace.adamId == namespace.key.trackId && namespace.groupId.isNotBlank() &&
            namespace.resourceUrl.isNotBlank())
        segmentCache?.takeIf { it !== cache }?.detachPlayback()
        segmentCache = cache
    }

    internal fun detachSegmentCache() {
        segmentCache?.detachPlayback()
    }

    internal fun ensureSegmentHealthy(track: AppleResolvedTrack) {
        authorization.requireCurrent()
        val origin = originTrack(track)
        origin?.media?.resourceUrl?.let(::ensureRangeHealthy)
        val cache = segmentCache ?: return
        val namespace = cache.namespace
        if (origin == null || cache.track !== origin || namespace.adamId != origin.media.adamId ||
            namespace.groupId != origin.variant.groupId || namespace.codecs != origin.variant.codecs ||
            namespace.sampleRate != origin.variant.sampleRate || namespace.bitDepth != origin.variant.bitDepth ||
            namespace.resourceUrl != origin.media.resourceUrl.toString() ||
            cache.isInvalid()) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.CacheIdentity)
    }

    suspend fun prepare(
        adamId: String,
        wanted: String?,
        profile: ApplePlaybackProfile,
        priority: AppleSegmentPriority = AppleSegmentPriority.Playback,
        download: Boolean = false,
    ): AppleResolvedTrack {
        authorization.requireCurrent()
        preparationProfile = profile
        preparationDownload = download
        val selection = AppleReplaySelection(adamId, wanted ?: profile.quality, profile.spatial)
        preparationSelection = selection
        if (!download) {
            replayCache.prepared(replaySession, selection)?.let { cached ->
                // A downgraded preparation must not suppress the next play's preferred-tier lookup.
                if (cached.value.variant.isPreferredQuality(selection.quality, profile.spatial)) {
                    replayPreparation = cached
                    reportQuality(AppleQualityDiagnostic(appleQualityCode(selection.quality),
                        appleQualityCode(cached.value.variant.qualityTier), appleQualityCode(cached.value.variant.qualityTier), 0, 0, 7))
                    return cached.value
                }
            }
        }
        try {
            val track = prepareRemote(adamId, wanted, profile, priority, download)
            replayPreparation = track.replayPreparation(selection)
            return track
        } catch (error: IOException) {
            reportMediaFailure(error)
            throw error
        }
    }

    private suspend fun prepareRemote(
        adamId: String,
        wanted: String?,
        profile: ApplePlaybackProfile,
        priority: AppleSegmentPriority,
        download: Boolean,
        retainSelection: Boolean = true,
        rejected: Pair<AppleVariant, IOException>? = null,
    ): AppleResolvedTrack {
        require(adamId.matches(Regex("\\d+"))) { BackendText.appleTrackIdInvalid }
        val manifest = authorization.manifest(adamId, download)
        if (!loggedPrepare) {
            loggedPrepare = true
            PlaybackDebugDiagnostics.audio("Apple", adamId, wanted ?: profile.quality,
                "authorize", "manifest-ready", businessCode = 1)
        }
        val masterMediaUrl = requireHttps(manifest.url)
        val variants = if (manifest.directMedia) {
            listOf(AppleVariant(masterMediaUrl.toString(), "audio-stereo-256", "mp4a.40.2", 256_000L,
                "2", 0, 0, widevine = true))
        } else {
            val masterText = getText(masterMediaUrl, AppleMediaStage.Master, BackendText::applePlaylistFailed)
            parseMaster(masterText, masterMediaUrl)
        }
        val selection = AppleQualitySelection(variants, wanted?.takeIf(String::isNotBlank) ?: profile.quality,
            profile.spatial, BackendText.appleQualitiesUnavailable, ::reportQuality)
        rejected?.let { selection.resumeAfter(it.first, it.second) }
        if (retainSelection) qualitySelection = selection
        return resolveSelection(adamId, selection, priority)
    }

    private fun reportQuality(value: AppleQualityDiagnostic) {
        PlaybackDebugDiagnostics.appleQuality(value.requested, value.attempted, value.actual,
            value.downgrades, value.reason, value.event)
    }

    private fun reportMediaFailure(error: IOException) {
        val event = error.appleMediaDiagnostic() ?: return
        PlaybackDebugDiagnostics.appleMedia(event.kind, event.stage, event.point, event.http, event.host)
    }

    private suspend fun resolveSelection(adamId: String, selection: AppleQualitySelection,
        priority: AppleSegmentPriority): AppleResolvedTrack = selection.resolve { candidate ->
        try {
            if (!isPlayable(candidate)) throw AppleQualityUnavailable(AppleQualityReason.FormatUnavailable,
                if (candidate.audioQuality == "atmos") BackendText.atmosUnsupported else BackendText.audioFormatInvalid)
            prepareCandidate(candidate, adamId, priority)
        } catch (error: IOException) {
            reportMediaFailure(error)
            throw error
        }
    }

    private suspend fun prepareCandidate(variant: AppleVariant, adamId: String, priority: AppleSegmentPriority): AppleResolvedTrack {
        val url = requireHttps(checkNotNull(variant.url))
        val text = getText(url, AppleMediaStage.Candidate, BackendText::applePlaylistFailed)
        val media = parseMediaPlaylist(text, url, adamId,
            requireTemariSampleAes = authorization is ApplePlaybackAuthorization.Server)
        val rawInit = fetchRange(media, media.init, BackendText::appleSegmentFailed,
            captureResourceIdentity = true, priority = priority).bytes
        val widevineUri = media.segments.asSequence().mapNotNull { it.keyUri }.firstOrNull { it.startsWith("data:") }
        val isWidevine = variant.widevine || widevineUri != null
        if (isWidevine) {
            if (!android.media.MediaDrm.isCryptoSchemeSupported(androidx.media3.common.C.WIDEVINE_UUID)) {
                throw AppleQualityUnavailable(AppleQualityReason.FormatUnavailable, BackendText.widevineUnavailable)
            }
            val original = widevineUri ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.WidevineKey)
            val pssh = appleWidevinePssh(original) ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.WidevinePssh)
            return AppleResolvedTrack(variant.copy(widevine = true), media, rawInit, null, null, original, pssh)
        }
        val alacData = if (variant.isAlac) findAlacTrackData(rawInit) else null
        val alacCookie = alacData?.first
        val alacTiming = alacData?.second
        val alacConfig = alacCookie?.let(::parseAlacConfig)
        if (variant.isAlac) {
            val cookie = alacCookie ?: throw AppleQualityUnavailable(AppleQualityReason.FormatUnavailable, BackendText.alacQualityMissing)
            val config = alacConfig ?: throw AppleQualityUnavailable(AppleQualityReason.FormatUnavailable, BackendText.alacQualityMissing)
            val decoder = runCatching { AlacDecoder.open(cookie) }.getOrDefault(0L)
            if (decoder == 0L) throw AppleQualityUnavailable(AppleQualityReason.FormatUnavailable, BackendText.alacQualityMissing)
            try {
                val channelMask = when (config.channels) {
                    1 -> AudioFormat.CHANNEL_OUT_MONO
                    2 -> AudioFormat.CHANNEL_OUT_STEREO
                    6 -> AudioFormat.CHANNEL_OUT_5POINT1
                    else -> AudioFormat.CHANNEL_INVALID
                }
                val sampleRate = variant.sampleRate.takeIf { it > 0 } ?: readU32(cookie, 20).toInt()
                if (channelMask == AudioFormat.CHANNEL_INVALID || sampleRate <= 0 ||
                    AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT) == AudioTrack.ERROR_BAD_VALUE) {
                    throw AppleQualityUnavailable(AppleQualityReason.FormatUnavailable, BackendText.alacQualityMissing)
                }
            } finally {
                AlacDecoder.closeSafe(decoder)
            }
        }
        val patched = patchInit(rawInit)
        return AppleResolvedTrack(variant, media, patched, alacCookie, alacConfig, null, null, alacTiming,
            parseTrackEncryption(rawInit, requireDeviceMetadata = authorization is ApplePlaybackAuthorization.Device))
    }

    suspend fun fetchInit(track: AppleResolvedTrack): ByteArray = track.initBytes


    private fun replayBlock(track: AppleResolvedTrack, index: Int): AppleReplayBlock? {
        val segment = track.media.segments.getOrNull(index) ?: return null
        if (track.variant.widevine || segment.keyKind == KeyKind.WIDEVINE) return null
        return AppleReplayBlock(segment.range.start, segment.range.end + 1L,
            segment.startMs, segment.startMs + segment.durationMs)
    }

    internal fun hasReplaySegment(track: AppleResolvedTrack, index: Int): Boolean {
        val block = replayBlock(track, index) ?: return false
        return replayCache.contains(replaySession, track.replayKey(), block)
    }

    internal fun segmentSource(track: AppleResolvedTrack, priority: AppleSegmentPriority, replayOnly: Boolean = false): AppleSegmentSource =
        object : AppleSegmentSource {
            override val count get() = track.media.segments.size
            override fun segment(index: Int) = track.media.segments[index]
            override fun length(index: Int) = track.media.segments[index].range.length
            override fun lookahead() = segmentLookahead(track, priority)
            override fun healthy() = ensureSegmentHealthy(track)
            override fun cached(index: Int) = hasReplaySegment(track, index)
            override fun prioritize(index: Int) = prioritizeSegment(track, index)
            override fun releasePriority(index: Int) = releaseSegmentPriority(track, index)
            override suspend fun read(index: Int, beforeProcessing: suspend () -> Unit,
                transportReady: suspend () -> Unit) = readSegment(track, index, priority, beforeProcessing, transportReady, replayOnly)
            override fun trace(index: Int, queued: Int, heldBytes: Long, queuedBytes: Long, waitNanos: Long) {
                if (BuildConfig.DEBUG && priority == AppleSegmentPriority.Playback) {
                    PlaybackDebugDiagnostics.timing("apple-window", waitNanos / 1_000_000L, index, heldBytes)
                }
                if (BuildConfig.DEBUG) Log.d("FantasticPlayback", "apple-window role=$priority index=$index queued=$queued " +
                    "heldBytes=$heldBytes queuedBytes=$queuedBytes waitMs=${waitNanos / 1_000_000} range=${segmentRangeMode(track)}")
            }
        }


    private suspend fun readSegment(track: AppleResolvedTrack, index: Int, priority: AppleSegmentPriority,
        beforeProcessing: suspend () -> Unit, transportReady: suspend () -> Unit, replayOnly: Boolean = false): AppleReplayRead {
        currentCoroutineContext().ensureActive()
        ensureSegmentHealthy(track)
        val block = replayBlock(track, index)
        if (replayOnly && block == null) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.CacheIdentity)
        val read = if (block == null) AppleReplayRead(
            fetchSegmentTransport(track, index, priority, beforeProcessing, transportReady), hit = false)
        else replayCache.readOrLoad(replaySession, track.replayKey(), block, replayPreparation) {
            if (replayOnly) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.CacheIdentity)
            fetchSegmentTransport(originFor(track, priority), index, priority, beforeProcessing, transportReady)
        }
        ensureSegmentHealthy(track)
        return read
    }

    /** Pure lookup: replay bookkeeping must never restore an online origin. */
    internal fun originTrack(track: AppleResolvedTrack): AppleResolvedTrack? =
        if (track.media.resourceUrl != null && track.media.sourceText != null) track
        else restoredOrigin?.takeIf { restoredReplayTrack === track }

    private suspend fun originFor(track: AppleResolvedTrack, priority: AppleSegmentPriority): AppleResolvedTrack {
        originTrack(track)?.let { return it }
        return originMutex.withLock {
            originTrack(track) ?: prepareRemote(track.media.adamId, track.variant.groupId,
                checkNotNull(preparationProfile), priority, preparationDownload, retainSelection = false).also { origin ->
                if (!track.matchesReplayLayout(origin)) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.ReplayLayout)
                currentCoroutineContext().ensureActive()
                authorization.requireCurrent()
                restoredReplayTrack = track
                restoredOrigin = origin
                onOriginRestored?.invoke(origin)
            }
        }
    }

    private suspend fun fetchSegmentTransport(
        track: AppleResolvedTrack,
        index: Int,
        priority: AppleSegmentPriority,
        beforeProcessing: suspend () -> Unit,
        transportReady: suspend () -> Unit,
    ): ByteArray {
        if (index !in track.media.segments.indices) throw IOException(BackendText.appleSegmentFailed(416))
        ensureSegmentHealthy(track)
        val cache = segmentCache
        if (priority == AppleSegmentPriority.Playback) cache?.touchPlayback(index)
        val key = segmentKey(track, index)
        while (true) {
            currentCoroutineContext().ensureActive()
            ensureSegmentHealthy(track)
            var producer = false
            val pending = synchronized(segmentLock) {
                inFlight[key] ?: run {
                    val selected = if (key in urgentSegments) AppleSegmentPriority.Playback else priority
                    AppleSegmentFlight(AppleSegmentAdmission.ticket(selected)).also {
                        inFlight[key] = it
                        producer = true
                    }
                }
            }
            if (!producer) {
                if (priority == AppleSegmentPriority.Playback) AppleSegmentAdmission.promote(pending.ticket)
                try {
                    val bytes = pending.result.await()
                    ensureSegmentHealthy(track)
                    if (priority == AppleSegmentPriority.Playback) cache?.touchPlayback(index)
                    return bytes
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            try {
                cache?.read(index)?.let { bytes ->
                    ensureSegmentHealthy(track)
                    if (priority == AppleSegmentPriority.Playback) cache.touchPlayback(index)
                    pending.result.complete(bytes)
                    return bytes
                }
                ensureSegmentHealthy(track)
                val fetched = produceSegment(track, index, pending.ticket, beforeProcessing, transportReady)
                ensureSegmentHealthy(track)
                cache?.let {
                    it.publishRangeIdentity(fetched.cacheIdentity)
                    it.enqueueWrite(index, fetched.bytes, pending.ticket.priority)
                }
                ensureSegmentHealthy(track)
                if (priority == AppleSegmentPriority.Playback) cache?.touchPlayback(index)
                pending.result.complete(fetched.bytes)
                return fetched.bytes
            } catch (error: Throwable) {
                // Detach this producer before waking surviving consumers; they may register a replacement.
                synchronized(segmentLock) { if (inFlight[key] === pending) inFlight.remove(key) }
                pending.result.completeExceptionally(error)
                throw error
            } finally {
                synchronized(segmentLock) { if (inFlight[key] === pending) inFlight.remove(key) }
            }
        }
    }

    internal fun prioritizeSegment(track: AppleResolvedTrack, index: Int) {
        val key = segmentKey(track, index)
        val flight = synchronized(segmentLock) {
            urgentSegments.add(key)
            inFlight[key]
        }
        segmentCache?.touchPlayback(index)
        // Never nest segmentLock with the admission lock.
        flight?.let { AppleSegmentAdmission.promote(it.ticket) }
    }

    internal fun releaseSegmentPriority(track: AppleResolvedTrack, index: Int) {
        val key = segmentKey(track, index)
        synchronized(segmentLock) { urgentSegments.remove(key) }
    }

    private fun segmentKey(track: AppleResolvedTrack, index: Int): AppleSegmentKey {
        val segment = track.media.segments.getOrNull(index) ?: throw IOException(BackendText.appleSegmentFailed(416))
        return AppleSegmentKey(track.media.adamId, track.variant.groupId, track.variant.codecs,
            track.variant.sampleRate, track.variant.bitDepth, segment.range)
    }

    private suspend fun produceSegment(track: AppleResolvedTrack, index: Int, ticket: AppleSegmentTicket,
        beforeProcessing: suspend () -> Unit, transportReady: suspend () -> Unit): AppleFetchedSegment {
        var status = "failed"
        var size = 0
        try {
            AppleSegmentAdmission.acquire(ticket)
            AppleSegmentAdmission.trace(ticket, track, index, "start", 0, null)
            val fetched = fetchSegmentUncached(track, index, ticket.job, ticket.priority, beforeProcessing, transportReady)
            ensureSegmentHealthy(track)
            size = fetched.bytes.size
            status = "ready"
            return fetched
        } catch (cancelled: CancellationException) {
            status = "cancelled"
            throw cancelled
        } catch (error: IOException) {
            reportMediaFailure(error)
            throw error
        } finally {
            AppleSegmentAdmission.release(ticket)
            AppleSegmentAdmission.trace(ticket, track, index, "end", size, status)
        }
    }


    internal fun segmentLookahead(track: AppleResolvedTrack, priority: AppleSegmentPriority): Int {
        ensureSegmentHealthy(track)
        return synchronized(rangeLock) {
            when (rangeIdentities[track.media.resourceUrl ?: restoredOrigin?.media?.resourceUrl]?.mode ?: AppleRangeMode.Unknown) {
                AppleRangeMode.Verified -> when (priority) {
                    AppleSegmentPriority.Playback -> APPLE_PLAYBACK_SEGMENT_LOOKAHEAD
                    AppleSegmentPriority.Download -> APPLE_DOWNLOAD_SEGMENT_LOOKAHEAD
                    AppleSegmentPriority.Background -> 2
                }
                AppleRangeMode.Unknown, AppleRangeMode.Serial -> 1
                AppleRangeMode.Failed -> throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.RangeIdentity)
            }
        }
    }

    internal fun segmentRangeMode(track: AppleResolvedTrack): String = synchronized(rangeLock) {
        (rangeIdentities[track.media.resourceUrl ?: restoredOrigin?.media?.resourceUrl]?.mode ?: AppleRangeMode.Unknown).name
    }

    internal fun verifiedRangeIdentity(track: AppleResolvedTrack): AppleSegmentRangeIdentity? = synchronized(rangeLock) {
        rangeIdentities[track.media.resourceUrl ?: restoredOrigin?.media?.resourceUrl]
            ?.takeIf { it.mode == AppleRangeMode.Verified }?.toCacheIdentity()
    }

    private fun ensureRangeHealthy(resource: HttpUrl) {
        val failed = synchronized(rangeLock) { rangeIdentities[resource]?.mode == AppleRangeMode.Failed }
        if (failed) {
            segmentCache?.takeIf { it.namespace.resourceUrl == resource.toString() }?.invalidate()
            throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.RangeIdentity)
        }
    }

    private suspend fun fetchSegmentUncached(track: AppleResolvedTrack, index: Int, job: Long,
        priority: AppleSegmentPriority, beforeProcessing: suspend () -> Unit,
        transportReady: suspend () -> Unit): AppleFetchedSegment = coroutineScope {
        val segment = track.media.segments.getOrNull(index) ?: throw IOException(BackendText.appleSegmentFailed(416))
        val encrypted = segment.keyKind == KeyKind.TRACK || segment.keyKind == KeyKind.PREFETCH
        val adam = if (segment.keyKind == KeyKind.PREFETCH) "0" else track.media.adamId
        var template: AppleServerPlayback.TemplateLease? = null
        // This function is reached only after replay, disk and shared in-flight misses. Both children
        // belong to this request; cancellation joins them before releasing any prepared native handle.
        val parameters = if (encrypted) async { template = authorization.prepareTemplate(adam, checkNotNull(segment.keyUri)) } else null
        val transport = async {
            val started = SystemClock.elapsedRealtime()
            fetchRange(track.media, segment.range, BackendText::appleSegmentFailed, segment = true,
                job = job, index = index, priority = priority).also {
                PlaybackDebugDiagnostics.timing("apple-transport", SystemClock.elapsedRealtime() - started, index, segment.range.length)
                transportReady()
            }
        }
        try {
            val fetched = transport.await()
            parameters?.await()
            beforeProcessing()
            currentCoroutineContext().ensureActive()
            authorization.requireCurrent()
            if (segment.keyKind == KeyKind.WIDEVINE) return@coroutineScope AppleFetchedSegment(fetched.bytes,
                fetched.cacheIdentity ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.CacheIdentity))
            val samples = scanFragment(fetched.bytes, encrypted, track.alacTiming, track.encryption,
                deviceMetadata = authorization is ApplePlaybackAuthorization.Device)
            val bytes = if (encrypted) {
                try {
                    val queued = SystemClock.elapsedRealtime()
                    appleSampleProcessing.withRequest(priority) {
                        val started = SystemClock.elapsedRealtime()
                        if (started > queued) PlaybackDebugDiagnostics.timing("apple-decrypt-wait", started - queued, index)
                        try {
                            template?.decrypt(fetched.bytes, samples) ?: authorization.decrypt(fetched.bytes, samples,
                                adam, checkNotNull(segment.keyUri), track.media.adamId, preparationDownload)
                        } finally {
                            PlaybackDebugDiagnostics.timing("apple-decrypt", SystemClock.elapsedRealtime() - started,
                                index, fetched.bytes.size.toLong())
                        }
                    }
                } catch (error: Exception) {
                    if (error !is CancellationException) {
                        PlaybackDebugDiagnostics.audio("Apple", track.media.adamId, track.variant.groupId,
                            "decrypt", "failed", businessCode = 2)
                    }
                    throw error
                }
            } else fetched.bytes
            if (encrypted && !loggedDecrypt) {
                loggedDecrypt = true
                PlaybackDebugDiagnostics.audio("Apple", track.media.adamId, track.variant.groupId,
                    "decrypt", "ready", businessCode = 2, bytes = bytes.size.toLong())
            }
            for (sample in samples) track.alacConfig?.let { repairAlacEnd(bytes, sample, it) }
            currentCoroutineContext().ensureActive()
            authorization.requireCurrent()
            AppleFetchedSegment(bytes,
                fetched.cacheIdentity ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.CacheIdentity))
        } finally {
            withContext(NonCancellable) {
                transport.cancelAndJoin()
                parameters?.cancelAndJoin()
            }
            template?.close()
        }
    }

    internal fun sampleRanges(fragment: ByteArray, timing: AppleAlacTiming?): List<AppleEncryptedSample> =
        scanFragment(fragment, sanitizeEncryption = false, timing = timing)

    fun generatedPlaylist(track: AppleResolvedTrack, requestId: Long): ByteArray {
        val base = "apple-native://$requestId"
        return buildString {
            append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:")
            append(ceil((track.media.segments.maxOfOrNull { it.durationMs } ?: 1L) / 1000.0).toInt().coerceAtLeast(1))
            append("\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n")
            append("#EXT-X-MAP:URI=\"").append(base).append("/init\"\n")
            for (index in track.media.segments.indices) {
                append("#EXTINF:").append(track.media.segments[index].durationMs / 1000.0).append(",\n")
                append(base).append("/segment/").append(index).append('\n')
            }
            append("#EXT-X-ENDLIST\n")
        }.toByteArray(Charsets.UTF_8)
    }
    fun generatedWidevinePlaylist(track: AppleResolvedTrack, requestId: Long): ByteArray {
        val keyUri = track.widevineUri ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.WidevineKey)
        val pssh = track.widevinePssh ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.WidevinePssh)
        val psshUri = "data:text/plain;base64," + Base64.encodeToString(pssh, Base64.NO_WRAP)
        val base = "apple-native://$requestId"
        val sourceText = track.media.sourceText ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.PlaylistSource)
        val playlistUrl = track.media.playlistUrl ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.PlaylistBase)
        val output = StringBuilder(sourceText.length + psshUri.length)
        var segmentIndex = 0
        for (raw in sourceText.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    if (attrs["URI"] == keyUri) {
                        output.append("#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"").append(psshUri)
                            .append("\",KEYFORMAT=\"").append(WIDEVINE_KEYFORMAT).append("\",KEYFORMATVERSIONS=\"1\"")
                        attrs["IV"]?.let { output.append(",IV=").append(it) }
                        output.append('\n')
                    } else output.append(raw).append('\n')
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    val uri = attrs["URI"] ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.MapUri)
                    val resolved = playlistUrl.resolve(uri) ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.MapResource)
                    if (resolved.scheme != "https") throw IOException(BackendText.appleMediaUriInvalid)
                    output.append("#EXT-X-MAP:")
                    attrs.forEach { (name, value) ->
                        if (name != "URI" && name != "BYTERANGE") output.append(name).append('=').append(value).append(',')
                    }
                    output.append("URI=\"").append(base).append("/init\"\n")
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> Unit
                line.isNotEmpty() && !line.startsWith('#') -> {
                    val resolved = playlistUrl.resolve(line) ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.PlaylistSegmentUri)
                    if (resolved.scheme != "https" || segmentIndex !in track.media.segments.indices) {
                        throw IOException(BackendText.appleMediaUriInvalid)
                    }
                    output.append(base).append("/segment/").append(segmentIndex++).append('\n')
                }
                else -> output.append(raw).append('\n')
            }
        }
        if (segmentIndex != track.media.segments.size) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.PlaylistSegmentCount)
        return output.toString().toByteArray(Charsets.UTF_8)
    }


    private suspend fun isPlayable(variant: AppleVariant): Boolean {
        if (variant.widevine) return android.media.MediaDrm.isCryptoSchemeSupported(androidx.media3.common.C.WIDEVINE_UUID)
        val group = variant.groupId.lowercase()
        val codec = variant.codecs.lowercase()
        if (group.contains("alac") || codec.contains("alac")) {
            // The init cookie is validated after fetching the selected candidate; the decoder also probes here when possible.
            return true
        }
        if (group.contains("atmos") || codec.contains("ec-3") || codec.contains("ec3")) {
            return hasEac3Decoder(variant)
        }
        return variant.audioQuality != "unknown"
    }

    private fun hasEac3Decoder(variant: AppleVariant): Boolean = listOf(MimeTypes.AUDIO_E_AC3, "audio/eac3-joc").any { mime ->
        val format = Format.Builder().setSampleMimeType(mime)
            .setChannelCount(variant.channels?.substringBefore('/')?.toIntOrNull() ?: 2)
            .setSampleRate(variant.sampleRate.takeIf { it > 0 } ?: 48_000)
            .build()
        runCatching {
            MediaCodecUtil.getDecoderInfosSoftMatch(MediaCodecSelector.DEFAULT, format, false, false)
                .any { it.isFormatSupported(format) }
        }.getOrDefault(false)
    }



    private suspend fun getText(url: HttpUrl, stage: AppleMediaStage, failureMessage: (Int) -> String): String {
        val first = request(url, null, stage)
        if (first.first == 403) {
            val retry = request(url, APPLE_USER_AGENT, stage)
            return appleMediaText(retry.first, retry.second, stage, retry.third, failureMessage)
        }
        return appleMediaText(first.first, first.second, stage, first.third, failureMessage)
    }

    private suspend fun request(url: HttpUrl, userAgent: String?, stage: AppleMediaStage): Triple<Int, String, String> {
        if (url.scheme != "https" || url.username.isNotEmpty() || url.password.isNotEmpty()) throw IOException(BackendText.appleMediaUriInvalid)
        val request = Request.Builder().url(url).get().apply { if (userAgent != null) header("User-Agent", userAgent) }.build()
        return withContext(Dispatchers.IO) {
            applePlaylistRead { urgent ->
                appleReadOnce(client, request, urgent) { call, _ ->
                    authorization.requireCurrent()
                    apiRequest(call, stage)
                }
            }
        }
    }

    private suspend fun apiRequest(call: Call, stage: AppleMediaStage): Triple<Int, String, String> {
        return kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val request = call.request()
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, error: IOException) {
                    PlaybackDebugDiagnostics.appleMedia(1, stage.code, 0, 0, request.url.host)
                    if (cont.isActive) cont.resumeWith(Result.failure(error))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.use { value ->
                        if (cont.isActive) {
                            val finalUrl = value.request.url
                            PlaybackDebugDiagnostics.appleMedia(1, stage.code, 0, value.code, finalUrl.host)
                            val initialWasHttps = request.url.scheme == "https"
                            if ((initialWasHttps && finalUrl.scheme != "https") || finalUrl.username.isNotEmpty() || finalUrl.password.isNotEmpty()) {
                                cont.resumeWith(Result.failure(IOException(BackendText.appleMediaUriInvalid)))
                            } else {
                                try { cont.resumeWith(Result.success(Triple(value.code, value.body?.string().orEmpty(), finalUrl.host))) }
                                catch (error: Exception) { cont.resumeWith(Result.failure(error)) }
                            }
                        }
                    }
                }
            })
        }
    }

    private suspend fun fetchRange(
        playlist: AppleMediaPlaylist,
        range: AppleByteRange,
        failureMessage: (Int) -> String,
        segment: Boolean = false,
        job: Long = 0L,
        index: Int = -1,
        priority: AppleSegmentPriority = AppleSegmentPriority.Background,
        captureResourceIdentity: Boolean = false,
    ): AppleFetchedRange {
        val length = range.length
        val resource = checkNotNull(playlist.resourceUrl)
        if (length <= 0 || length > Int.MAX_VALUE || range.start < 0) throw IOException(failureMessage(416))
        val identity = if (segment) synchronized(rangeLock) { rangeIdentities[playlist.resourceUrl] } else null
        val maxChunks = when (priority) {
            AppleSegmentPriority.Playback -> APPLE_RANGE_PARALLEL_MAX_CHUNKS_PLAYBACK
            AppleSegmentPriority.Download -> APPLE_RANGE_PARALLEL_MAX_CHUNKS_DOWNLOAD
            AppleSegmentPriority.Background -> APPLE_RANGE_PARALLEL_MAX_CHUNKS_BACKGROUND
        }
        val chunks = if (segment && identity?.mode == AppleRangeMode.Verified && length >= APPLE_RANGE_PARALLEL_MIN_BYTES) {
            minOf(maxChunks.toLong(), (length + APPLE_RANGE_PARALLEL_CHUNK_BYTES - 1) / APPLE_RANGE_PARALLEL_CHUNK_BYTES).toInt()
        } else 1
        if (chunks < 2) {
            return fetchRangeSingle(playlist, range, failureMessage, segment, job, index, priority, captureResourceIdentity)
        }

        val destination = ByteArray(length.toInt())
        val ranges = ArrayList<Pair<AppleByteRange, Int>>(chunks)
        val baseLength = length / chunks
        val extra = length % chunks
        var offset = 0L
        repeat(chunks) { part ->
            val partLength = baseLength + if (part.toLong() < extra) 1L else 0L
            val partRange = AppleByteRange(range.start + offset, range.start + offset + partLength - 1)
            ranges += partRange to Math.toIntExact(offset)
            offset = Math.addExact(offset, partLength)
        }
        if (BuildConfig.DEBUG) Log.d("FantasticPlayback", "apple-segment-split id=${playlist.adamId.appleLogToken()} " +
            "index=$index priority=$priority chunks=$chunks bytes=$length")
        val results = coroutineScope {
            ranges.map { (partRange, destinationOffset) ->
                async(Dispatchers.IO) {
                    fetchRangeSingle(playlist, partRange, failureMessage, segment, job, index, priority,
                        destination = destination, destinationOffset = destinationOffset)
                }
            }.awaitAll()
        }
        val expectedIdentity = checkNotNull(identity).toCacheIdentity()
        if (results.any { it.cacheIdentity != expectedIdentity }) {
            failRangeIdentity(resource)
            throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.RangeIdentity)
        }
        return AppleFetchedRange(destination, expectedIdentity)
    }

    private suspend fun fetchRangeSingle(
        playlist: AppleMediaPlaylist,
        range: AppleByteRange,
        failureMessage: (Int) -> String,
        segment: Boolean,
        job: Long,
        index: Int,
        priority: AppleSegmentPriority,
        captureResourceIdentity: Boolean = false,
        destination: ByteArray? = null,
        destinationOffset: Int = 0,
    ): AppleFetchedRange {
        val length = range.length
        val resource = checkNotNull(playlist.resourceUrl)
        var last: IOException? = null
        repeat(4) { attempt ->
            try {
                if (segment) ensureRangeHealthy(resource)
                val builder = Request.Builder().url(resource)
                    .header("Range", "bytes=${range.start}-${range.end}").get()
                if (segment) {
                    val current = synchronized(rangeLock) { rangeIdentities[playlist.resourceUrl] }
                    if (current?.mode == AppleRangeMode.Failed) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.RangeIdentity)
                    if (current?.mode == AppleRangeMode.Verified) builder.header("If-Range", checkNotNull(current.etag))
                    if (BuildConfig.DEBUG) builder.tag(AppleSegmentHttpTrace::class.java, AppleSegmentHttpTrace(job, index, range))
                }
                val request = builder.build()
                val freshConnection = last is java.net.SocketTimeoutException
                val first = requestBytes(request, range, segment, priority, destination, destinationOffset, attempt, freshConnection)
                val reply = if (first.code == 403) {
                    requestBytes(request.newBuilder().header("User-Agent", APPLE_USER_AGENT).build(),
                        range, segment, priority, destination, destinationOffset, attempt, freshConnection = false)
                } else first
                if (reply.code != 200 && reply.code != 206) throw AppleMediaHttpFailure(reply.code, failureMessage(reply.code),
                    if (segment) AppleMediaStage.Segment else AppleMediaStage.Init, reply.finalResource.host)
                val body = reply.body ?: EMPTY_APPLE_RANGE_BODY
                val result = when {
                    destination != null -> {
                        if (reply.code != 206 || reply.body != null || length + destinationOffset > destination.size) {
                            throw AppleLocalVerificationFailure(if (segment) AppleMediaVerifyPoint.SegmentResponse else AppleMediaVerifyPoint.InitResponse)
                        }
                        EMPTY_APPLE_RANGE_BODY
                    }
                    else -> body
                }
                if (destination == null && result.size.toLong() != length) throw AppleLocalVerificationFailure(
                    if (segment) AppleMediaVerifyPoint.SegmentLength else AppleMediaVerifyPoint.InitLength)
                val accepted = if (segment || captureResourceIdentity) {
                    acceptRangeIdentity(resource,
                        rangeIdentity(range, reply.code, reply.contentRange, reply.etag, reply.finalResource, segment))
                } else null
                return AppleFetchedRange(result, accepted?.toCacheIdentity())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                last = error
                reportMediaFailure(error)
                if (error.appleQualityCanFallBack()) throw error
                if ((segment || captureResourceIdentity) &&
                    synchronized(rangeLock) { rangeIdentities[playlist.resourceUrl]?.mode == AppleRangeMode.Failed }) throw error
                if (attempt < 3 && error !is AppleRouteChanged && error !is java.net.SocketTimeoutException) {
                    kotlinx.coroutines.delay(500L * (1L shl attempt))
                }
            }
        }
        throw checkNotNull(last)
    }

    private suspend fun requestBytes(
        request: Request,
        range: AppleByteRange,
        segment: Boolean,
        priority: AppleSegmentPriority,
        destination: ByteArray?,
        destinationOffset: Int,
        attempt: Int,
        freshConnection: Boolean,
    ): AppleRangeReply = appleRangeAdmission.withRequest(priority) {
        val playback = priority == AppleSegmentPriority.Playback ||
            priority == AppleSegmentPriority.Background && AppleBufferPolicy.pauseBackground
        appleReadOnce(client, request, urgent = playback && attempt == 0,
            playbackAttempt = attempt.takeIf { playback }, freshConnection = freshConnection) { call, progress ->
            authorization.requireCurrent()
            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: Call, error: IOException) {
                        PlaybackDebugDiagnostics.appleMedia(1, (if (segment) AppleMediaStage.Segment else AppleMediaStage.Init).code,
                            0, 0, request.url.host)
                        if (cont.isActive) cont.resumeWith(Result.failure(error))
                    }
                    override fun onResponse(call: Call, response: Response) {
                        response.use { value ->
                            if (!cont.isActive) return@use
                            try {
                                val url = value.request.url
                                PlaybackDebugDiagnostics.appleMedia(1, (if (segment) AppleMediaStage.Segment else AppleMediaStage.Init).code,
                                    0, value.code, url.host)
                                if (url.scheme != "https" || url.username.isNotEmpty() || url.password.isNotEmpty()) {
                                    throw IOException(BackendText.appleMediaUriInvalid)
                                }
                                val contentRange = value.header("Content-Range")
                                val etag = value.header("ETag")
                                val bytes = if (value.code == 200 || value.code == 206) {
                                    if (call.isCanceled()) throw IOException(BackendText.wrapperRequestFailed)
                                    if (segment) validateRangeIdentity(request.url, rangeIdentity(range, value.code, contentRange, etag, url))
                                    val body = value.body ?: throw AppleLocalVerificationFailure(
                                        if (segment) AppleMediaVerifyPoint.SegmentBody else AppleMediaVerifyPoint.InitBody)
                                    if (value.code == 206) {
                                        val expected = Math.toIntExact(range.length)
                                        if (body.contentLength() >= 0 && body.contentLength() != range.length ||
                                            destinationOffset < 0 || destination != null && destinationOffset.toLong() + expected > destination.size) {
                                            throw AppleLocalVerificationFailure(if (segment) AppleMediaVerifyPoint.SegmentLength else AppleMediaVerifyPoint.InitLength)
                                        }
                                        val output = destination ?: ByteArray(expected)
                                        val input = body.byteStream()
                                        var written = 0
                                        while (written < expected) {
                                            if (!cont.isActive) return@use
                                            val count = input.read(output, destinationOffset + written, expected - written)
                                            if (count <= 0) throw java.io.EOFException(BackendText.appleSegmentLengthMismatch)
                                            written += count
                                            progress?.advanced()
                                        }
                                        if (input.read() != -1) throw AppleLocalVerificationFailure(if (segment) AppleMediaVerifyPoint.SegmentLength else AppleMediaVerifyPoint.InitLength)
                                        if (destination == null) output else null
                                    } else {
                                        if (destination != null) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.SegmentResponse)
                                        readSerialRange(body, range, progress)
                                    }
                                } else ByteArray(0)
                                if (cont.isActive) cont.resumeWith(Result.success(AppleRangeReply(value.code, bytes, contentRange, etag, url)))
                            } catch (error: Exception) {
                                if (cont.isActive) cont.resumeWith(Result.failure(error))
                            }
                        }
                    }
                })
            }
        }
    }

    // A serial server may ignore Range and send a whole file. Retain only this fragment.
    private fun readSerialRange(body: okhttp3.ResponseBody, range: AppleByteRange, progress: AppleReadProgress?): ByteArray {
        val source = body.source()
        val length = range.length
        val declared = body.contentLength()
        if (declared < 0 && range.start != 0L) {
            // An unframed 200 may also contain just the requested fragment.
            while (source.buffer.size <= length) {
                val more = source.request(minOf(length + 1, source.buffer.size + 8192L))
                progress?.advanced()
                if (!more) break
            }
        }
        val whole = if (declared >= 0L) declared > length else source.buffer.size > length
        if (whole) {
            var skip = range.start
            while (skip > 0L) {
                val count = minOf(8192L, skip)
                source.skip(count)
                skip -= count
                progress?.advanced()
            }
        }
        val bytes = ByteArray(Math.toIntExact(length))
        var offset = 0
        while (offset < bytes.size) {
            val count = source.read(bytes, offset, bytes.size - offset)
            if (count <= 0) throw java.io.EOFException(BackendText.appleSegmentLengthMismatch)
            offset += count
            progress?.advanced()
        }
        return bytes
    }

    private fun rangeIdentity(
        range: AppleByteRange,
        code: Int,
        contentRange: String?,
        etag: String?,
        finalResource: HttpUrl,
        segment: Boolean = true,
    ): AppleRangeIdentity {
        val fields = appleContentRange.matchEntire(contentRange.orEmpty())?.groupValues
        val start = fields?.getOrNull(1)?.toLongOrNull()
        val end = fields?.getOrNull(2)?.toLongOrNull()
        val total = fields?.getOrNull(3)?.toLongOrNull()
        if (code == 206 && (start != range.start || end != range.end || total == null || total <= end)) {
            throw AppleLocalVerificationFailure(if (segment) AppleMediaVerifyPoint.SegmentContentRange else AppleMediaVerifyPoint.InitContentRange)
        }
        if (code == 206 && etag != null && appleStrongTag.matches(etag) && finalResource.scheme == "https" &&
            finalResource.username.isEmpty() && finalResource.password.isEmpty()) {
            return AppleRangeIdentity(AppleRangeMode.Verified, checkNotNull(total), etag, finalResource)
        }
        return AppleRangeIdentity(AppleRangeMode.Serial, finalResource = finalResource)
    }

    private fun AppleRangeIdentity.toCacheIdentity(): AppleSegmentRangeIdentity = when (mode) {
        AppleRangeMode.Verified -> AppleSegmentRangeIdentity(
            AppleSegmentRangeMode.Verified, total, etag, checkNotNull(finalResource).toString())
        AppleRangeMode.Serial -> AppleSegmentRangeIdentity(AppleSegmentRangeMode.Serial)
        else -> throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.RangeIdentity)
    }

    private fun validateRangeIdentity(resource: HttpUrl, reply: AppleRangeIdentity) {
        val failed = synchronized(rangeLock) {
            val current = rangeIdentities[resource] ?: return@synchronized false
            current.mode == AppleRangeMode.Failed || current.mode == AppleRangeMode.Verified && current != reply
        }
        if (failed) {
            failRangeIdentity(resource)
            throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.RangeIdentity)
        }
    }

    private fun acceptRangeIdentity(resource: HttpUrl, reply: AppleRangeIdentity): AppleRangeIdentity {
        val accepted = synchronized(rangeLock) {
            val current = rangeIdentities[resource]
            when (current?.mode ?: AppleRangeMode.Unknown) {
                AppleRangeMode.Unknown -> reply.also { rangeIdentities[resource] = it }
                AppleRangeMode.Serial -> checkNotNull(current)
                AppleRangeMode.Failed -> null
                AppleRangeMode.Verified -> if (current == reply) current else null
            }
        }
        if (accepted == null) {
            failRangeIdentity(resource)
            throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.RangeIdentity)
        }
        return accepted
    }

    private fun failRangeIdentity(resource: HttpUrl) {
        synchronized(rangeLock) { rangeIdentities[resource] = AppleRangeIdentity(AppleRangeMode.Failed) }
        segmentCache?.takeIf { it.namespace.resourceUrl == resource.toString() }?.invalidate()
    }



    private fun requireHttps(value: String): HttpUrl {
        val url = value.toHttpUrlOrNull() ?: throw IOException(BackendText.appleMediaUriInvalid)
        if (url.scheme != "https" || url.username.isNotEmpty() || url.password.isNotEmpty()) throw IOException(BackendText.appleMediaUriInvalid)
        return url
    }

    companion object {
        private const val PREFETCH_URI = "skd://itunes.apple.com/P000000000/s1/e1"
        private const val WIDEVINE_KEYFORMAT = "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
        private const val APPLE_USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        internal fun parseMaster(text: String, base: HttpUrl): List<AppleVariant> {
            if (!text.trimStart().startsWith("#EXTM3U")) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.MasterHeader)
            val groups = HashMap<String, Map<String, String>>()
            val variants = ArrayList<AppleVariant>()
            var pending: Map<String, String>? = null
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                when {
                    line.startsWith("#EXT-X-MEDIA:") -> {
                        val attrs = parseAttributes(line.substringAfter(':'))
                        if (attrs["TYPE"] == "AUDIO" && attrs["GROUP-ID"] != null) groups[attrs.getValue("GROUP-ID")] = attrs
                    }
                    line.startsWith("#EXT-X-STREAM-INF:") -> pending = parseAttributes(line.substringAfter(':'))
                    line.isNotEmpty() && !line.startsWith('#') && pending != null -> {
                        val attrs = pending!!
                        pending = null
                        val group = attrs["AUDIO"].orEmpty()
                        val audio = groups[group]
                        val target = base.resolve(line) ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.CandidateUri)
                        if (target.scheme != "https") throw IOException(BackendText.appleMediaUriInvalid)
                        variants += AppleVariant(target.toString(), group, attrs["CODECS"].orEmpty(),
                            (attrs["AVERAGE-BANDWIDTH"] ?: attrs["BANDWIDTH"])?.toLongOrNull() ?: 0L,
                            audio?.get("CHANNELS"), audio?.get("SAMPLE-RATE")?.toIntOrNull() ?: 0,
                            audio?.get("BIT-DEPTH")?.toIntOrNull() ?: 0, attrs["QUALITY"])
                    }
                }
            }
            return variants
        }

        private fun parseAttributes(value: String): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            var start = 0
            var quote = false
            for (index in value.indices) {
                when (value[index]) {
                    '"' -> quote = !quote
                    ',' -> if (!quote) {
                        parseAttribute(value.substring(start, index), result)
                        start = index + 1
                    }
                }
            }
            parseAttribute(value.substring(start), result)
            return result
        }

        private fun parseAttribute(raw: String, into: MutableMap<String, String>) {
            val equals = raw.indexOf('=')
            if (equals <= 0) return
            val key = raw.substring(0, equals).trim()
            val value = raw.substring(equals + 1).trim().removeSurrounding("\"")
            into[key] = value
        }

        internal fun parseMediaPlaylist(text: String, playlistUrl: HttpUrl, adamIdHint: String,
            requireTemariSampleAes: Boolean = false): AppleMediaPlaylist {
            if (!text.trimStart().startsWith("#EXTM3U")) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.MediaHeader)
            var init: AppleByteRange? = null
            var resourceUrl: HttpUrl? = null
            var currentKey: String? = null
            var currentKeyKind: KeyKind? = null
            var duration = 0.0
            var pendingDuration: Double? = null
            var next = 0L
            var totalBytes = 0L
            val segments = ArrayList<AppleMediaSegment>()
            val fileName = playlistUrl.encodedPath.substringAfterLast('/')
            val adamId = Regex("_A(\\d+)[._]").find(fileName)?.groupValues?.get(1)
                ?: playlistUrl.fragment?.substringAfter("adamId=", "")?.takeIf { it.matches(Regex("\\d+")) }
                ?: adamIdHint
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                when {
                    line.startsWith("#EXT-X-KEY:") -> {
                        val attrs = parseAttributes(line.substringAfter(':'))
                        val method = attrs["METHOD"]
                        val uri = attrs["URI"]
                        val format = attrs["KEYFORMAT"].orEmpty().lowercase()
                        if (uri != null && uri.startsWith("data:") && (format.isEmpty() || format != WIDEVINE_KEYFORMAT)) continue
                        if (method == "NONE" || uri.isNullOrEmpty()) {
                            currentKey = null
                            currentKeyKind = null
                        } else {
                            if (requireTemariSampleAes && uri.startsWith("skd://") && method != "SAMPLE-AES")
                                throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.KeyKind)
                            currentKey = uri
                            currentKeyKind = when {
                                uri == PREFETCH_URI -> KeyKind.PREFETCH
                                uri.startsWith("data:") -> KeyKind.WIDEVINE
                                uri.startsWith("skd://") -> KeyKind.TRACK
                                else -> throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.KeyKind)
                            }
                        }
                    }
                    line.startsWith("#EXT-X-MAP:") -> {
                        val attrs = parseAttributes(line.substringAfter(':'))
                        val uri = attrs["URI"] ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.MapUri)
                        val range = attrs["BYTERANGE"] ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.MapRange)
                        resourceUrl = playlistUrl.resolve(uri) ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.MapResource)
                        if (resourceUrl?.scheme != "https") throw IOException(BackendText.appleMediaUriInvalid)
                        val parsed = parseRange(range, 0L)
                        init = parsed
                        next = parsed.end + 1
                    }
                    line.startsWith("#EXTINF:") -> pendingDuration = line.substringAfter(':').substringBefore(',').toDoubleOrNull()
                    line.startsWith("#EXT-X-BYTERANGE:") -> {
                        val range = parseRange(line.substringAfter(':'), next)
                        next = range.end + 1
                        val seconds = pendingDuration ?: 0.0
                        val ms = (seconds * 1000).toLong().coerceAtLeast(0)
                        segments += AppleMediaSegment(range, duration.toLong(), ms, currentKey, currentKeyKind)
                        duration += ms
                        totalBytes = maxOf(totalBytes, range.end + 1)
                        pendingDuration = null
                    }
                }
            }
            val initial = init ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.InitMissing)
            val url = resourceUrl ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.ResourceMissing)
            if (segments.isEmpty()) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.SegmentsMissing)
            return AppleMediaPlaylist(playlistUrl, url, adamId, initial, segments, duration.toLong(),
                maxOf(totalBytes, initial.end + 1), text)
        }

        private fun parseRange(value: String, fallbackOffset: Long): AppleByteRange {
            val parts = value.trim().removeSurrounding("\"").split('@', limit = 2)
            val length = parts[0].toLongOrNull()?.takeIf { it > 0 } ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.RangeLength)
            val start = if (parts.size > 1) parts[1].toLongOrNull() else fallbackOffset
            if (start == null || start < 0 || Long.MAX_VALUE - start < length) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.RangeOffset)
            return AppleByteRange(start, start + length - 1)
        }

        private data class Box(val type: String, val start: Int, val body: Int, val end: Int)

        private fun boxes(bytes: ByteArray, start: Int = 0, end: Int = bytes.size): List<Box> {
            val out = ArrayList<Box>()
            var pos = start
            val limit = end.coerceAtMost(bytes.size)
            while (pos >= 0 && pos + 8 <= limit) {
                val size32 = readU32(bytes, pos)
                val header: Int
                val size: Long
                when (size32) {
                    0L -> { size = (limit - pos).toLong(); header = 8 }
                    1L -> {
                        if (pos + 16 > limit) break
                        size = readU64(bytes, pos + 8)
                        header = 16
                    }
                    else -> { size = size32; header = 8 }
                }
                if (size < header || size > Int.MAX_VALUE || pos.toLong() + size > limit) break
                out += Box(String(bytes, pos + 4, 4, Charsets.ISO_8859_1), pos, pos + header, pos + size.toInt())
                pos += size.toInt()
            }
            return out
        }

        private fun patchInit(source: ByteArray): ByteArray {
            val bytes = source.copyOf()
            val rename = ArrayList<Pair<Int, String>>()
            val wipe = ArrayList<IntRange>()
            for (moov in boxes(bytes).filter { it.type == "moov" }) {
                for (child in boxes(bytes, moov.body, moov.end)) {
                    if (child.type == "pssh") rename += child.start to "free"
                    if (child.type != "trak") continue
                    val mdia = findChild(bytes, child, "mdia") ?: continue
                    val minf = findChild(bytes, mdia, "minf") ?: continue
                    val stbl = findChild(bytes, minf, "stbl") ?: continue
                    val stsd = findChild(bytes, stbl, "stsd") ?: continue
                    for (entry in boxes(bytes, stsd.body + 8, stsd.end)) {
                        val fields = when (entry.type) { "enca" -> 28; "encv" -> 78; else -> continue }
                        val sinf = boxes(bytes, entry.body + fields, entry.end).firstOrNull { it.type == "sinf" } ?: continue
                        val frma = boxes(bytes, sinf.body, sinf.end).firstOrNull { it.type == "frma" } ?: continue
                        if (frma.body + 4 > frma.end) continue
                        val original = String(bytes, frma.body, 4, Charsets.ISO_8859_1)
                        rename += entry.start to original
                        rename += sinf.start to "free"
                        if (sinf.body < sinf.end) wipe += sinf.body until sinf.end
                    }
                }
            }
            rename.forEach { (offset, type) -> type.toByteArray(Charsets.ISO_8859_1).copyInto(bytes, offset + 4) }
            wipe.forEach { range -> bytes.fill(0, range.first, range.last + 1) }
            return bytes
        }

        private fun parseTrackEncryption(bytes: ByteArray, requireDeviceMetadata: Boolean): Map<Long, Map<Int, AppleTrackEncryption>> {
            val result = LinkedHashMap<Long, Map<Int, AppleTrackEncryption>>()
            val defaultDescriptions = LinkedHashMap<Long, Int>()
            for (moov in boxes(bytes).filter { it.type == "moov" }) {
                val mvex = findChild(bytes, moov, "mvex") ?: continue
                for (trex in boxes(bytes, mvex.body, mvex.end).filter { it.type == "trex" }) {
                    if (trex.body + 12 > trex.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    val index = readU32(bytes, trex.body + 8)
                    if (index !in 1..Int.MAX_VALUE.toLong()) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    defaultDescriptions[readU32(bytes, trex.body + 4)] = index.toInt()
                }
            }
            for (moov in boxes(bytes).filter { it.type == "moov" }) for (trak in boxes(bytes, moov.body, moov.end).filter { it.type == "trak" }) {
                val tkhd = findChild(bytes, trak, "tkhd") ?: continue
                if (tkhd.body + 4 > tkhd.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                val version = bytes[tkhd.body].toInt() and 255
                val idAt = tkhd.body + when (version) { 0 -> 12; 1 -> 20; else -> throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader) }
                if (idAt + 4 > tkhd.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                val trackId = readU32(bytes, idAt)
                val mdia = findChild(bytes, trak, "mdia") ?: continue
                val minf = findChild(bytes, mdia, "minf") ?: continue
                val stbl = findChild(bytes, minf, "stbl") ?: continue
                val stsd = findChild(bytes, stbl, "stsd") ?: continue
                if (stsd.body + 8 > stsd.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                val descriptions = LinkedHashMap<Int, AppleTrackEncryption>()
                for ((index, entry) in boxes(bytes, stsd.body + 8, stsd.end).withIndex()) {
                    val fixed = when (entry.type) { "enca", "alac", "mp4a" -> 28; "encv" -> 78; else -> continue }
                    if (entry.body + fixed > entry.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    val sinf = boxes(bytes, entry.body + fixed, entry.end).firstOrNull { it.type == "sinf" } ?: continue
                    val scheme = findChild(bytes, sinf, "schm")
                    if (!requireDeviceMetadata && scheme == null) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    if (scheme != null && (scheme.body + 8 > scheme.end || String(bytes, scheme.body + 4, 4, Charsets.US_ASCII) != "cbcs"))
                        throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    val schi = findChild(bytes, sinf, "schi")
                    if (schi == null) {
                        // Legacy server SAMPLE-AES templates carry their own state, not Device IV metadata.
                        if (!requireDeviceMetadata && boxes(bytes, sinf.body, sinf.end).lastOrNull()?.end == sinf.end) continue
                        throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    }
                    val tenc = findChild(bytes, schi, "tenc")
                    if (tenc == null) {
                        if (!requireDeviceMetadata && (schi.body == schi.end ||
                                boxes(bytes, schi.body, schi.end).lastOrNull()?.end == schi.end)) continue
                        throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    }
                    if (tenc.body + 24 > tenc.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    val tencVersion = bytes[tenc.body].toInt() and 255
                    val protected = bytes[tenc.body + 6].toInt() and 255
                    val ivSize = bytes[tenc.body + 7].toInt() and 255
                    if (tencVersion !in 0..1 || protected != 1 || ivSize !in intArrayOf(0, 8, 16))
                        throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    val pattern = if (tencVersion == 1) bytes[tenc.body + 5].toInt() and 255 else 0
                    val constant = if (ivSize == 0 && tenc.body + 24 < tenc.end) {
                        val size = bytes[tenc.body + 24].toInt() and 255
                        if (size !in intArrayOf(8, 16) || tenc.body + 25 + size != tenc.end)
                            throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                        bytes.copyOfRange(tenc.body + 25, tenc.end)
                    } else null
                    if (ivSize != 0 && tenc.body + 24 != tenc.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    descriptions[index + 1] = AppleTrackEncryption(ivSize, constant, pattern ushr 4, pattern and 15)
                }
                if (descriptions.isNotEmpty()) {
                    // Entry zero is the track's trex default; real stsd entries remain one-based.
                    descriptions[0] = descriptions[defaultDescriptions[trackId] ?: 1]
                        ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    result[trackId] = descriptions
                }
            }
            return result
        }

        private fun sampleEncryption(bytes: ByteArray, traf: List<Box>, defaults: AppleTrackEncryption?,
            samples: List<AppleEncryptedSample>): List<AppleEncryptedSample> {
            val sencs = traf.filter { it.type == "senc" }
            if (sencs.size > 1 || sencs.isEmpty() && traf.any { it.type == "saiz" || it.type == "saio" })
                throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
            if (sencs.isEmpty()) return samples.map { it.copy(iv = defaults?.constantIv,
                cryptBlocks = defaults?.cryptBlocks ?: 0, skipBlocks = defaults?.skipBlocks ?: 0) }
            val senc = sencs.single()
            val ivSize = defaults?.ivSize ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
            if (senc.body + 8 > senc.end || readU24(bytes, senc.body + 1) and 2.inv() != 0 ||
                readU32(bytes, senc.body + 4) != samples.size.toLong()) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
            val hasSubsamples = readU24(bytes, senc.body + 1) and 2 != 0
            var cursor = senc.body + 8
            val result = samples.map { sample ->
                val iv = if (ivSize == 0) defaults.constantIv else {
                    val end = checkedAdvance(cursor, ivSize, senc.end)
                    bytes.copyOfRange(cursor, end).also { cursor = end }
                }
                val subsamples = if (!hasSubsamples) emptyList() else {
                    val headerEnd = checkedAdvance(cursor, 2, senc.end)
                    val count = ((bytes[cursor].toInt() and 255) shl 8) or (bytes[cursor + 1].toInt() and 255)
                    cursor = headerEnd
                    if (count > (senc.end - cursor) / 6) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                    var consumed = 0L
                    List(count) {
                        val clear = ((bytes[cursor].toInt() and 255) shl 8) or (bytes[cursor + 1].toInt() and 255)
                        val encrypted = readU32(bytes, cursor + 2)
                        cursor += 6
                        consumed += clear.toLong() + encrypted
                        if (encrypted > Int.MAX_VALUE || consumed > sample.size) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                        HiroSubsample(clear, encrypted.toInt())
                    }
                }
                sample.copy(iv = iv, cryptBlocks = defaults.cryptBlocks, skipBlocks = defaults.skipBlocks, subsamples = subsamples)
            }
            if (cursor != senc.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
            return result
        }

        /** Temari handles the whole aligned sample prefix. IV/pattern material belongs to Device;
         * explicit layouts that skip bytes or replace the sample key are not interchangeable. */
        private fun temariSamples(bytes: ByteArray, traf: List<Box>, defaults: AppleTrackEncryption?,
            samples: List<AppleEncryptedSample>): List<AppleEncryptedSample> {
            if (defaults != null && defaults.skipBlocks != 0) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
            for (box in traf) {
                if (box.type != "sgpd" && box.type != "sbgp") continue
                if (box.body + 8 > box.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                val group = String(bytes, box.body + 4, 4, Charsets.ISO_8859_1)
                if (group == "seig" || group == "seam") throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
            }
            val sencs = traf.filter { it.type == "senc" }
            if (sencs.size > 1 || sencs.isEmpty() && traf.any { it.type == "saiz" || it.type == "saio" })
                throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
            if (sencs.isEmpty()) return samples
            val senc = sencs.single()
            val ivSize = defaults?.ivSize ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
            if (senc.body + 8 > senc.end || bytes[senc.body].toInt() != 0 ||
                readU24(bytes, senc.body + 1) and 2.inv() != 0 || readU32(bytes, senc.body + 4) != samples.size.toLong())
                throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
            val subsamples = readU24(bytes, senc.body + 1) and 2 != 0
            var cursor = senc.body + 8
            for (sample in samples) {
                cursor = checkedAdvance(cursor, ivSize, senc.end)
                if (!subsamples) continue
                val headerEnd = checkedAdvance(cursor, 2, senc.end)
                val count = ((bytes[cursor].toInt() and 255) shl 8) or (bytes[cursor + 1].toInt() and 255)
                cursor = headerEnd
                if (count == 0) continue
                if (count != 1) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                val end = checkedAdvance(cursor, 6, senc.end)
                val clear = ((bytes[cursor].toInt() and 255) shl 8) or (bytes[cursor + 1].toInt() and 255)
                val encrypted = readU32(bytes, cursor + 2)
                if (clear != 0 || encrypted > sample.size || encrypted < sample.size - sample.size % 16)
                    throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                cursor = end
            }
            if (cursor != senc.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
            return samples
        }

        private fun scanFragment(
            bytes: ByteArray,
            sanitizeEncryption: Boolean,
            timing: AppleAlacTiming? = null,
            encryption: Map<Long, Map<Int, AppleTrackEncryption>> = emptyMap(),
            deviceMetadata: Boolean = true,
        ): List<AppleEncryptedSample> {
            val samples = ArrayList<AppleEncryptedSample>()
            val rename = ArrayList<Int>()
            var foundMoof = false
            var timedSamples = 0
            val topLevel = boxes(bytes)
            val mediaData = topLevel.filter { it.type == "mdat" }
            for (moof in topLevel.filter { it.type == "moof" }) {
                foundMoof = true
                val children = boxes(bytes, moof.body, moof.end)
                for (child in children) {
                    if (sanitizeEncryption && child.type == "pssh") rename += child.start
                    if (child.type != "traf") continue
                    val trafBoxes = boxes(bytes, child.body, child.end)
                    if (sanitizeEncryption) {
                        for (box in trafBoxes) {
                            if (box.type == "senc" || box.type == "saiz" || box.type == "saio" ||
                                (box.type == "sgpd" || box.type == "sbgp") && box.body + 8 <= box.end &&
                                (String(bytes, box.body + 4, 4, Charsets.ISO_8859_1) == "seig" || String(bytes, box.body + 4, 4, Charsets.ISO_8859_1) == "seam")) {
                                rename += box.start
                            }
                        }
                    }
                    val tfhd = trafBoxes.firstOrNull { it.type == "tfhd" }
                    if (tfhd == null && timing != null) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                    var trackId = -1L
                    var descriptionIndex = 0
                    var defaultSize: Long? = null
                    var defaultDuration: Long? = null
                    if (tfhd != null) {
                        if (tfhd.body + 8 > tfhd.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                        trackId = readU32(bytes, tfhd.body + 4)
                        val flags = readU24(bytes, tfhd.body + 1)
                        var cursor = tfhd.body + 8
                        if (flags and 1 != 0) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentOffset)
                        if (flags and 2 != 0) {
                            val end = checkedAdvance(cursor, 4, tfhd.end)
                            val description = readU32(bytes, cursor)
                            if (description !in 1..Int.MAX_VALUE.toLong()) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                            descriptionIndex = description.toInt(); cursor = end
                        }
                        if (flags and 8 != 0) {
                            if (cursor + 4 > tfhd.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                            defaultDuration = readU32(bytes, cursor)
                            cursor += 4
                        }
                        if (flags and 16 != 0) {
                            if (cursor + 4 > tfhd.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                            defaultSize = readU32(bytes, cursor)
                        }
                    }
                    val selectedTrack = timing != null && trackId == timing.trackId
                    var next = moof.start.toLong()
                    var relativeTicks: Long? = if (selectedTrack) 0L else null
                    val trackDefaultDuration = if (selectedTrack) {
                        defaultDuration ?: timing?.defaultSampleDuration?.takeIf { it > 0L }
                    } else null
                    val trafSamples = ArrayList<AppleEncryptedSample>()
                    for (box in trafBoxes) {
                        if (box.type != "trun") continue
                        if (box.body + 8 > box.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentHeader)
                        val flags = readU24(bytes, box.body + 1)
                        val count = readU32(bytes, box.body + 4)
                        if (count > bytes.size) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                        var cursor = box.body + 8
                        var pos = next
                        if (flags and 1 != 0) {
                            if (cursor + 4 > box.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentOffset)
                            pos = moof.start.toLong() + readU32(bytes, cursor).toInt().toLong()
                            cursor += 4
                        }
                        if (flags and 4 != 0) cursor = checkedAdvance(cursor, 4, box.end)
                        repeat(count.toInt()) {
                            val duration = if (flags and 0x100 != 0) {
                                if (cursor + 4 > box.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentTiming)
                                readU32(bytes, cursor).also { cursor += 4 }
                            } else trackDefaultDuration
                            val size = if (flags and 0x200 != 0) {
                                if (cursor + 4 > box.end) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                                readU32(bytes, cursor).also { cursor += 4 }
                            } else defaultSize ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                            if (flags and 0x400 != 0) cursor = checkedAdvance(cursor, 4, box.end)
                            if (flags and 0x800 != 0) cursor = checkedAdvance(cursor, 4, box.end)
                            if (cursor > box.end || size <= 0L || size > Int.MAX_VALUE || pos < 0L ||
                                pos > bytes.size.toLong() || size > bytes.size.toLong() - pos) {
                                throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                            }
                            val validDuration = duration?.takeIf { it > 0L }
                            trafSamples += AppleEncryptedSample(pos.toInt(), (pos + size).toInt(), relativeTicks ?: -1L, validDuration ?: -1L)
                            if (selectedTrack) {
                                timedSamples++
                                relativeTicks = if (relativeTicks != null && validDuration != null &&
                                    relativeTicks!! <= Long.MAX_VALUE - validDuration) relativeTicks!! + validDuration else null
                            }
                            pos += size
                        }
                        next = pos
                    }
                    if (timing == null || selectedTrack) {
                        val descriptions = encryption[trackId]
                        val defaults = descriptions?.get(descriptionIndex)
                        if (descriptions != null && defaults == null) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                        samples += if (!sanitizeEncryption) trafSamples
                            else if (deviceMetadata) sampleEncryption(bytes, trafBoxes, defaults, trafSamples)
                            else temariSamples(bytes, trafBoxes, defaults, trafSamples)
                    }
                }
            }
            rename.forEach { bytes[it + 4] = 'f'.code.toByte(); bytes[it + 5] = 'r'.code.toByte(); bytes[it + 6] = 'e'.code.toByte(); bytes[it + 7] = 'e'.code.toByte() }
            if (!foundMoof || timing != null && timedSamples == 0) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentTiming)
            val sorted = samples.sortedBy { it.start }
            var previous = 0
            for (sample in sorted) {
                if (sample.start < previous || sample.end > bytes.size ||
                    mediaData.none { sample.start >= it.body && sample.end <= it.end })
                    throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentSample)
                previous = sample.end
            }
            return sorted
        }

        private fun checkedAdvance(position: Int, amount: Int, end: Int): Int {
            if (position < 0 || amount < 0 || position > end - amount) throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.FragmentOffset)
            return position + amount
        }

        private fun findChild(bytes: ByteArray, box: Box, type: String) = boxes(bytes, box.body, box.end).firstOrNull { it.type == type }
        private fun readU24(bytes: ByteArray, at: Int) = ((bytes[at].toInt() and 0xff) shl 16) or ((bytes[at + 1].toInt() and 0xff) shl 8) or (bytes[at + 2].toInt() and 0xff)
        private fun readU32(bytes: ByteArray, at: Int) = ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        private fun readU64(bytes: ByteArray, at: Int) = ByteBuffer.wrap(bytes, at, 8).order(ByteOrder.BIG_ENDIAN).long

        private fun findAlacTrackData(init: ByteArray): Pair<ByteArray, AppleAlacTiming?>? {
            for (moov in boxes(init).filter { it.type == "moov" }) {
                val defaultDurations = HashMap<Long, Long>()
                findChild(init, moov, "mvex")?.let { mvex ->
                    for (trex in boxes(init, mvex.body, mvex.end).filter { it.type == "trex" }) {
                        if (trex.body + 16 > trex.end) continue
                        val id = readU32(init, trex.body + 4)
                        val duration = readU32(init, trex.body + 12)
                        if (id > 0L) defaultDurations[id] = duration.takeIf { it > 0L } ?: -1L
                    }
                }
                for (trak in boxes(init, moov.body, moov.end).filter { it.type == "trak" }) {
                    val tkhd = findChild(init, trak, "tkhd")
                    val mdia = findChild(init, trak, "mdia") ?: continue
                    val handler = findChild(init, mdia, "hdlr") ?: continue
                    if (handler.body + 12 > handler.end || readU32(init, handler.body + 8) != 0x736F756EL) continue
                    val mdhd = findChild(init, mdia, "mdhd")
                    val trackId = tkhd?.let { box ->
                        if (box.body + 4 > box.end) null else {
                            val version = init[box.body].toInt() and 0xff
                            val offset = box.body + if (version == 1) 20 else if (version == 0) 12 else return@let null
                            if (offset + 4 > box.end) null else readU32(init, offset)
                        }
                    }
                    val timescale = mdhd?.let { box ->
                        if (box.body + 4 > box.end) null else {
                            val version = init[box.body].toInt() and 0xff
                            val offset = box.body + if (version == 1) 20 else if (version == 0) 12 else return@let null
                            if (offset + 4 > box.end) null else readU32(init, offset).takeIf { it > 0L }
                        }
                    }
                    val stbl = findChild(init, mdia, "minf")?.let { findChild(init, it, "stbl") } ?: continue
                    val stsd = findChild(init, stbl, "stsd") ?: continue
                    for (entry in boxes(init, stsd.body + 8, stsd.end)) {
                        if (entry.type !in setOf("alac", "enca")) continue
                        val alac = boxes(init, entry.body + 28, entry.end).firstOrNull { it.type == "alac" } ?: continue
                        if (alac.end - alac.body != 28 || alac.body + 28 > alac.end) continue
                        val cookie = init.copyOfRange(alac.body + 4, alac.end)
                        val timing = if (trackId != null && trackId > 0L && timescale != null) {
                            AppleAlacTiming(trackId, timescale, defaultDurations[trackId] ?: -1L)
                        } else null
                        return cookie to timing
                    }
                }
            }
            return null
        }

        private fun parseAlacConfig(cookie: ByteArray): AppleAlacConfig? {
            if (cookie.size != 24 || cookie[4] != 0.toByte()) return null
            val maxBlock = readU32(cookie, 0).toInt()
            val bits = cookie[5].toInt() and 0xff
            val channels = cookie[9].toInt() and 0xff
            return AppleAlacConfig(channels, bits, maxBlock).takeIf { channels in 1..8 && bits in setOf(16, 20, 24, 32) && maxBlock in 1..65535 }
        }

        private fun repairAlacEnd(bytes: ByteArray, range: AppleEncryptedSample, config: AppleAlacConfig) {
            if (config.channels !in 1..2 || range.size < 3) return
            val packet = bytes.copyOfRange(range.start, range.end)
            val header = ((packet[0].toInt() and 0xff) shl 16) or ((packet[1].toInt() and 0xff) shl 8) or (packet[2].toInt() and 0xff)
            val element = header ushr 21
            if (!((element == 0 || element == 3) && config.channels == 1 || element == 1 && config.channels == 2) ||
                (header ushr 5 and 0xfff) != 0 || (header ushr 2 and 3) != 0 || (header ushr 1 and 1) != 1) return
            val partial = header ushr 4 and 1 != 0
            if (partial && packet.size < 7) return
            val samplesLong = if (partial) {
                val upper = ((packet[2].toLong() and 0xff) shl 24) or ((packet[3].toLong() and 0xff) shl 16) or
                    ((packet[4].toLong() and 0xff) shl 8) or (packet[5].toLong() and 0xff)
                ((upper shl 7) or ((packet[6].toLong() and 0xff) ushr 1))
            } else config.maxBlock.toLong()
            if (samplesLong !in 1L..config.maxBlock.toLong()) return
            val samples = samplesLong.toInt()
            val endBit = 23L + (if (partial) 32 else 0) + samples.toLong() * config.channels * config.bits
            val totalBits = packet.size.toLong() * 8
            if (totalBits - endBit !in 0..10 || endBit + 3 > totalBits) return
            var alreadyEnd = true
            for (bit in endBit until endBit + 3) if (packet[(bit / 8).toInt()].toInt() and (0x80 ushr (bit % 8).toInt()) == 0) alreadyEnd = false
            if (alreadyEnd) return
            for (bit in endBit until endBit + 3) packet[(bit / 8).toInt()] = (packet[(bit / 8).toInt()].toInt() or (0x80 ushr (bit % 8).toInt())).toByte()
            for (bit in endBit + 3 until totalBits) packet[(bit / 8).toInt()] = (packet[(bit / 8).toInt()].toInt() and (0x80 ushr (bit % 8).toInt()).inv()).toByte()
            packet.copyInto(bytes, range.start)
        }

        internal fun appleWidevinePssh(uri: String): ByteArray? {
            val comma = uri.indexOf(',')
            if (!uri.startsWith("data:") || comma < 0) return null
            val encoded = uri.substring(comma + 1)
            val raw = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
                ?: runCatching { Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP) }.getOrNull()
                ?: return null
            val systemId = byteArrayOf(0xed.toByte(), 0xef.toByte(), 0x8b.toByte(), 0xa9.toByte(), 0x79, 0xd6.toByte(), 0x4a, 0xce.toByte(), 0xa3.toByte(), 0xc8.toByte(), 0x27, 0xdc.toByte(), 0xd5.toByte(), 0x1d, 0x21, 0xed.toByte())
            if (raw.size >= 32 && readU32(raw, 0) == raw.size.toLong() && String(raw, 4, 4, Charsets.US_ASCII) == "pssh" &&
                raw.copyOfRange(12, 28).contentEquals(systemId)) return raw
            val kid = when {
                raw.size == 16 -> raw
                raw.size == 36 && raw[8] == '-'.code.toByte() -> raw.toString(Charsets.US_ASCII).replace("-", "").chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray().takeIf { it.size == 16 }
                else -> null
            } ?: return null
            val size = 4 + 4 + 4 + 16 + 4 + 16 + 4
            return ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN).putInt(size).put("pssh".toByteArray(Charsets.US_ASCII))
                .putInt(0x01000000).put(systemId).putInt(1).put(kid).putInt(0).array()
        }
    }
}


/** ALAC JNI bridge; decoder initialization failures never change the selected rendition. */
internal object AlacDecoder {
    private val available: Boolean = try {
        System.loadLibrary("fantastic_alac")
        true
    } catch (error: UnsatisfiedLinkError) {
        Log.e("FantasticPlayback", "ALAC native library unavailable", error)
        false
    }

    external fun open(cookie: ByteArray): Long
    /**
     * Writes PCM at offset zero into a cleared direct buffer with capacity
     * maxBlock * channels * (2 bytes for 16-bit, otherwise 4). Returns decoded frames;
     * the caller sets the byte limit and seek-trimmed position before submitting to the sink.
     */
    external fun decodeInto(handle: Long, packet: ByteArray, output: ByteBuffer): Int
    external fun close(handle: Long)
    external fun channels(handle: Long): Int
    external fun sampleRate(handle: Long): Int
    external fun bits(handle: Long): Int
    fun openSafe(cookie: ByteArray): Long = if (available) runCatching { open(cookie) }.getOrDefault(0L) else 0L
    fun decodeIntoSafe(handle: Long, packet: ByteArray, output: ByteBuffer): Int =
        if (available) runCatching { decodeInto(handle, packet, output) }.getOrDefault(0) else 0
    fun closeSafe(handle: Long) { if (available && handle != 0L) runCatching { close(handle) } }
}
