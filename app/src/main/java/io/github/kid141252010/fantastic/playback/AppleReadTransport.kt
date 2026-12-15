package io.github.kid141252010.fantastic.playback

import android.os.SystemClock
import io.github.kid141252010.fantastic.NetworkCoordinator
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request

internal class AppleRouteChanged : IOException(BackendText.wrapperRequestFailed)

/** Only read-only playlists have no retry loop of their own. Never wrap templates or licenses here. */
internal suspend fun <T> applePlaylistRead(read: suspend (urgent: Boolean) -> T): T {
    var changes = 0
    while (true) {
        try {
            return read(changes == 0)
        } catch (changed: AppleRouteChanged) {
            if (++changes > 2) throw changed
        }
    }
}

internal class AppleReadProgress {
    @Volatile var lastByteMs = SystemClock.elapsedRealtime()
        private set
    fun advanced() { lastByteMs = SystemClock.elapsedRealtime() }
}

/** Cancel the socket, not the continuation: a retry must never race the old callback writing its range. */
internal suspend fun <T> appleReadOnce(
    base: OkHttpClient,
    request: Request,
    urgent: Boolean,
    playbackAttempt: Int? = null,
    freshConnection: Boolean = false,
    read: suspend (Call, AppleReadProgress?) -> T,
): T = coroutineScope {
    val epoch = NetworkCoordinator.awaitRoute(urgent)
    val routed = NetworkCoordinator.client(base)
    val client = if (!freshConnection) routed else routed.newBuilder()
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
    val call = client.newCall(request)
    val started = SystemClock.elapsedRealtime()
    val routeWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
        NetworkCoordinator.awaitChange(epoch)
        call.cancel()
    }
    val progress = if (playbackAttempt == null) null else AppleReadProgress()
    val watchdog = if (playbackAttempt != null && progress != null) launch {
        while (true) {
            val idle = SystemClock.elapsedRealtime() - progress.lastByteMs
            val remaining = AppleBufferPolicy.idleTimeoutMs(playbackAttempt) - idle
            if (remaining <= 0) {
                AppleBufferPolicy.slowRead()
                PlaybackDebugDiagnostics.timing("apple-range-idle", idle)
                call.cancel()
                break
            }
            delay(minOf(remaining, 1_000L))
        }
    } else null
    try {
        val result = read(call, progress)
        if (playbackAttempt != null && playbackAttempt > 0) {
            PlaybackDebugDiagnostics.timing("apple-range-restored", SystemClock.elapsedRealtime() - started)
        }
        result
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        if (error is AppleLocalVerificationFailure || error is AppleMediaHttpFailure) throw error
        if (epoch != NetworkCoordinator.epoch) {
            PlaybackDebugDiagnostics.timing("apple-route-interrupted", SystemClock.elapsedRealtime() - started)
            throw AppleRouteChanged()
        }
        if (call.isCanceled() && progress != null) throw SocketTimeoutException(BackendText.wrapperRequestFailed)
        throw error
    } finally {
        routeWatcher.cancel()
        watchdog?.cancel()
    }
}
