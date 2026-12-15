package io.github.kid141252010.fantastic.playback

import android.content.ComponentCallbacks2
import android.os.SystemClock
import io.github.kid141252010.fantastic.NetworkCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** One service player controls bandwidth. Never suspend a producer already shared with playback. */
internal object AppleBufferPolicy {
    private const val MIB = 1024L * 1024L
    private val paused = MutableStateFlow(false)
    private var owner: Any? = null
    @Volatile private var pressureUntil = 0L
    @Volatile private var slowUntil = 0L
    @Volatile private var ahead = 0L

    val targetMs: Long
        get() {
            val runtime = Runtime.getRuntime()
            val remaining = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
            val now = SystemClock.elapsedRealtime()
            return when {
                now < pressureUntil || remaining < 48 * MIB -> 15_000L
                NetworkCoordinator.frequentVpn -> 60_000L
                NetworkCoordinator.unstable || now < slowUntil -> 45_000L
                else -> 30_000L
            }
        }

    fun windowBytes(targetMs: Long): Long = when (targetMs) {
        15_000L -> 16 * MIB
        30_000L -> 24 * MIB
        else -> 32 * MIB
    }

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            pressureUntil = SystemClock.elapsedRealtime() + 60_000L
        }
    }

    val pauseBackground: Boolean get() = paused.value
    suspend fun awaitBackground() { paused.first { !it } }

    // Main-thread publications only. An old engine's teardown cannot release a new player's gate.
    fun update(owner: Any, aheadMs: Long?, stalled: Boolean) {
        if (aheadMs == null) {
            clear(owner)
            return
        }
        this.owner = owner
        ahead = if (stalled) 0L else aheadMs.coerceAtLeast(0L)
        applyLimits(ahead)
    }

    fun clear(owner: Any) {
        if (this.owner !== owner) return
        this.owner = null
        ahead = 0L
        applyLimits(Long.MAX_VALUE)
    }

    private fun applyLimits(readyMs: Long) {
        val limit = when {
            readyMs < 10_000 -> 1
            readyMs < 30_000 -> 4
            else -> APPLE_RANGE_REQUESTS_BACKGROUND_MAX
        }
        appleRangeAdmission.setNonPlaybackLimit(limit)
        paused.value = readyMs < 10_000
    }

    fun slowRead() { slowUntil = SystemClock.elapsedRealtime() + 60_000L }

    // A later attempt tolerates a slow but functioning path. Forward progress resets the timer.
    fun idleTimeoutMs(attempt: Int): Long = ((ahead / 2).coerceIn(4_000L, 15_000L) shl attempt).coerceAtMost(30_000L)
}
