package io.github.kid141252010.fantastic.data

import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okio.BufferedSource
import okio.buffer
import okio.source

/** Share connections, not cookies or request queues. Library sync must not queue lyrics behind it. */
internal object NeteaseHttp {
    val catalog = OkHttpClient.Builder()
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    val account = catalog.newBuilder()
        .dispatcher(Dispatcher())
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()

    val lyrics by lazy {
        catalog.newBuilder()
            .dispatcher(Dispatcher())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }
}

internal inline fun BufferedSource.readNeteaseBytes(limit: Long, oversize: () -> Nothing): ByteArray {
    if (request(limit + 1)) oversize()
    return readByteArray()
}

/** Payload compression is independent of OkHttp's transparent HTTP gzip handling. */
internal inline fun ByteArray.inflateNeteasePayload(limit: Long, oversize: () -> Nothing): ByteArray {
    if (size < 2 || this[0] != 0x1f.toByte() || this[1] != 0x8b.toByte()) return this
    return GZIPInputStream(ByteArrayInputStream(this)).source().buffer().use { it.readNeteaseBytes(limit, oversize) }
}
