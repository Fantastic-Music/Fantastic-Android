package io.github.kid141252010.fantastic.playback
import io.github.kid141252010.fantastic.data.BackendText

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One source-owned window survives Media3's per-resource DataSource.close(). */
internal class AppleMedia3Segments(private val source: AppleSegmentSource) {
    private class Generation(source: AppleSegmentSource) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val mutex = Mutex()
        private val window = AppleSegmentWindow(source, scope, AppleSegmentPriority.Playback)

        fun bufferedUntil(positionMs: Long): Long = window.bufferedUntil(positionMs)

        suspend fun read(index: Int): ByteArray {
            val pending = scope.async {
                mutex.withLock {
                    try { window.read(index) }
                    catch (cancelled: CancellationException) { window.reset(); throw cancelled }
                }
            }
            try { return pending.await() } finally { pending.cancel() }
        }

        fun close() {
            scope.cancel()
            // Native work already inside Binder must finish before its reservation is released.
            CoroutineScope(Dispatchers.IO).launch { mutex.withLock { window.close() } }
        }
    }

    @Volatile private var generation: Generation? = Generation(source)

    suspend fun read(index: Int): ByteArray =
        (generation ?: throw CancellationException("apple_media_source_closed")).read(index)

    fun bufferedUntil(positionMs: Long): Long = generation?.bufferedUntil(positionMs) ?: positionMs

    @Synchronized
    fun seek() {
        val previous = generation ?: return
        generation = Generation(source)
        previous.close()
    }

    @Synchronized
    fun close() {
        val previous = generation ?: return
        generation = null
        previous.close()
    }
}

/** Virtual HLS resources; Widevine media fragments remain encrypted until Media3 applies DRM. */
@UnstableApi
internal class AppleNativeDataSource(
    context: Context,
    private val decrypt: AppleNativeDecrypt,
    private val track: AppleResolvedTrack,
    private val requestId: Long,
    private val segments: AppleMedia3Segments,
) : BaseDataSource(true) {
    private var scope: CoroutineScope? = null
    private var uri: Uri? = null
    private var data: ByteArray? = null
    private var offset = 0
    private var remaining = 0L
    private var contentType = "application/octet-stream"

    override fun open(dataSpec: DataSpec): Long {
        check(uri == null)
        transferInitializing(dataSpec)
        if (dataSpec.uri.scheme != "apple-native") throw IOException(BackendText.appleMediaUriInvalid)
        val host = dataSpec.uri.host?.toLongOrNull()
        if (host != requestId) throw IOException(BackendText.applePlaylistExpired)
        val bytes = when {
            dataSpec.uri.encodedPath == "/playlist.m3u8" -> {
                contentType = "application/vnd.apple.mpegurl"
                if (track.variant.widevine) decrypt.generatedWidevinePlaylist(track, requestId) else decrypt.generatedPlaylist(track, requestId)
            }
            dataSpec.uri.encodedPath == "/init" -> {
                contentType = "video/mp4"
                await { decrypt.fetchInit(track) }
            }
            dataSpec.uri.encodedPath?.startsWith("/segment/") == true -> {
                contentType = "video/mp4"
                val index = dataSpec.uri.lastPathSegment?.toIntOrNull() ?: throw IOException(BackendText.appleSegmentUriInvalid)
                await { segments.read(index) }
            }
            else -> throw IOException(BackendText.appleSegmentUriInvalid)
        }
        if (dataSpec.position > bytes.size) throw EOFException(BackendText.appleSegmentOutOfBounds)
        val available = bytes.size.toLong() - dataSpec.position
        val length = if (dataSpec.length >= 0) minOf(available, dataSpec.length) else available
        if (dataSpec.length >= 0 && length != dataSpec.length) throw EOFException(BackendText.appleSegmentLengthMismatch)
        data = bytes
        offset = dataSpec.position.toInt()
        remaining = length
        uri = dataSpec.uri
        transferStarted(dataSpec)
        return length
    }

    private fun <T> await(block: suspend () -> T): T {
        val current = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope = it }
        return runBlocking { current.async { block() }.await() }
    }

    override fun read(buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        if (length == 0) return 0
        val bytes = data ?: return C.RESULT_END_OF_INPUT
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count = minOf(length.toLong(), remaining, (bytes.size - offset).toLong()).toInt()
        if (count <= 0) return C.RESULT_END_OF_INPUT
        bytes.copyInto(buffer, bufferOffset, offset, offset + count)
        offset += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun getResponseHeaders(): Map<String, List<String>> = mapOf("Content-Type" to listOf(contentType))

    override fun close() {
        data = null
        offset = 0
        remaining = 0
        scope?.cancel()
        scope = null
        if (uri != null) {
            uri = null
            transferEnded()
        }
    }
}
