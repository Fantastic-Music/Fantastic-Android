package io.github.kid141252010.fantastic.playback

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.SimpleCache
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.PlaybackCacheLimit
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.SourceStatus
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.BackendText
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class PlaybackRendition(
    val track: Track,
    val occurrence: Int,
    val requestedQuality: String,
    val actualQuality: String,
    val durationMs: Long,
    val requestId: String?,
    val appleGroup: String? = null,
    val appleCodecs: String? = null,
    val appleProfile: ApplePlaybackProfile? = null,
    val appleMode: String? = null,
    val resolvedApple: AppleResolvedSource? = null,
    val appleReplayOnly: Boolean = false,
    val key: PlaybackCacheKey,
)

@Serializable
internal data class PlaybackCacheKey(
    val server: String,
    val storefront: String,
    val source: Source,
    val trackId: String,
    val appleAccountKey: String? = null,
    val nativeAccountKey: String? = null,
    val nativeRoute: String? = null,
) {
    companion object {
        fun from(server: String, storefront: String, source: Source, id: String): PlaybackCacheKey? {
            val base = SourceStatus.normalizeBaseUrl(server) ?: return null
            if (!source.validSongId(id)) return null
            val region = if (source == Source.Apple) {
                storefront.lowercase().takeIf { it.length == 2 && it.all { c -> c in 'a'..'z' } } ?: return null
            } else ""
            return PlaybackCacheKey(base, region, source, id)
        }

        fun device(accountKey: String, storefront: String, id: String): PlaybackCacheKey? {
            if (!Regex("[0-9a-f]{64}").matches(accountKey) || !Source.Apple.validSongId(id)) return null
            val region = storefront.lowercase().takeIf { it.length == 2 && it.all { c -> c in 'a'..'z' } } ?: return null
            return PlaybackCacheKey("", region, Source.Apple, id, accountKey)
        }
    }
}

@Serializable
internal data class PlaybackCacheEntry(
    val key: PlaybackCacheKey,
    val fileId: String,
    val sizeBytes: Long,
    val lastUsed: Long,
    val durationMs: Long,
    val mime: String,
    val sampleRate: Int?,
    val requestedQuality: String,
    val actualQuality: String,
    val appleGroup: String? = null,
    val appleMode: String? = null,
    val appleNetwork: String? = null,
    val appleSpatial: String? = null,
    val appleExplicitQuality: String? = null,
    val appleProfileQuality: String? = null,
    val nativeFingerprint: String? = null,
)

internal val PlaybackCacheEntry.isCompleteAppleAlac: Boolean
    get() = key.source == Source.Apple && actualQuality == "alac" && appleMode == "alac" &&
        appleGroup?.contains("alac", true) == true

internal val PlaybackCacheEntry.isCompleteAppleAudio: Boolean
    get() = key.source == Source.Apple && (isCompleteAppleAlac || appleMode == "mse")

internal class PlaybackCacheLease(val file: File, private val release: () -> Unit) : AutoCloseable {
    private val closed = AtomicBoolean()
    override fun close() { if (closed.compareAndSet(false, true)) release() }
}
internal enum class AppleSegmentRangeMode { Verified, Serial }

/** Response identity stays in memory and is never written beside compressed media bytes. */
internal data class AppleSegmentRangeIdentity(
    val mode: AppleSegmentRangeMode,
    val total: Long = 0L,
    val strongEtag: String? = null,
    val finalResource: String? = null,
)

internal data class AppleSegmentRequestIdentity(
    val start: Long,
    val end: Long,
    val keyKind: KeyKind?,
    val keyUri: String?,
)

internal data class AppleSegmentNamespace(
    val id: String,
    val key: PlaybackCacheKey,
    val adamId: String,
    val groupId: String,
    val codecs: String,
    val sampleRate: Int,
    val bitDepth: Int,
    val resourceUrl: String,
    val segments: List<AppleSegmentRequestIdentity>,
)

internal class AppleSegmentCache internal constructor(
    private val owner: PlaybackCache,
    internal val namespace: AppleSegmentNamespace,
    internal val track: AppleResolvedTrack,
) {
    @Volatile private var rangeIdentity: AppleSegmentRangeIdentity? = null
    @Volatile private var invalid = false
    @Volatile private var playbackAttached = true

    internal fun publishRangeIdentity(value: AppleSegmentRangeIdentity) {
        if (invalid) return
        val previous = rangeIdentity
        if (previous != null && previous != value) {
            invalidate()
            return
        }
        rangeIdentity = value
    }

    internal fun currentRangeIdentity(): AppleSegmentRangeIdentity? = rangeIdentity
    internal fun isHealthy(): Boolean = !invalid && rangeIdentity != null
    internal fun isInvalid(): Boolean = invalid
    internal fun isPlaybackAttached(): Boolean = playbackAttached
    internal fun detachPlaybackState() { playbackAttached = false }
    internal fun markInvalid() { invalid = true }

    suspend fun read(index: Int): ByteArray? = owner.readAppleSegment(this, index)
    fun enqueueWrite(index: Int, bytes: ByteArray, priority: AppleSegmentPriority) =
        owner.enqueueAppleSegment(this, index, bytes, priority)
    fun touchPlayback(index: Int) = owner.touchAppleSegment(this, index)
    fun detachPlayback() = owner.detachAppleSegments(this)
    fun invalidate() = owner.invalidateAppleSegments(this)
}


/** One current rendition per song. Retired files still count until deletion succeeds. */
@OptIn(UnstableApi::class)
internal class PlaybackCache(context: Context, private val prefs: Prefs, private val transfer: AudioFileTransfer) {
    private class Record(var entry: PlaybackCacheEntry, var readers: Int = 0, var available: Boolean = true, var invalid: Boolean = false)
    private class Work(val rendition: PlaybackRendition, var lastUsed: Long)
    private data class SegmentKey(val namespace: String, val index: Int)
    private class SegmentWrite(val cache: AppleSegmentCache, val index: Int, val bytes: ByteArray,
        val priority: AppleSegmentPriority, val queuedAt: Long)
    private class SegmentRecord(
        val key: SegmentKey,
        val fileId: String,
        val expectedBytes: Int,
        var accountedBytes: Long,
        val crc32: Long,
        val identity: AppleSegmentRangeIdentity,
        var readers: Int = 0,
        var available: Boolean = true,
        var foreground: Boolean,
        var lastUsed: Long,
    )

    private val directory = File(context.cacheDir, "playback-audio")
    private val index = AtomicFile(File(directory, "index-v1.json"))
    private val legacyDirectory = File(context.cacheDir, "streaming-audio")
    private val appleSegmentDirectory = File(directory, "apple-segments")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val byKey = mutableMapOf<PlaybackCacheKey, Record>()
    private val byId = mutableMapOf<String, Record>()
    private val orphans = mutableMapOf<File, Long>()
    private val appleSegmentsByKey = mutableMapOf<SegmentKey, SegmentRecord>()
    private val appleSegmentsById = mutableMapOf<String, SegmentRecord>()
    private val segmentWrites = Channel<SegmentWrite>(4)
    private var pendingWriteBytes = 0L
    private val nativeByKey = mutableMapOf<PlaybackCacheKey, NativeCacheRecord>()
    private val nativeById = mutableMapOf<String, NativeCacheRecord>()
    private var nativeReserved = 0L
    private var appleReserved = 0L
    private var occupied = 0L
    private var segmentReserved = 0L
    private var serial = 0L
    private var lastMark: Pair<PlaybackCacheKey, Long>? = null
    private val pending = linkedMapOf<PlaybackCacheKey, Work>()
    private var active: Pair<Work, Job>? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val writes = Mutex()
    private var pinned: String? = null
    private var dirty = false
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val maintenance = CoroutineScope(SupervisorJob() + io)
    private val repair = Channel<Unit>(Channel.CONFLATED)
    private val mutableRevision = MutableStateFlow(0L)
    internal val revision: StateFlow<Long> = mutableRevision.asStateFlow()
    private val startup: Job

    init {
        // MediaSession construction and restore are synchronous. Only metadata is loaded here.
        loadIndex()
        startup = maintenance.launch {
            synchronized(lock) {
                for (record in byKey.values.toList()) {
                    if (!hasExpectedLength(record.entry)) retire(record)
                }
                directory.listFiles()?.forEach { file ->
                    if (file.extension == "part" || file.extension == "audio" && file.nameWithoutExtension !in byId) {
                        if (!delete(file)) rememberOrphan(file)
                    }
                }
                appleSegmentDirectory.listFiles()?.forEach { file ->
                    if (!delete(file)) rememberOrphan(file)
                }
                if (appleSegmentDirectory.exists() && !appleSegmentDirectory.delete() && appleSegmentDirectory.listFiles().isNullOrEmpty()) {
                    rememberOrphan(appleSegmentDirectory)
                }
                maintain()
            }
            if (legacyDirectory.exists()) {
                val database = StandaloneDatabaseProvider(context.applicationContext)
                try { SimpleCache.delete(legacyDirectory, database) }
                catch (error: Exception) { Log.w(TAG, "无法清理旧播放流缓存", error) }
                finally { database.close() }
            }
        }
        maintenance.launch {
            startup.join()
            for (signal in repair) synchronized(lock) { maintain() }
        }
        maintenance.launch {
            startup.join()
            for (write in segmentWrites) {
                val started = SystemClock.elapsedRealtime()
                try {
                    if (started > write.queuedAt) PlaybackDebugDiagnostics.timing("apple-disk-wait", started - write.queuedAt, write.index)
                    writeAppleSegment(write.cache, write.index, write.bytes, write.priority)
                } finally {
                    synchronized(segmentWrites) { pendingWriteBytes -= write.bytes.size }
                    PlaybackDebugDiagnostics.timing("apple-disk", SystemClock.elapsedRealtime() - started,
                        write.index, write.bytes.size.toLong())
                }
            }
        }
    }

    fun find(key: PlaybackCacheKey, requestedQuality: String, appleProfile: ApplePlaybackProfile? = null): PlaybackCacheEntry? =
        synchronized(lock) {
            val record = byKey[key] ?: return@synchronized null
            val entry = record.entry
            val matches = if (key.source == Source.Apple) {
                val profile = appleProfile ?: return@synchronized null
                val explicit = requestedQuality.takeIf { it != profile.quality }
                entry.requestedQuality == requestedQuality && entry.appleNetwork == profile.network &&
                    entry.appleSpatial == profile.spatial && entry.appleExplicitQuality == explicit &&
                    entry.appleProfileQuality == profile.quality
            } else entry.requestedQuality == requestedQuality || entry.actualQuality == requestedQuality
            if (!matches) return@synchronized null
            if (hasExpectedLength(entry)) entry else {
                retire(record)
                repair.trySend(Unit)
                null
            }
        }

    fun appleNetwork(key: PlaybackCacheKey): String? = synchronized(lock) { byKey[key]?.entry?.appleNetwork }

    suspend fun openNative(identity: NativeCacheIdentity): NativeCacheFile? {
        startup.join()
        return withContext(Dispatchers.IO) {
            synchronized(lock) {
                if (!validNativeIdentity(identity)) return@synchronized null
                nativeByKey[identity.key]?.let { current ->
                    if (current.available && sameNative(current.identity, identity)) {
                        current.lastUsed = nextSegmentUse()
                        byId[current.fileId]?.let {
                            it.entry = it.entry.copy(lastUsed = current.lastUsed)
                            dirty = true
                            repair.trySend(Unit)
                        }
                        return@synchronized NativeCacheFile(this@PlaybackCache, current)
                    }
                    retireNativeLocked(current)
                }
                val complete = byKey[identity.key]?.takeIf {
                    it.available && !it.invalid && it.entry.actualQuality == identity.actualQuality &&
                        it.entry.nativeFingerprint == identity.fingerprint && it.entry.sizeBytes == identity.sizeBytes
                }
                if (complete != null && hasExpectedLength(complete.entry)) {
                    val record = nativeById[complete.entry.fileId] ?: NativeCacheRecord(identity,
                        complete.entry.fileId, file(complete.entry.fileId), true, nextSegmentUse()).also {
                        it.commit(0L, identity.sizeBytes)
                        nativeById[it.fileId] = it
                    }
                    record.lastUsed = nextSegmentUse()
                    complete.entry = complete.entry.copy(lastUsed = record.lastUsed)
                    dirty = true
                    repair.trySend(Unit)
                    nativeByKey[identity.key] = record
                    return@synchronized NativeCacheFile(this@PlaybackCache, record)
                }
                try {
                    if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                        logNative("directory")
                        return@synchronized null
                    }
                    val bytes = identity.sizeBytes
                    if (nativeReserved > Long.MAX_VALUE - bytes ||
                        !trimStorageLocked(prefs.playbackCacheLimit.bytes, segmentReserved,
                            nativeReserved + bytes, bytes, AppleSegmentPriority.Playback)) {
                        logNative("capacity")
                        return@synchronized null
                    }
                    val id = UUID.randomUUID().toString()
                    val part = File(directory, "$id.part")
                    // Sparse capacity is charged before any payload bytes are accepted.
                    if (!part.createNewFile()) {
                        logNative("create")
                        return@synchronized null
                    }
                    val record = NativeCacheRecord(identity, id, part, false, nextSegmentUse())
                    nativeReserved += bytes
                    nativeById[id] = record
                    nativeByKey[identity.key] = record
                    var initialized = false
                    try {
                        RandomAccessFile(part, "rw").use { it.setLength(bytes) }
                        initialized = true
                    } finally {
                        if (!initialized) {
                            retireNativeLocked(record)
                            repair.trySend(Unit)
                        }
                    }
                    NativeCacheFile(this@PlaybackCache, record)
                } catch (_: IOException) {
                    logNative("io")
                    null
                } catch (_: SecurityException) {
                    logNative("io")
                    null
                }
            }
        }
    }

    internal fun nativeAvailable(handle: NativeCacheFile, position: Long, maximum: Int): Int = synchronized(lock) {
        if (handle.closed) 0 else handle.record.available(position, maximum)
    }

    internal fun nativeMissing(handle: NativeCacheFile, position: Long, maximum: Int): Int = synchronized(lock) {
        if (handle.closed) 0 else handle.record.missing(position, maximum)
    }

    internal suspend fun readNative(handle: NativeCacheFile, position: Long, length: Int): ByteArray? {
        if (length <= 0) return null
        return nativeOperation<ByteArray?>(handle, null) { record ->
            val present = synchronized(lock) { record.available(position, length) == length }
            if (!present) return@nativeOperation null
            val bytes = ByteArray(length)
            RandomAccessFile(record.file, "r").use { input ->
                input.seek(position)
                input.readFully(bytes)
            }
            synchronized(lock) {
                if (!handle.closed && record.available) bytes else null
            }
        }
    }

    internal suspend fun writeNative(handle: NativeCacheFile, position: Long, bytes: ByteArray): Boolean {
        val size = handle.sizeBytes
        if (bytes.isEmpty() || position < 0L || position >= size || bytes.size.toLong() > size - position) return false
        return nativeOperation(handle, false) { record ->
            if (record.completed) return@nativeOperation true
            val end = position + bytes.size
            RandomAccessFile(record.file, "rw").use { output ->
                var cursor = position
                while (cursor < end) {
                    currentCoroutineContext().ensureActive()
                    val present = synchronized(lock) { record.available(cursor, minOf(end - cursor, Int.MAX_VALUE.toLong()).toInt()) }
                    if (present > 0) {
                        cursor += present
                    } else {
                        val count = synchronized(lock) { record.missing(cursor, (end - cursor).toInt()) }
                        if (count == 0) return@nativeOperation false
                        output.seek(cursor)
                        output.write(bytes, (cursor - position).toInt(), count)
                        cursor += count
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                if (handle.closed || !record.available) false else {
                    record.commit(position, end)
                    record.lastUsed = nextSegmentUse()
                    true
                }
            }
        }
    }

    internal suspend fun finishNative(handle: NativeCacheFile): Boolean = nativeOperation(handle, false) { native ->
        if (native.completed) return@nativeOperation true
        if (!synchronized(lock) { native.full() }) return@nativeOperation false
        val identity = native.identity
        val info = try {
            transfer.verifyAudio(native.file, identity.durationMs, true, identity.actualQuality)
        } catch (_: IllegalArgumentException) {
            throw IOException("native-validation")
        } catch (_: IllegalStateException) {
            throw IOException("native-validation")
        }
        if (info.sizeBytes != identity.sizeBytes) throw IOException("native-length")
        RandomAccessFile(native.file, "rw").use { it.fd.sync() }
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            if (handle.closed || !native.available || nativeByKey[identity.key] !== native) return@synchronized false
            val saved = PlaybackCacheEntry(identity.key, native.fileId, identity.sizeBytes, nextSegmentUse(),
                info.durationMs ?: 0L, info.mime.orEmpty(), info.sampleRate, identity.requestedQuality,
                identity.actualQuality, nativeFingerprint = identity.fingerprint)
            if (!valid(saved)) throw IOException("native-validation")
            val completed = file(native.fileId)
            Files.move(native.file.toPath(), completed.toPath(), StandardCopyOption.ATOMIC_MOVE)
            native.file = completed
            persist(saved)
            byKey[identity.key]?.let(::retireQuietly)
            val record = Record(saved)
            byKey[identity.key] = record
            byId[native.fileId] = record
            native.completed = true
            native.lastUsed = saved.lastUsed
            nativeReserved -= identity.sizeBytes
            occupied = addOccupied(occupied, identity.sizeBytes)
            changed()
            true
        }
    }

    private suspend fun <T> nativeOperation(handle: NativeCacheFile, miss: T, operation: suspend (NativeCacheRecord) -> T): T {
        val record = synchronized(lock) {
            handle.record.takeIf { !handle.closed && it.available }?.also { it.users++ }
        } ?: return miss
        try {
            return withContext(Dispatchers.IO) {
                record.operations.withLock {
                    if (synchronized(lock) { handle.closed || !record.available }) return@withLock miss
                    if (record.completed && (!record.file.isFile || record.file.length() != record.identity.sizeBytes)) {
                        throw IOException("native-length")
                    }
                    val result = operation(record)
                    synchronized(lock) {
                        if (record.available) {
                            record.lastUsed = nextSegmentUse()
                            byId[record.fileId]?.let {
                                it.entry = it.entry.copy(lastUsed = record.lastUsed)
                                dirty = true
                            }
                        }
                    }
                    result
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            synchronized(lock) { retireNativeLocked(record) }
            logNative("io")
            return miss
        } catch (_: SecurityException) {
            synchronized(lock) { retireNativeLocked(record) }
            logNative("io")
            return miss
        } finally {
            synchronized(lock) {
                record.users--
                repair.trySend(Unit)
            }
        }
    }

    internal fun activateNative(handle: NativeCacheFile, active: Boolean) = synchronized(lock) {
        if (handle.closed || handle.active == active) return@synchronized
        handle.active = active
        if (active) handle.record.activeLeases++ else handle.record.activeLeases--
        if (!active) repair.trySend(Unit)
    }

    internal fun closeNative(handle: NativeCacheFile) = synchronized(lock) {
        if (handle.closed) return@synchronized
        handle.closed = true
        if (handle.active) {
            handle.active = false
            handle.record.activeLeases--
        }
        repair.trySend(Unit)
    }

    internal fun invalidateNative(handle: NativeCacheFile) = synchronized(lock) {
        if (!handle.closed) retireNativeLocked(handle.record)
        repair.trySend(Unit)
    }

    private fun retireNativeLocked(record: NativeCacheRecord) {
        record.available = false
        nativeByKey.remove(record.identity.key, record)
        if (record.completed) byId[record.fileId]?.let(::retire)
    }

    private fun deleteNativeLocked(record: NativeCacheRecord): Boolean {
        if (record.users > 0 || record.activeLeases > 0) return false
        if (record.completed) {
            val full = byId[record.fileId] ?: return false
            if (protected(full) || !delete(record.file)) return false
            retire(full)
            forget(full)
        } else {
            if (!delete(record.file)) return false
            nativeReserved = (nativeReserved - record.identity.sizeBytes).coerceAtLeast(0L)
            nativeById.remove(record.fileId, record)
            nativeByKey.remove(record.identity.key, record)
            record.available = false
        }
        return true
    }

    private fun sameNative(a: NativeCacheIdentity, b: NativeCacheIdentity) = a.key == b.key &&
        a.actualQuality == b.actualQuality && a.sizeBytes == b.sizeBytes && a.fingerprint == b.fingerprint

    private fun validNativeIdentity(identity: NativeCacheIdentity): Boolean = identity.key.source in NATIVE_SOURCES &&
        validKey(identity.key) && identity.sizeBytes in 1L..PlaybackCacheLimit.Gb5.bytes &&
        NATIVE_HASH.matches(identity.fingerprint) && identity.key.source.qualities.any { it.id == identity.actualQuality } &&
        identity.key.source.qualities.any { it.id == identity.requestedQuality } && identity.durationMs >= 0L

    private fun validKey(key: PlaybackCacheKey): Boolean {
        if (key.nativeAccountKey != null && key.nativeRoute == "provider") {
            return key.source in NATIVE_SOURCES && key.appleAccountKey == null &&
                key.server.isEmpty() && key.storefront.isEmpty() && key.source.validSongId(key.trackId) &&
                NATIVE_HASH.matches(key.nativeAccountKey)
        }
        val expected = if (key.appleAccountKey != null) {
            if (key.source != Source.Apple || key.server.isNotEmpty()) return false
            PlaybackCacheKey.device(key.appleAccountKey, key.storefront, key.trackId)
        } else PlaybackCacheKey.from(key.server, key.storefront, key.source, key.trackId)
        if (key.nativeAccountKey == null) return key.nativeRoute == null && expected == key
        if (key.source !in NATIVE_SOURCES || !NATIVE_HASH.matches(key.nativeAccountKey) ||
            key.nativeRoute !in setOf("provider", "fantastic")) return false
        return expected?.copy(nativeAccountKey = key.nativeAccountKey, nativeRoute = key.nativeRoute) == key
    }

    private fun logNative(reason: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, "native-file-cache reason=$reason")
    }

    private fun trimStorageLocked(limit: Long, segmentTarget: Long, nativeTarget: Long,
        diskNeeded: Long, priority: AppleSegmentPriority, appleTarget: Long = appleReserved): Boolean {
        val extraNative = nativeTarget - nativeReserved
        fun fits() = withinLimit(limit, segmentTarget, nativeReserved + extraNative, appleTarget) &&
            (diskNeeded <= 0L || diskNeeded <= directory.usableSpace)
        if (fits()) return true
        data class Candidate(val used: Long, val id: String, val foreground: Boolean, val remove: () -> Unit)
        val candidates = ArrayList<Candidate>()
        byKey.values.filterNot(::protected).forEach { record ->
            candidates += Candidate(record.entry.lastUsed, record.entry.fileId, false) {
                if (delete(file(record.entry.fileId))) {
                    retire(record)
                    forget(record)
                }
            }
        }
        appleSegmentsById.values.filter { it.available && it.readers == 0 &&
            (priority == AppleSegmentPriority.Playback || !it.foreground) }.forEach { record ->
            candidates += Candidate(record.lastUsed, record.fileId, record.foreground) { deleteAppleSegmentRecordLocked(record) }
        }
        nativeById.values.filter { !it.completed && it.users == 0 && it.activeLeases == 0 }.forEach { record ->
            candidates += Candidate(record.lastUsed, record.fileId, false) { deleteNativeLocked(record) }
        }
        candidates.sortWith(compareBy<Candidate> { it.foreground }.thenBy { it.used }.thenBy { it.id })
        for (candidate in candidates) {
            candidate.remove()
            if (fits()) return true
        }
        return fits()
    }

    fun openAppleSegments(key: PlaybackCacheKey, track: AppleResolvedTrack): AppleSegmentCache {
        require(key.source == Source.Apple && key.trackId == track.media.adamId)
        require(track.media.resourceUrl != null && track.media.sourceText != null)
        val namespace = AppleSegmentNamespace(
            id = UUID.randomUUID().toString(),
            key = key,
            adamId = track.media.adamId,
            groupId = track.variant.groupId,
            codecs = track.variant.codecs,
            sampleRate = track.variant.sampleRate,
            bitDepth = track.variant.bitDepth,
            resourceUrl = checkNotNull(track.media.resourceUrl).toString(),
            segments = track.media.segments.map { segment ->
                AppleSegmentRequestIdentity(segment.range.start, segment.range.end, segment.keyKind, segment.keyUri)
            },
        )
        return AppleSegmentCache(this, namespace, track)
    }

    private class SegmentCacheException(val safeReason: String) : IOException()

    suspend fun readAppleSegment(cache: AppleSegmentCache, index: Int): ByteArray? {
        startup.join()
        val key = SegmentKey(cache.namespace.id, index)
        val record = synchronized(lock) {
            val current = appleSegmentsByKey[key]
            val identity = cache.currentRangeIdentity()
            if (cache.isInvalid() || !cache.isHealthy() || current == null || !current.available || current.identity != identity) {
                current?.let(::retireAppleSegmentLocked)
                repair.trySend(Unit)
                null
            } else {
                current.readers++
                current.lastUsed = nextSegmentUse()
                current
            }
        }
        if (record == null) {
            logAppleSegment(cache, index, "miss", 0, "absent")
            return null
        }

        var failure: String? = null
        val bytes = try {
            withContext(Dispatchers.IO) {
                val source = segmentFile(record.fileId)
                if (!source.isFile || source.length() != record.expectedBytes.toLong()) {
                    throw SegmentCacheException("length")
                }
                val result = ByteArray(record.expectedBytes)
                FileInputStream(source).use { input ->
                    var offset = 0
                    while (offset < result.size) {
                        val count = input.read(result, offset, result.size - offset)
                        if (count <= 0) throw SegmentCacheException("short")
                        offset += count
                    }
                    if (input.read() != -1) throw SegmentCacheException("length")
                }
                val crc = CRC32().apply { update(result) }.value
                if (crc != record.crc32) throw SegmentCacheException("crc")
                result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SegmentCacheException) {
            failure = error.safeReason
            null
        } catch (error: IOException) {
            failure = "io"
            null
        } finally {
            synchronized(lock) {
                record.readers--
                if (failure != null || cache.isInvalid() || cache.currentRangeIdentity() != record.identity) {
                    retireAppleSegmentLocked(record)
                    failure = failure ?: "identity"
                }
                reconcileAppleSegmentBytes(record)
                if (record.readers == 0 && !record.available) deleteAppleSegmentRecordLocked(record)
                if (record.readers == 0 && !withinLimit(prefs.playbackCacheLimit.bytes, segmentReserved)) {
                    repair.trySend(Unit)
                }
            }
        }
        if (bytes == null) {
            logAppleSegment(cache, index, "invalid", record.expectedBytes, failure ?: "read")
            return null
        }
        if (cache.isInvalid() || cache.currentRangeIdentity() != record.identity) {
            synchronized(lock) {
                retireAppleSegmentLocked(record)
                reconcileAppleSegmentBytes(record)
                if (record.readers == 0) deleteAppleSegmentRecordLocked(record)
            }
            logAppleSegment(cache, index, "invalid", bytes.size, "identity")
            return null
        }
        logAppleSegment(cache, index, "hit", bytes.size)
        return bytes
    }

    // The same immutable fragment is retained by the replay LRU. Bound even a stalled writer,
    // without taking the cache lock that serializes filesystem metadata operations.
    fun enqueueAppleSegment(cache: AppleSegmentCache, index: Int, bytes: ByteArray, priority: AppleSegmentPriority) {
        if (!cache.isHealthy()) return
        synchronized(segmentWrites) {
            if (pendingWriteBytes + bytes.size <= 16L * 1024 * 1024 &&
                segmentWrites.trySend(SegmentWrite(cache, index, bytes, priority, SystemClock.elapsedRealtime())).isSuccess) {
                pendingWriteBytes += bytes.size
                return
            }
        }
        logAppleSegment(cache, index, "skip", bytes.size, "queue-full")
    }

    private suspend fun writeAppleSegment(cache: AppleSegmentCache, index: Int, bytes: ByteArray, priority: AppleSegmentPriority) {
        val descriptor = cache.namespace.segments.getOrNull(index)
        val identity = cache.currentRangeIdentity()
        if (descriptor == null || descriptor.end < descriptor.start ||
            bytes.size.toLong() != descriptor.end - descriptor.start + 1L || cache.isInvalid() || identity == null) {
            logAppleSegment(cache, index, "skip", bytes.size, "identity")
            return
        }
        if (bytes.isEmpty() || bytes.size.toLong() > prefs.playbackCacheLimit.bytes) {
            logAppleSegment(cache, index, "skip", bytes.size, "size")
            return
        }
        val directoryReady = withContext(Dispatchers.IO) {
            try {
                (directory.isDirectory || directory.mkdirs() || directory.isDirectory) &&
                    (appleSegmentDirectory.isDirectory || appleSegmentDirectory.mkdirs() || appleSegmentDirectory.isDirectory)
            } catch (_: SecurityException) {
                false
            }
        }
        if (!directoryReady) {
            logAppleSegment(cache, index, "skip", bytes.size, "io")
            return
        }
        val key = SegmentKey(cache.namespace.id, index)
        val reservation = synchronized(lock) {
            if (cache.isInvalid() || cache.currentRangeIdentity() != identity || appleSegmentsByKey[key]?.available == true) {
                "present"
            } else reserveAppleSegmentLocked(bytes.size.toLong(), priority)
        }
        if (reservation != null) {
            logAppleSegment(cache, index, "skip", bytes.size, reservation)
            return
        }

        val id = UUID.randomUUID().toString()
        val partial = segmentPart(id)
        val completed = segmentFile(id)
        val job = currentCoroutineContext()[Job]!!
        var published = false
        var reservedHere = true
        try {
            withContext(Dispatchers.IO) {
                job.ensureActive()
                FileOutputStream(partial).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
                val checksum = CRC32().apply { update(bytes) }.value
                job.ensureActive()
                synchronized(lock) {
                    if (cache.isInvalid() || cache.currentRangeIdentity() != identity ||
                        appleSegmentsByKey[key]?.available == true) throw IOException("segment-identity")
                    Files.move(partial.toPath(), completed.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    val record = SegmentRecord(key, id, bytes.size, bytes.size.toLong(),
                        checksum, identity,
                        foreground = priority == AppleSegmentPriority.Playback && cache.isPlaybackAttached(), lastUsed = nextSegmentUse())
                    appleSegmentsByKey[key] = record
                    appleSegmentsById[id] = record
                    segmentReserved -= bytes.size.toLong()
                    occupied = addOccupied(occupied, bytes.size.toLong())
                    reservedHere = false
                    published = true
                }
            }
            logAppleSegment(cache, index, "write", bytes.size)
        } catch (cancelled: CancellationException) {
        } catch (error: SecurityException) {
            logAppleSegment(cache, index, "skip", bytes.size, "access")
        } catch (error: IOException) {
        } catch (error: IOException) {
            logAppleSegment(cache, index, "skip", bytes.size,
                if (error.message == "segment-identity") "identity" else "io")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                synchronized(lock) {
                    if (reservedHere) segmentReserved -= bytes.size.toLong()
                    if (!delete(partial)) rememberOrphan(partial)
                    if (!published && !delete(completed)) rememberOrphan(completed)
                    maintain()
                }
            }
        }
    }

    fun touchAppleSegment(cache: AppleSegmentCache, index: Int) = synchronized(lock) {
        if (cache.isInvalid() || !cache.isPlaybackAttached()) return@synchronized
        appleSegmentsByKey[SegmentKey(cache.namespace.id, index)]?.takeIf { it.available }?.let {
            it.foreground = true
            it.lastUsed = nextSegmentUse()
        }
    }

    fun detachAppleSegments(cache: AppleSegmentCache) = synchronized(lock) {
        cache.detachPlaybackState()
        appleSegmentsById.values.filter { it.key.namespace == cache.namespace.id }.forEach { it.foreground = false }
    }

    fun invalidateAppleSegments(cache: AppleSegmentCache) = synchronized(lock) {
        cache.markInvalid()
        appleSegmentsById.values.filter { it.key.namespace == cache.namespace.id }.forEach(::retireAppleSegmentLocked)
        repair.trySend(Unit)
    }


    private fun segmentFile(id: String) = File(appleSegmentDirectory, "$id.segment")
    private fun segmentPart(id: String) = File(appleSegmentDirectory, "$id.part")

    private fun logAppleSegment(cache: AppleSegmentCache, index: Int, event: String, bytes: Int, reason: String? = null) {
        if (!BuildConfig.DEBUG) return
        Log.d(TAG, "apple-segment-cache event=$event id=${cache.namespace.key.trackId.appleLogToken()} " +
            "group=${cache.namespace.groupId.appleLogToken()} index=$index bytes=$bytes" +
            (reason?.let { " reason=$it" } ?: ""))
    }

    private fun nextSegmentUse(): Long {
        serial = if (serial == Long.MAX_VALUE) 1L else serial + 1L
        return serial
    }

    private fun withinLimit(limit: Long, segmentReservation: Long, nativeReservation: Long = nativeReserved,
        appleReservation: Long = appleReserved): Boolean {
        if (limit < 0L || occupied < 0L || segmentReservation < 0L || nativeReservation < 0L ||
            appleReservation < 0L || occupied > limit) return false
        val afterOccupied = limit - occupied
        if (segmentReservation > afterOccupied) return false
        val afterSegments = afterOccupied - segmentReservation
        return nativeReservation <= afterSegments && appleReservation <= afterSegments - nativeReservation
    }

    private fun addOccupied(value: Long, amount: Long): Long =
        if (amount <= 0L) value else if (value > Long.MAX_VALUE - amount) Long.MAX_VALUE else value + amount

    private fun reserveAppleSegmentLocked(bytes: Long, priority: AppleSegmentPriority): String? {
        val limit = prefs.playbackCacheLimit.bytes
        if (bytes <= 0L || bytes > limit || segmentReserved > Long.MAX_VALUE - bytes) return "size"
        val targetSegments = segmentReserved + bytes
        fun fits() = withinLimit(limit, targetSegments) && bytes <= directory.usableSpace
        if (!fits() && !trimAppleSegmentsLocked(limit, targetSegments, priority, bytes)) return "capacity"
        if (!fits()) return "capacity"
        segmentReserved = targetSegments
        return null
    }

    private fun trimAppleSegmentsLocked(
        limit: Long,
        segmentTarget: Long,
        priority: AppleSegmentPriority,
        diskNeeded: Long,
    ): Boolean {
        return trimStorageLocked(limit, segmentTarget, nativeReserved, diskNeeded, priority)
    }

    private fun retireAppleSegmentLocked(record: SegmentRecord) {
        if (!record.available) return
        record.available = false
        appleSegmentsByKey.remove(record.key, record)
    }

    private fun reconcileAppleSegmentBytes(record: SegmentRecord) {
        val actual = segmentFile(record.fileId).takeIf(File::exists)?.length() ?: 0L
        if (actual >= record.accountedBytes) occupied = addOccupied(occupied, actual - record.accountedBytes)
        else occupied = (occupied - (record.accountedBytes - actual)).coerceAtLeast(0L)
        record.accountedBytes = actual
    }

    private fun deleteAppleSegmentRecordLocked(record: SegmentRecord): Boolean {
        if (record.readers > 0) return false
        reconcileAppleSegmentBytes(record)
        if (!delete(segmentFile(record.fileId))) return false
        occupied = (occupied - record.accountedBytes).coerceAtLeast(0L)
        record.accountedBytes = 0L
        appleSegmentsByKey.remove(record.key, record)
        appleSegmentsById.remove(record.fileId, record)
        return true
    }

    fun acquire(fileId: String): PlaybackCacheLease? = synchronized(lock) {
        val record = byId[fileId] ?: return@synchronized null
        if (record.invalid || !record.available && fileId != pinned) return@synchronized null
        if (!hasExpectedLength(record.entry)) {
            retire(record)
            repair.trySend(Unit)
            return@synchronized null
        }
        record.readers++
        PlaybackCacheLease(file(fileId)) {
            synchronized(lock) {
                record.readers--
                if (record.readers == 0 && (!record.available || !withinLimit(prefs.playbackCacheLimit.bytes, segmentReserved))) {
                    repair.trySend(Unit)
                }
            }
        }
    }

    fun pinCurrent(fileId: String?) = synchronized(lock) {
        if (fileId == pinned) return@synchronized
        val old = pinned?.let(byId::get)
        pinned = fileId?.takeIf(byId::containsKey)
        if (old?.available == false || !withinLimit(prefs.playbackCacheLimit.bytes, segmentReserved)) repair.trySend(Unit)
    }

    fun invalidate(fileId: String) = synchronized(lock) {
        val record = byId[fileId] ?: return@synchronized
        retire(record)
        repair.trySend(Unit)
    }

    fun setLimit(limit: PlaybackCacheLimit) {
        prefs.playbackCacheLimit = limit
        repair.trySend(Unit)
    }

    fun markPlayed(key: PlaybackCacheKey): Long = synchronized(lock) {
        val used = nextSegmentUse()
        lastMark = key to used
        pending[key]?.lastUsed = used
        active?.first?.takeIf { it.rendition.key == key }?.lastUsed = used
        nativeByKey[key]?.lastUsed = used
        byKey[key]?.let { record ->
            record.entry = record.entry.copy(lastUsed = used)
            dirty = true
            repair.trySend(Unit)
        }
        used
    }

    fun enqueue(rendition: PlaybackRendition) = synchronized(lock) {
        val key = rendition.key
        if (key.source != Source.Apple) return@synchronized
        val source = rendition.resolvedApple ?: return@synchronized
        if (source.key != key || source.track.media.adamId != key.trackId ||
            source.track.variant.groupId != rendition.appleGroup || source.track.variant.codecs != rendition.appleCodecs ||
            source.track.variant.audioQuality != rendition.actualQuality || rendition.appleProfile == null) return@synchronized
        if (source.decrypt.originTrack(source.track) == null && !rendition.appleReplayOnly) return@synchronized
        val latest = lastMark?.takeIf { it.first == key }?.second ?: serial
        val running = active?.takeIf { it.first.rendition.key == key && !it.second.isCancelled }
        val queued = pending[key]
        if (queued != null && sameRendition(queued.rendition, rendition)) return@synchronized
        if (running != null) {
            if (sameRendition(running.first.rendition, rendition)) return@synchronized
            running.second.cancel()
        }
        pending.remove(key)
        val existing = find(key, rendition.requestedQuality, rendition.appleProfile)
        if (existing?.actualQuality == rendition.actualQuality && existing.appleGroup == rendition.appleGroup) return@synchronized
        pending[key] = Work(rendition, latest)
        wake.trySend(Unit)
    }

    /** Apple packaging is session-owned; native playback retains its shared range-cache worker. */
    suspend fun runPending() = coroutineScope {
        for (signal in wake) {
            while (true) {
                val next = synchronized(lock) {
                    val first = pending.entries.maxByOrNull { it.value.lastUsed } ?: return@synchronized null
                    val work = first.value
                    pending.remove(first.key)
                    launch(start = CoroutineStart.LAZY) { complete(work) }.also { active = work to it }
                } ?: break
                next.start()
                try { next.join() }
                finally { synchronized(lock) { if (active?.second == next) active = null } }
            }
        }
    }

    fun cancelPending() = synchronized(lock) {
        pending.clear()
        active?.second?.cancel()
    }

    private suspend fun complete(work: Work) {
        val rendition = work.rendition
        val key = rendition.key
        val profile = rendition.appleProfile
        val explicit = profile?.let { rendition.requestedQuality.takeIf { q -> q != it.quality } }
        val entry = PlaybackCacheEntry(key, "", 0L, work.lastUsed, 0L, "", null,
            rendition.requestedQuality, rendition.actualQuality, rendition.appleGroup, rendition.appleMode,
            profile?.network, profile?.spatial, explicit, profile?.quality)
        val request = FullAudioRequest(rendition.track, key.server, key.storefront, rendition.actualQuality,
            prefs.playbackCacheLimit.bytes, appleGroup = rendition.appleGroup, appleCodecs = rendition.appleCodecs,
            strict = true, expectedDurationMs = rendition.durationMs, resolvedApple = rendition.resolvedApple,
            appleSegmentPriority = AppleSegmentPriority.Background, appleKey = key,
            appleReplayOnly = rendition.appleReplayOnly)
        val started = SystemClock.elapsedRealtime()
        val resolved = checkNotNull(rendition.resolvedApple)
        Log.i(TAG, "apple-cache-start id=${key.trackId.appleLogToken()} occurrence=${rendition.occurrence} " +
            "request=${rendition.requestId?.appleLogToken()} group=${rendition.appleGroup?.appleLogToken()} " +
            "segments=${resolved.track.media.segments.size} rangeCap=$APPLE_RANGE_REQUESTS_MAX " +
            "nonPlaybackRangeCap=$APPLE_RANGE_REQUESTS_BACKGROUND_MAX bufferBytes=$APPLE_ALAC_SEGMENT_BUFFER_BYTES reused=resolved")
        val saved = write(entry) { part, reserve -> transfer.transfer(request, part, reserve) {} }
        if (saved != null && saved.key == key && resolved.key == key &&
            resolved.track.media.adamId == key.trackId && rendition.appleGroup == resolved.track.variant.groupId &&
            rendition.appleCodecs == resolved.track.variant.codecs && saved.appleGroup == resolved.track.variant.groupId &&
            saved.actualQuality == rendition.actualQuality) {
            resolved.completedCache = saved
        }
        if (saved != null) {
            Log.i(TAG, "apple-cache-complete id=${key.trackId.appleLogToken()} occurrence=${rendition.occurrence} " +
                "request=${rendition.requestId?.appleLogToken()} group=${rendition.appleGroup?.appleLogToken()} " +
                "bytes=${saved.sizeBytes} durationMs=${saved.durationMs} elapsedMs=${SystemClock.elapsedRealtime() - started} " +
                "file=${saved.fileId}")
        }
    }

    private suspend fun write(entry: PlaybackCacheEntry, transfer: suspend (File, (Long) -> Unit) -> AudioFileInfo): PlaybackCacheEntry? = writes.withLock {
        startup.join()
        val id = UUID.randomUUID().toString()
        val partial = File(directory, "$id.part")
        val completed = file(id)
        var published = false
        try {
            withContext(io) {
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException(BackendText.cacheDirectoryCreateFailed)
                val job = currentCoroutineContext()[Job]!!
                val info = transfer(partial) { size ->
                    job.ensureActive()
                    synchronized(lock) { reserve(partial, size) }
                }
                job.ensureActive()
                synchronized(lock) {
                    val key = entry.key
                    val latest = maxOf(entry.lastUsed, byKey[key]?.entry?.lastUsed ?: 0L,
                        active?.first?.takeIf { it.rendition.key == key }?.lastUsed ?: 0L,
                        lastMark?.takeIf { it.first == key }?.second ?: 0L)
                    val saved = entry.copy(fileId = id, sizeBytes = info.sizeBytes, lastUsed = latest,
                        durationMs = info.durationMs ?: 0L, mime = info.mime.orEmpty(), sampleRate = info.sampleRate,
                        actualQuality = info.quality)
                    if (!valid(saved) || !partial.isFile || partial.length() != saved.sizeBytes) {
                        throw IOException(BackendText.cacheValidationFailed)
                    }
                    reserve(partial, saved.sizeBytes)
                    job.ensureActive()
                    Files.move(partial.toPath(), completed.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    persist(saved)
                    byKey[key]?.let(::retireQuietly)
                    val record = Record(saved)
                    byKey[key] = record
                    byId[id] = record
                    occupied = addOccupied(occupied, saved.sizeBytes)
                    appleReserved = 0L
                    published = true
                    changed()
                    saved
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "未缓存 Apple/${entry.key.trackId.appleLogToken()}：${error.javaClass.simpleName}")
            null
        } catch (error: OutOfMemoryError) {
            Log.w(TAG, "未缓存 Apple/${entry.key.trackId.appleLogToken()}：内存不足")
            null
        } finally {
            withContext(NonCancellable + io) {
                synchronized(lock) {
                    appleReserved = 0L
                    if (!delete(partial)) rememberOrphan(partial)
                    if (!published && !delete(completed)) rememberOrphan(completed)
                    maintain()
                }
            }
        }
    }

    private fun reserve(partial: File, bytes: Long) {
        val limit = prefs.playbackCacheLimit.bytes
        if (bytes <= 0L || bytes > limit) throw IOException(BackendText.cacheSizeExceeded)
        if (bytes <= appleReserved && withinLimit(limit, segmentReserved)) return
        val target = maxOf(bytes, appleReserved)
        val needed = target - partial.length().coerceAtMost(target)
        if ((!withinLimit(limit, segmentReserved, appleReservation = target) || needed > directory.usableSpace) &&
            !trimStorageLocked(limit, segmentReserved, nativeReserved, needed, AppleSegmentPriority.Background, target)) {
            throw IOException(BackendText.cacheSpaceInsufficient)
        }
        appleReserved = target
    }

    private fun maintain() {
        val files = orphans.iterator()
        while (files.hasNext()) {
            val orphan = files.next()
            val file = orphan.key
            val accounted = orphan.value
            val actual = file.length()
            if (actual >= accounted) occupied = addOccupied(occupied, actual - accounted)
            else occupied = (occupied - (accounted - actual)).coerceAtLeast(0L)
            if (delete(file)) { occupied = (occupied - actual).coerceAtLeast(0L); files.remove() }
            else orphan.setValue(actual)
        }
        for (record in appleSegmentsById.values.toList()) {
            if (!record.available && record.readers == 0) deleteAppleSegmentRecordLocked(record)
        }
        for (record in nativeById.values.toList()) {
            if (!record.completed && !record.available && record.users == 0 && record.activeLeases == 0) {
                deleteNativeLocked(record)
            }
        }
        val entries = byId.values.iterator()
        while (entries.hasNext()) {
            val record = entries.next()
            if (!record.available && !protected(record) && delete(file(record.entry.fileId))) {
                occupied = (occupied - record.entry.sizeBytes).coerceAtLeast(0L)
                nativeById.remove(record.entry.fileId)?.let { native ->
                    native.available = false
                    nativeByKey.remove(native.identity.key, native)
                }
                entries.remove()
            }
        }
        val limit = prefs.playbackCacheLimit.bytes
        trimStorageLocked(limit, segmentReserved, nativeReserved, 0L, AppleSegmentPriority.Playback)
        if (dirty) {
            try { persist() }
            catch (error: IOException) { Log.w(TAG, "无法保存播放缓存索引", error) }
        }
    }

    private fun protected(record: Record): Boolean {
        val native = nativeById[record.entry.fileId]
        return record.readers > 0 || record.entry.fileId == pinned ||
            native != null && (native.users > 0 || native.activeLeases > 0)
    }
    private fun retireQuietly(record: Record) {
        record.available = false
        byKey.remove(record.entry.key, record)
        nativeById[record.entry.fileId]?.let { native ->
            native.available = false
            nativeByKey.remove(native.identity.key, native)
        }
    }
    private fun retire(record: Record) {
        record.invalid = true
        if (!record.available) return
        retireQuietly(record)
        dirty = true
        changed()
    }
    private fun forget(record: Record) {
        val id = record.entry.fileId
        byId.remove(id)
        nativeById.remove(id)?.let { native ->
            native.available = false
            nativeByKey.remove(native.identity.key, native)
        }
        occupied = (occupied - record.entry.sizeBytes).coerceAtLeast(0L)
    }
    private fun rememberOrphan(file: File) {
        val bytes = file.length()
        val previous = orphans.put(file, bytes) ?: 0L
        if (bytes >= previous) occupied = addOccupied(occupied, bytes - previous)
        else occupied = (occupied - (previous - bytes)).coerceAtLeast(0L)
    }
    private fun changed() { mutableRevision.value++ }
    private fun file(id: String) = File(directory, "$id.audio")
    private fun delete(file: File) = try { file.delete() || !file.exists() } catch (_: SecurityException) { false }
    private fun hasExpectedLength(entry: PlaybackCacheEntry) = file(entry.fileId).let { it.isFile && it.length() == entry.sizeBytes }

    private fun loadIndex() {
        val snapshot = try {
            index.openRead().use { stream ->
                val size = stream.channel.size()
                if (size !in 1L..INDEX_LIMIT.toLong()) throw IOException(BackendText.cacheIndexSizeInvalid)
                val bytes = ByteArray(size.toInt())
                DataInputStream(stream).readFully(bytes)
                json.decodeFromString<List<PlaybackCacheEntry>>(bytes.decodeToString())
            }
        } catch (_: IllegalArgumentException) { return }
        catch (_: IOException) { return }
        for (entry in snapshot) {
            if (!valid(entry) || entry.key in byKey || entry.fileId in byId) { dirty = true; continue }
            val record = Record(entry)
            byKey[entry.key] = record
            byId[entry.fileId] = record
            serial = maxOf(serial, entry.lastUsed)
            occupied = addOccupied(occupied, entry.sizeBytes)
        }
    }

    private fun persist(new: PlaybackCacheEntry? = null) {
        val entries = ArrayList<PlaybackCacheEntry>(byKey.size + if (new == null) 0 else 1)
        byKey.values.forEach { if (it.entry.key != new?.key) entries.add(it.entry) }
        if (new != null) entries.add(new)
        val payload = json.encodeToString(entries).encodeToByteArray()
        if (payload.size > INDEX_LIMIT) throw IOException(BackendText.cacheIndexTooLarge)
        val stream = index.startWrite()
        try {
            stream.write(payload)
            index.finishWrite(stream)
            if (!index.baseFile.isFile || File(directory, "index-v1.json.new").exists()) throw IOException(BackendText.cacheIndexCommitFailed)
            dirty = false
        } catch (error: IOException) {
            index.failWrite(stream)
            throw error
        }
    }

    private fun valid(entry: PlaybackCacheEntry): Boolean {
        val source = entry.key.source
        if (!validKey(entry.key) || !FILE_ID.matches(entry.fileId) ||
            entry.sizeBytes !in 1L..PlaybackCacheLimit.Gb5.bytes || entry.lastUsed !in 1L until Long.MAX_VALUE ||
            entry.durationMs <= 0L || !entry.mime.startsWith("audio/") || entry.sampleRate?.let { it <= 0 } == true ||
            source.qualities.none { it.id == entry.actualQuality }) return false
        if (entry.nativeFingerprint != null &&
            (source !in NATIVE_SOURCES || !NATIVE_HASH.matches(entry.nativeFingerprint))) return false
        if (source != Source.Apple) return source.qualities.any { it.id == entry.requestedQuality }
        return entry.appleGroup?.matches(APPLE_GROUP) == true && !entry.appleMode.isNullOrBlank() &&
            entry.appleNetwork in APPLE_NETWORKS && Prefs.APPLE_SPATIALS.any { it.id == entry.appleSpatial } &&
            Prefs.APPLE_PLAYBACK_QUALITIES.any { it.id == entry.appleProfileQuality } &&
            (entry.appleExplicitQuality == null || source.qualities.any { it.id == entry.appleExplicitQuality }) &&
            entry.requestedQuality == (entry.appleExplicitQuality ?: entry.appleProfileQuality)
    }

    private fun sameRendition(a: PlaybackRendition, b: PlaybackRendition) =
        a.requestedQuality == b.requestedQuality && a.actualQuality == b.actualQuality && a.appleProfile == b.appleProfile &&
            a.appleGroup == b.appleGroup && a.appleCodecs == b.appleCodecs && a.appleReplayOnly == b.appleReplayOnly

    companion object {
        private const val TAG = "FantasticPlaybackCache"
        private const val INDEX_LIMIT = 4 * 1024 * 1024
        internal val FILE_ID = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        private val APPLE_GROUP = Regex("[A-Za-z0-9._-]{1,128}")
        private val APPLE_NETWORKS = setOf("wifi", "cellular")
        private val NATIVE_HASH = Regex("[0-9a-f]{64}")
        private val NATIVE_SOURCES = setOf(Source.QQ, Source.Netease)
    }
}
