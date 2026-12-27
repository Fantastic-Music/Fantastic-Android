package io.github.kid141252010.fantastic.playback
import io.github.kid141252010.fantastic.data.BackendText

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import io.github.kid141252010.fantastic.data.ProviderAudioException
import io.github.kid141252010.fantastic.data.NeteaseApi
import io.github.kid141252010.fantastic.data.NeteaseAudio
import io.github.kid141252010.fantastic.data.NeteasePlayFailure
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.ProviderAudioAddress
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.TreeMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** Media3 owns seek and decode. Each open owns only a bounded window of upcoming bytes. */
@UnstableApi
internal class NativeAudioDataSource(
    private val http: NativeAudioHttp,
    private val netease: NeteaseApi,
    private val requests: NativeAudioRequests,
    private val providerAudioResolver: suspend (NativeAudioRequests.Request) -> ProviderAudioAddress?,
    private val providerSessionCurrent: (NativeSong) -> Boolean,
    private val cache: PlaybackCache,
) : BaseDataSource(true) {
    private class Block(val bytes: ByteArray, val start: Int = 0, val count: Int = bytes.size)

    private var request: NativeAudioRequests.Request? = null
    private var version: NativeAudioVersion? = null
    private var sequentialOnly = false
    private var refreshNext = false
    private var refreshed = false
    private var uri: Uri? = null
    private var mime: String? = null
    private var parts: Parts? = null
    private var block: Block? = null
    private var offset = 0
    private var remaining = 0L
    private var openedSpec: DataSpec? = null
    private var readPosition = 0L
    private var bypassSerialCache = false

    override fun open(dataSpec: DataSpec): Long {
        check(uri == null)
        val next = dataSpec.key?.let(requests::get)?.takeIf { it.uri == dataSpec.uri }
            ?: throw IOException(BackendText.audioRequestMissing)
        if (request !== next) {
            request = next
            version = null
            sequentialOnly = false
            refreshNext = false
            refreshed = false
            bypassSerialCache = false
        }
        transferInitializing(dataSpec)
        try {
            onLoader {
                val wire = http.transfer(next.song, downloading = false)
                val force = refreshNext && !refreshed
                if (force) {
                    refreshNext = false
                    refreshed = true
                }
                try {
                    io.github.kid141252010.fantastic.NetworkCoordinator.recoverRead(urgent = true) {
                        openTrack(dataSpec, next, wire, force)
                    }
                } catch (error: AudioHttpFailure) {
                    if (!error.shouldResolveAgain || refreshed) throw error
                    refreshed = true
                    wire.note("resolve again after CDN HTTP ${error.status}")
                    openTrack(dataSpec, next, wire, force = true)
                }
                next.audio.set(version?.audio)
                next.actualProviderQuality.set(version?.providerAudio?.quality)
                version?.let { accepted ->
                    PlaybackDebugDiagnostics.audio(
                        next.song.source.name, next.song.id,
                        accepted.providerAudio?.quality ?: accepted.audio?.quality ?: next.song.quality,
                        "data-source", "opened", host = accepted.address.url.host, bytes = accepted.size,
                        expectedBytes = accepted.providerAudio?.sizeBytes ?: accepted.audio?.sizeBytes,
                        mimeType = mime,
                    )
                }
            }
        } catch (error: CancellationException) {
            close()
            throw error
        } catch (error: Exception) {
            logOpenFailure(next.song, error)
            close()
            if (error is IOException) retryFailedCdn(error)
            throw error
        }
        // Never expose a signed CDN URI to Media3 diagnostics.
        uri = dataSpec.uri
        openedSpec = dataSpec
        readPosition = dataSpec.position
        transferStarted(dataSpec)
        return dataSpec.length.takeIf { it >= 0 } ?: remaining
    }

    private suspend fun openTrack(
        spec: DataSpec, request: NativeAudioRequests.Request, wire: NativeAudioHttp.Transfer, force: Boolean,
    ) {
        val prior = request.sharedSource?.version ?: version
        val song = request.song
        if (!providerSessionCurrent(song)) throw IOException("Playback account changed; select the track again")
        request.forceResolve = force
        val direct = providerAudioResolver(request)
        if (!providerSessionCurrent(song)) throw IOException("Playback account changed; select the track again")
        val reusable = prior?.takeUnless { force || it.providerAudio != direct }
        val source = request.sharedSource?.takeIf { it.current() && reusable != null }
        val position = spec.position
        if (source != null && position <= source.version.size) {
            try {
                version = source.version
                mime = source.version.mime
                remaining = minOf(spec.length.takeIf { it >= 0 } ?: Long.MAX_VALUE, source.version.size - position)
                if (remaining > 0) {
                    val bytes = source.read(position, minOf(FIRST_BYTES.toLong(), remaining).toInt())
                    block = Block(bytes.bytes, bytes.offset, bytes.offset + bytes.length)
                    offset = bytes.offset
                    parts = Ranges(source, position + bytes.length, position + remaining)
                }
                return
            } catch (_: NativeCacheUnavailable) {
                request.replaceSource(null)
            } catch (error: AudioRangeRejected) {
                sequentialOnly = true
                request.sharedSource?.invalidate()
                request.replaceSource(null)
            }
        }
        if (force || prior?.providerAudio != direct) request.replaceSource(null)
        request.route.set(if (direct == null) NativeAudioRoute.Fantastic else NativeAudioRoute.Provider)
        PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality,
            "route", if (direct == null) "fantastic" else "provider")
        val audio = reusable?.audio ?: if (direct == null && song.source == Source.Netease) netease.resolveAudio(song) else null
        val address = reusable?.address ?: direct?.cdnAddress(song.source) ?: audio?.cdnAddress() ?: song.route(AudioStage.Play)
        suspend fun openStream(endpoint: AudioAddress, bytes: AudioRange? = null) =
            wire.open(endpoint, bytes, serverPlayback = direct == null && song.source == Source.QQ)
        if (!request.grant.current()) throw IOException("Playback authorization changed")
        if (position == Long.MAX_VALUE) throw outOfRange()
        val end = position + minOf(spec.length.takeIf { it >= 0 } ?: Long.MAX_VALUE, Long.MAX_VALUE - position)
        val first = AudioRange(position, minOf(end, position + minOf(FIRST_BYTES.toLong(), Long.MAX_VALUE - position)) - 1)
        val range = if (!sequentialOnly) first else if (position > 0 || spec.length >= 0) {
            AudioRange(position, (end - 1).takeIf { spec.length >= 0 })
        } else null
        val received = try {
            openStream(address, range)
        } catch (error: AudioHttpFailure) {
            when {
                error.status == 416 && error.total != null && range != null -> {
                    if (direct?.sizeBytes?.let { it != error.total } == true) throw IOException(BackendText.neteaseLengthMismatch)
                    if (prior != null && prior.size >= 0 && prior.size != error.total) throw AudioChanged()
                    if (position != error.total) throw outOfRange()
                    remaining = 0
                    return
                }
                range != null && error.rangeUnsupported -> {
                    sequentialOnly = true
                    openSequential(openStream(address), null, position, end, audio, direct)
                    return
                }
                else -> throw error
            }
        }
        if (received.status == 200 || sequentialOnly) {
            sequentialOnly = true
            openSequential(received, range, position, end, audio, direct)
            return
        }
        var exhausted = false
        try {
            val total = received.totalFor(first)
            val stop = minOf(end, total)
            val count = (minOf(first.last!! + 1, stop) - position).toInt()
            val candidate = accept(received, total, audio, direct)
            if (candidate.etag == null) {
                sequentialOnly = true
            } else {
                val bodyBytes = if (received.length >= 0) received.length else first.length
                exhausted = count.toLong() == bodyBytes
                val bytes = received.readExact(count, exhausted)
                val shared = NativeSharedAudioSource.create(request, candidate, cache, http,
                    isCurrent = { providerSessionCurrent(song) && request.grant.current() })
                block = Block(bytes)
                remaining = stop - position
                mime = received.mime
                version = candidate
                request.audio.set(audio)
                if (shared != null) {
                    shared.seed(position, bytes)
                    request.replaceSource(shared)
                    parts = Ranges(shared, position + count, stop)
                } else if (position + count < stop) {
                    request.replaceSource(null)
                    parts = DirectRanges(wire, AudioObject(candidate.address, total, candidate.etag), position + count, stop)
                }
                return
            }
        } catch (error: AudioRangeRejected) {
            sequentialOnly = true
        } finally {
            // Also abandon an unconsumed or partial probe on fallback, cancellation or mismatch.
            if (!exhausted) received.cancel()
            received.close()
        }
        val rest = if (position == 0L && spec.length < 0) null else AudioRange(position, (end - 1).takeIf { spec.length >= 0 })
        val full = try {
            openStream(received.address, rest)
        } catch (error: AudioHttpFailure) {
            if (rest == null || !error.rangeUnsupported) throw error
            openSequential(openStream(received.address), null, position, end, audio, direct)
            request.audio.set(audio)
            return
        }
        openSequential(full, rest, position, end, audio, direct)
        request.audio.set(audio)
    }

    private suspend fun openSequential(body: AudioBody, range: AudioRange?, position: Long, end: Long, audio: NeteaseAudio?, providerAudio: ProviderAudioAddress?) {
        try {
            val total = if (body.status == 206) body.totalFor(range ?: throw AudioRangeRejected()) else body.length
            if (total >= 0 && position > total) throw outOfRange()
            val candidate = accept(body, total, audio, providerAudio)
            remaining = if (total < 0 && end == Long.MAX_VALUE) C.LENGTH_UNSET.toLong() else {
                minOf(total.takeIf { it >= 0 } ?: Long.MAX_VALUE, end) - position
            }
            mime = body.mime
            if (!bypassSerialCache && body.status == 200 && total > 0 && remaining > 0) {
                val selected = checkNotNull(request)
                val shared = NativeSharedAudioSource.create(selected, candidate, cache, http,
                    isCurrent = { providerSessionCurrent(selected.song) && selected.grant.current() }, serialBody = body)
                if (shared != null) {
                    selected.replaceSource(shared)
                    version = candidate
                    parts = Ranges(shared, position, position + remaining)
                    return
                }
            }
            if (remaining != 0L) parts = Sequential(body, if (body.status == 200) position else 0, remaining)
            else {
                body.cancel()
                body.close()
            }
            version = candidate
        } catch (error: IOException) {
            body.cancel()
            body.close()
            throw error
        }
    }

    private fun accept(body: AudioBody, total: Long, audio: NeteaseAudio?, providerAudio: ProviderAudioAddress?): NativeAudioVersion {
        val old = version
        if (old != null) {
            val previous = old.address.url
            val current = body.address.url
            val sameResource = previous.scheme == current.scheme && previous.host == current.host &&
                previous.port == current.port && previous.encodedPath == current.encodedPath
            val sameSize = old.size >= 0 && total >= 0 && old.size == total
            val changed = when {
                old.audio?.quality != audio?.quality || old.providerAudio?.quality != providerAudio?.quality ||
                    old.providerAudio?.sizeBytes != providerAudio?.sizeBytes -> true
                old.size >= 0 && total >= 0 && old.size != total -> true
                old.etag != null || body.etag != null -> !sameResource || old.etag != body.etag
                sameSize && sameResource -> false
                else -> previous != current
            }
            if (changed) throw AudioChanged()
        }
        val expected = (audio?.sizeBytes ?: providerAudio?.sizeBytes)?.takeIf { it > 0 }
        if (expected != null && total >= 0 && expected != total) throw IOException(BackendText.neteaseLengthMismatch)
        PlaybackDebugDiagnostics.audio(
            request?.song?.source?.name.orEmpty(), request?.song?.id.orEmpty(), providerAudio?.quality ?: audio?.quality.orEmpty(),
            "entity", "validated", host = body.address.url.host, httpStatus = body.status, mimeType = body.mime,
            bytes = total, expectedBytes = providerAudio?.sizeBytes ?: audio?.sizeBytes,
        )
        return NativeAudioVersion(body.address, total, body.etag, audio, providerAudio, body.mime)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (request?.let { !providerSessionCurrent(it.song) || !it.grant.current() } == true) {
            throw IOException("Playback authorization changed")
        }
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val current = block?.takeIf { this.offset < it.count } ?: run {
            val result = try {
                parts?.let { onLoader { it.next() } }
            } catch (_: NativeCacheUnavailable) {
                bypassSerialCache = true
                val selected = checkNotNull(request)
                selected.replaceSource(null)
                this.offset = 0
                block = null
                onLoader {
                    val original = checkNotNull(openedSpec)
                    openTrack(original.subrange(readPosition - original.position), selected,
                        http.transfer(selected.song, downloading = false), force = false)
                    block?.takeIf { this@NativeAudioDataSource.offset < it.count } ?: parts?.next()
                }
            } catch (error: IOException) {
                if (error is AudioHttpFailure && error.shouldResolveAgain && !refreshed) refreshNext = true
                if (error is AudioRangeRejected) sequentialOnly = true
                logReadFailure(error)
                retryFailedCdn(error)
                throw error
            }
            if (result == null) {
                if (remaining > 0) {
                    val error = EOFException(BackendText.audioEndedEarly)
                    logReadFailure(error)
                    retryFailedCdn(error)
                    throw error
                }
                return C.RESULT_END_OF_INPUT
            }
            this.offset = result.start
            block = result
            result
        }
        val available = minOf(length, current.count - this.offset)
        val count = if (remaining < 0) available else minOf(remaining, available.toLong()).toInt()
        current.bytes.copyInto(buffer, offset, this.offset, this.offset + count)
        this.offset += count
        readPosition += count
        if (remaining >= 0) remaining -= count
        bytesTransferred(count)
        return count
    }

    private fun retryFailedCdn(error: IOException) {
        val active = version ?: return
        if (active.providerAudio != null || !http.qqCdn.failedStream(active.address, error)) return
        // A host change invalidates the extractor and cached ranges, even for matching ETags.
        request?.sharedSource?.invalidate()
        throw AudioChanged()
    }

    override fun getUri(): Uri? = uri
    override fun getResponseHeaders(): Map<String, List<String>> = mime?.let { type ->
        TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER).apply { put("Content-Type", listOf(type)) }
    }.orEmpty()

    override fun close() {
        parts?.close()
        parts = null
        block = null
        offset = 0
        remaining = 0
        mime = null
        if (uri != null) {
            uri = null
            transferEnded()
        }
    }

    private fun logOpenFailure(song: NativeSong, error: Exception) {
        when (error) {
            is ProviderAudioException -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality,
                error.stage.name, "failure-${error.failure.name}", error.httpStatus, error.businessCode)
            is AudioHttpFailure -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality,
                error.stage.name, "http-failure", httpStatus = error.status)
            is NeteasePlayFailure -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality,
                "fantastic-resolve", "failure", httpStatus = error.status)
            is AudioReadFailure -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality,
                error.stage.name, "read-failure")
            is AudioChanged -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality, "entity", "changed")
            is AudioRangeRejected -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality, "range", "rejected")
            else -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality, "data-source", "io-failure")
        }
    }

    private fun logReadFailure(error: IOException) {
        val song = request?.song ?: return
        when (error) {
            is AudioHttpFailure -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality,
                error.stage.name, "http-failure", httpStatus = error.status)
            is AudioReadFailure -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality,
                error.stage.name, "read-failure")
            is AudioChanged -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality, "entity", "changed")
            is AudioRangeRejected -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality, "range", "rejected")
            else -> PlaybackDebugDiagnostics.audio(song.source.name, song.id, song.quality, "read", "io-failure")
        }
    }

    private interface Parts {
        suspend fun next(): Block?
        fun close()
    }

    private class Ranges(
        private val source: NativeSharedAudioSource, private var position: Long, private val end: Long,
    ) : Parts {
        override suspend fun next(): Block? {
            if (position >= end) return null
            val bytes = source.read(position, minOf(RANGE_BYTES.toLong(), end - position).toInt())
            position += bytes.length
            return Block(bytes.bytes, bytes.offset, bytes.offset + bytes.length)
        }

        override fun close() = Unit // A seek closes its reader, not the request-owned source.
    }

    private class DirectRanges(
        private val wire: NativeAudioHttp.Transfer, private val audio: AudioObject, private var position: Long, private val end: Long,
    ) : Parts {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val upcoming = ArrayDeque<Deferred<Block>>(AUDIO_LANES)

        fun fill(lanes: Int = AUDIO_LANES) {
            while (upcoming.size < lanes && position < end) {
                val count = minOf(end - position, RANGE_BYTES.toLong()).toInt()
                val range = AudioRange(position, position + count - 1)
                position += count
                upcoming.addLast(scope.async { Block(wire.readRange(audio, range)) })
            }
        }

        override suspend fun next(): Block? {
            fill()
            val ahead = upcoming.firstOrNull() ?: return null
            val bytes = ahead.await()
            upcoming.removeFirst()
            fill()
            return bytes
        }

        override fun close() {
            scope.cancel()
            upcoming.clear()
        }
    }

    private class Sequential(body: AudioBody, skip: Long, length: Long) : Parts {
        private val channel = Channel<Block>(1)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        init {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    body.use {
                        it.read { input, owner ->
                            var discard = skip
                            val stage = it.address.stage
                            if (discard > 0) {
                                val scratch = ByteArray(32 * 1024)
                                while (discard > 0) {
                                    owner.ensureActive()
                                    val read = input.readAudio(scratch, 0, minOf(discard, scratch.size.toLong()).toInt(), stage)
                                    if (read <= 0) throw outOfRange()
                                    discard -= read
                                }
                            }
                            var left = length
                            var first = true
                            while (left != 0L) {
                                val size = minOf(if (left < 0) Long.MAX_VALUE else left, if (first) 16_384 else FIRST_BYTES.toLong()).toInt()
                                val bytes = ByteArray(size)
                                var offset = 0
                                do {
                                    owner.ensureActive()
                                    val read = input.readAudio(bytes, offset, size - offset, stage)
                                    if (read <= 0) break
                                    offset += read
                                } while (!first && offset < size)
                                if (offset == 0) break
                                channel.send(Block(bytes, count = offset))
                                if (left >= 0) left -= offset
                                first = false
                            }
                            if (left > 0) throw EOFException(BackendText.audioEndedEarly)
                            if (left == 0L) it.cancel() // The DataSpec can end before the origin body does.
                        }
                    }
                    channel.close()
                } catch (error: IOException) {
                    channel.close(error)
                } finally {
                    channel.close()
                }
            }
        }

        override suspend fun next(): Block? = channel.receiveCatching().let {
            it.exceptionOrNull()?.let { error -> throw error }
            it.getOrNull()
        }

        override fun close() {
            scope.cancel()
            channel.cancel()
        }
    }

    private companion object {
        const val FIRST_BYTES = 128 * 1024
        const val RANGE_BYTES = 512 * 1024

        fun outOfRange() = DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)

        fun <T> onLoader(block: suspend CoroutineScope.() -> T): T = try {
            runBlocking(block = block)
        } catch (error: InterruptedException) {
            throw InterruptedIOException(BackendText.audioReadCancelled).apply { initCause(error) }
        }
    }
}
