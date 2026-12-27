package io.github.kid141252010.fantastic.playback

import android.os.SystemClock
import io.github.kid141252010.fantastic.data.NeteaseAudio
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import io.github.kid141252010.fantastic.data.ProviderAudioAddress
import java.io.EOFException
import java.io.IOException
import java.security.MessageDigest
import java.util.TreeMap
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Credentials and the canonical entity identity live only for this playback request. */
internal data class NativeAudioVersion(
    val address: AudioAddress,
    val size: Long,
    val etag: String?,
    val audio: NeteaseAudio?,
    val providerAudio: ProviderAudioAddress?,
    val mime: String?,
)

internal data class NativeAudioBytes(val bytes: ByteArray, val offset: Int = 0, val length: Int = bytes.size - offset)

internal class NativeCacheUnavailable : IOException("Playback cache unavailable")

/** One request owns network work; seek readers own neither the shared file nor the producer. */
internal class NativeSharedAudioSource private constructor(
    val version: NativeAudioVersion,
    private val request: NativeAudioRequests.Request,
    private val http: NativeAudioHttp,
    private val file: NativeCacheFile?,
    private val isCurrent: () -> Boolean,
    private val serialBody: AudioBody?,
) : AutoCloseable {
    private data class Flight(val start: Long, val end: Long, val result: Deferred<NativeAudioBytes>, var waiters: Int = 0)
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flights = TreeMap<Long, Flight>()
    private val slots = Semaphore(AUDIO_LANES)
    private val revision = MutableStateFlow(0L)
    private val foreground = http.transfer(request.song, downloading = false)
    private val background = http.transfer(request.song, downloading = true)
    private var worker: Job? = null
    private var selected = false
    private var greedy = false
    private var urgent = 0
    @Volatile private var closed = false
    @Volatile private var cacheHealthy = file != null
    @Volatile private var serialFailure: IOException? = null
    private var serialStarted = false
    @Volatile private var serialDone = false

    fun current(): Boolean = !closed && isCurrent()

    fun select(active: Boolean, prefetch: Boolean) = synchronized(lock) {
        if (closed) return@synchronized
        selected = active
        greedy = active && (greedy || prefetch)
        file?.setActive(active)
        if (!active) {
            worker?.cancel()
            worker = null
        } else if (serialBody == null && greedy && cacheHealthy && worker == null) {
            worker = scope.launch { fillMissing() }
        }
        revision.value++
    }

    suspend fun seed(position: Long, bytes: ByteArray) {
        if (!current()) throw IOException("Playback authorization changed")
        if (file != null && cacheHealthy) {
            if (!file.write(position, bytes)) cacheHealthy = false
            if (!current()) { file.invalidate(); throw IOException("Playback authorization changed") }
        }
    }

    suspend fun read(position: Long, maximum: Int): NativeAudioBytes {
        if (!current()) throw IOException("Playback authorization changed")
        require(position >= 0L && maximum > 0)
        val count = minOf(maximum.toLong(), version.size - position).toInt()
        if (count <= 0) return NativeAudioBytes(ByteArray(0))
        synchronized(lock) { urgent++; revision.value++ }
        try {
            readLocal(position, count)?.let { return it }
            if (serialBody != null) return readSerial(position, count)
            val started = SystemClock.elapsedRealtime()
            val bytes = fetch(position, count, downloading = false)
            trace("miss", bytes.length.toLong(), SystemClock.elapsedRealtime() - started)
            return bytes
        } finally {
            synchronized(lock) { urgent--; revision.value++ }
        }
    }

    private suspend fun readLocal(position: Long, maximum: Int): NativeAudioBytes? {
        if (!cacheHealthy || file == null) return null
        val count = file.available(position, maximum)
        if (count == 0) return null
        val bytes = file.read(position, count) ?: run { cacheHealthy = false; return null }
        if (!current()) throw IOException("Playback authorization changed")
        trace("hit", bytes.size.toLong())
        return NativeAudioBytes(bytes)
    }

    private suspend fun fetch(position: Long, maximum: Int, downloading: Boolean): NativeAudioBytes {
        readLocal(position, maximum)?.let { return it }
        val flight = synchronized(lock) {
            if (!current()) throw IOException("Playback authorization changed")
            flights.entries.removeAll { it.value.result.isCancelled }
            val next = flights.floorEntry(position)?.value?.takeIf { position < it.end } ?: run {
                var count = minOf(maximum.toLong(), version.size - position).toInt()
                if (cacheHealthy && file != null) {
                    val missing = file.missing(position, count)
                    if (missing > 0) count = minOf(count, missing)
                }
                flights.ceilingKey(position)?.let { count = minOf(count.toLong(), it - position).toInt() }
                check(count > 0)
                val end = position + count
                val result = scope.async(start = CoroutineStart.LAZY) {
                    try {
                        slots.withPermit {
                            if (!current()) throw IOException("Playback authorization changed")
                            val wire = if (downloading) background else foreground
                            val audio = AudioObject(version.address, version.size, checkNotNull(version.etag))
                            val bytes = if (downloading) wire.background {
                                wire.readRange(audio, AudioRange(position, end - 1))
                            } else wire.readRange(audio, AudioRange(position, end - 1))
                            currentCoroutineContext().ensureActive()
                            if (!current()) throw IOException("Playback authorization changed")
                            if (cacheHealthy && file != null && !file.write(position, bytes)) cacheHealthy = false
                            if (!current()) { file?.invalidate(); throw IOException("Playback authorization changed") }
                            NativeAudioBytes(bytes)
                        }
                    } catch (error: AudioChanged) {
                        file?.invalidate()
                        throw error
                    } finally {
                        val owner = currentCoroutineContext()[Job]
                        synchronized(lock) {
                            if (flights[position]?.result === owner) flights.remove(position)
                            revision.value++
                        }
                    }
                }
                Flight(position, end, result).also { flights[position] = it; result.start() }
            }
            next.also { it.waiters++ }
        }
        try {
            val bytes = flight.result.await()
            if (!current()) throw IOException("Playback authorization changed")
            val offset = (position - flight.start).toInt()
            return NativeAudioBytes(bytes.bytes, bytes.offset + offset, minOf(maximum, bytes.length - offset))
        } finally {
            synchronized(lock) {
                flight.waiters--
                // A replaced seek must not leave obsolete foreground work ahead of the new target.
                if (flight.waiters == 0 && !flight.result.isCompleted) flight.result.cancel()
            }
        }
    }

    private suspend fun fillMissing() {
        try {
            val storage = file ?: return
            var cursor = 0L
            coroutineScope {
                repeat(AUDIO_LANES - 1) {
                    launch {
                        while (cacheHealthy && current()) {
                            revision.first { synchronized(lock) { !selected || urgent == 0 } }
                            val start = synchronized(lock) {
                                if (!selected || cursor >= version.size) null
                                else cursor.also { cursor += minOf(RANGE_BYTES.toLong(), version.size - cursor) }
                            } ?: return@launch
                            val end = minOf(version.size, start + RANGE_BYTES)
                            var position = start
                            while (position < end && cacheHealthy && current()) {
                                revision.first { synchronized(lock) { !selected || urgent == 0 } }
                                if (!synchronized(lock) { selected }) return@launch
                                val maximum = (end - position).toInt()
                                val available = storage.available(position, maximum)
                                position += if (available > 0) available else fetch(position, maximum, downloading = true).length
                            }
                        }
                    }
                }
            }
            if (cacheHealthy && current() && storage.finish()) trace("complete", version.size)
            if (!current()) storage.invalidate()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            if (error is AudioChanged) file?.invalidate()
            trace("prefetch-stopped")
        }
    }

    private suspend fun readSerial(position: Long, maximum: Int): NativeAudioBytes {
        synchronized(lock) {
            if (!serialStarted) {
                serialStarted = true
                scope.launch { copySerial() }
            }
        }
        while (current()) {
            val before = revision.value
            readLocal(position, maximum)?.let { return it }
            serialFailure?.let { throw it }
            if (!cacheHealthy || serialDone) throw NativeCacheUnavailable()
            revision.first { it != before }
        }
        throw IOException("Playback authorization changed")
    }

    /** No validator: keep a single response and never combine independent byte ranges. */
    private suspend fun copySerial() {
        try {
            val storage = file ?: throw NativeCacheUnavailable()
            checkNotNull(serialBody).use { body ->
                body.read { input, owner ->
                    var position = 0L
                    while (position < version.size) {
                        owner.ensureActive()
                        if (!current()) throw IOException("Playback authorization changed")
                        val capacity = if (position == 0L) 16_384 else FIRST_BYTES
                        val bytes = ByteArray(minOf(capacity.toLong(), version.size - position).toInt())
                        revision.first { synchronized(lock) { selected || urgent > 0 || closed } }
                        if (!current()) throw IOException("Playback authorization changed")
                        var offset = 0
                        while (offset < bytes.size) {
                            val count = input.readAudio(bytes, offset, bytes.size - offset, body.address.stage)
                            if (count <= 0) throw EOFException("Audio ended before its declared length")
                            offset += count
                            if (position == 0L) break
                        }
                        if (!current()) throw IOException("Playback authorization changed")
                        val payload = if (offset == bytes.size) bytes else bytes.copyOf(offset)
                        if (!storage.write(position, payload)) throw NativeCacheUnavailable()
                        if (!current()) { storage.invalidate(); throw IOException("Playback authorization changed") }
                        position += payload.size
                        synchronized(lock) { revision.value++ }
                    }
                    if (input.readAudio(ByteArray(1), 0, 1, body.address.stage) != -1) throw AudioChanged()
                }
            }
            if (current() && storage.finish()) trace("complete", version.size)
            if (!current()) storage.invalidate()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            serialFailure = error
            file?.invalidate()
            cacheHealthy = false
            trace("serial-stopped")
        } finally {
            serialDone = true
            synchronized(lock) { revision.value++ }
        }
    }

    fun invalidate() {
        file?.invalidate()
        close()
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            file?.setActive(false)
            scope.cancel()
            serialBody?.cancel()
            serialBody?.close()
            // Writes check cancellation and the storage's own lease before publishing spans.
            file?.close()
            revision.value++
        }
    }

    private fun trace(event: String, bytes: Long? = null, elapsedMs: Long? = null) {
        PlaybackDebugDiagnostics.audio(request.song.source.name, request.song.id,
            version.providerAudio?.quality ?: version.audio?.quality ?: request.song.quality,
            "shared-cache", event, bytes = bytes, expectedBytes = version.size,
            range = elapsedMs?.let { "ms-$it" })
    }

    companion object {
        const val FIRST_BYTES = 128 * 1024
        const val RANGE_BYTES = 512 * 1024

        suspend fun create(
            request: NativeAudioRequests.Request,
            version: NativeAudioVersion,
            cache: PlaybackCache,
            http: NativeAudioHttp,
            isCurrent: () -> Boolean,
            serialBody: AudioBody? = null,
        ): NativeSharedAudioSource? {
            if (version.size <= 0L || version.etag == null && serialBody == null) return null
            val song = request.song
            val direct = version.providerAudio != null
            val accountHash = song.providerAccountId?.let { digest("${song.source.name}\n$it") }
            val key = if (accountHash != null && direct) {
                PlaybackCacheKey("", "", song.source, song.id, nativeAccountKey = accountHash, nativeRoute = "provider")
            } else PlaybackCacheKey.from(song.server, "", song.source, song.id)?.copy(
                nativeAccountKey = accountHash, nativeRoute = accountHash?.let { "fantastic" },
            ) ?: return null
            val resource = version.address.url
            val quality = version.providerAudio?.quality ?: version.audio?.quality ?: song.quality
            // A single unvalidated response is reusable only inside this exact request.
            val fingerprint = digest("${resource.scheme}://${resource.host}:${resource.port}${resource.encodedPath}\n" +
                "${version.etag ?: UUID.randomUUID()}\n${version.size}\n$quality")
            val storage = cache.openNative(NativeCacheIdentity(key, song.quality, quality, version.size,
                fingerprint, version.mime.orEmpty(), request.track.durationMs))
            if (!isCurrent()) { storage?.close(); return null }
            if (serialBody != null && storage == null) return null
            return NativeSharedAudioSource(version, request, http, storage, isCurrent, serialBody)
        }

        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
