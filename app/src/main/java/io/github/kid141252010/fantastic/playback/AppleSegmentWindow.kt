package io.github.kid141252010.fantastic.playback

import io.github.kid141252010.fantastic.data.BackendText
import java.io.IOException
import java.util.ArrayDeque
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private object AppleSegmentWindowMemoryBudget {
    const val DOWNLOAD_LIMIT = APPLE_DOWNLOAD_SEGMENT_BUFFER_BYTES
    const val PLAYBACK_LIMIT = 48L * 1024 * 1024
    const val BACKGROUND_LIMIT = 2L * APPLE_ALAC_SEGMENT_BUFFER_BYTES
    private val lock = Any()
    private val changed = MutableStateFlow(0L)
    private val reserved = LongArray(3)

    suspend fun acquire(priority: AppleSegmentPriority, bytes: Long) {
        require(bytes > 0L)
        while (true) {
            val revision = changed.value
            if (tryAcquire(priority, bytes)) return
            changed.first { it != revision }
        }
    }

    fun tryAcquire(priority: AppleSegmentPriority, bytes: Long): Boolean {
        require(bytes > 0L)
        return synchronized(lock) {
            val index = priority.budgetIndex
            val used = reserved[index]
            val limit = priority.budgetLimit
            if (used == 0L && bytes > limit || bytes <= limit && used <= limit - bytes) {
                reserved[index] = Math.addExact(used, bytes)
                true
            } else false
        }
    }

    fun release(priority: AppleSegmentPriority, bytes: Long) {
        if (bytes <= 0L) return
        synchronized(lock) {
            val index = priority.budgetIndex
            reserved[index] = Math.subtractExact(reserved[index], bytes)
            check(reserved[index] >= 0L)
            changed.value = Math.addExact(changed.value, 1L)
        }
    }
}

private val AppleSegmentPriority.budgetIndex: Int
    get() = when (this) {
        AppleSegmentPriority.Playback -> 0
        AppleSegmentPriority.Download -> 1
        AppleSegmentPriority.Background -> 2
    }

private val AppleSegmentPriority.budgetLimit: Long
    get() = when (this) {
        AppleSegmentPriority.Playback -> AppleSegmentWindowMemoryBudget.PLAYBACK_LIMIT
        AppleSegmentPriority.Download -> AppleSegmentWindowMemoryBudget.DOWNLOAD_LIMIT
        AppleSegmentPriority.Background -> AppleSegmentWindowMemoryBudget.BACKGROUND_LIMIT
    }



/** The transport hook fires only on a miss, after validated bytes arrive and before processing. */
internal interface AppleSegmentSource {
    val count: Int
    fun length(index: Int): Long
    fun segment(index: Int): AppleMediaSegment
    fun lookahead(): Int
    fun healthy()
    fun cached(index: Int): Boolean
    fun prioritize(index: Int)
    fun releasePriority(index: Int)
    suspend fun read(index: Int, beforeProcessing: suspend () -> Unit, transportReady: suspend () -> Unit): AppleReplayRead
    fun trace(index: Int, queued: Int, heldBytes: Long, queuedBytes: Long, waitNanos: Long) {}
}

/** Serial consumer, bounded IO producers; the caller supplies its existing supervisor scope. */
internal class AppleSegmentWindow(
    private val source: AppleSegmentSource,
    private val scope: CoroutineScope,
    private val priority: AppleSegmentPriority,
) {
    private class Pending(val index: Int, val length: Long, val result: Deferred<ByteArray>)

    private val queued = ArrayDeque<Pending>()
    private var queuedBytes = 0L
    private var held: ByteArray? = null
    private var heldIndex = -1
    private var heldBytes = 0L
    private var next = 0
    private var urgentIndex = -1
    private var closed = false
    private var delivered = -1
    private var firstDeliveredMs = 0L

    // The consumer owns the deque. Clock samplers only take this lock for a short snapshot;
    // never hold it across IO, suspension, or a memory reservation.
    fun bufferedUntil(positionMs: Long): Long = synchronized(queued) {
        if (delivered < 0 || positionMs < firstDeliveredMs) return@synchronized positionMs
        val current = source.segment(delivered)
        var end = current.startMs + current.durationMs
        for (pending in queued) {
            if (!pending.result.isCompleted || pending.result.isCancelled) break
            val next = source.segment(pending.index)
            if (next.startMs > end) break
            end = next.startMs + next.durationMs
        }
        maxOf(positionMs, end)
    }

    suspend fun read(index: Int): ByteArray {
        val started = System.nanoTime()
        try {
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            check(!closed) { "Apple segment window is closed" }
            if (index !in 0 until source.count) throw IOException(BackendText.appleSegmentFailed(416))
            source.lookahead()
            if (index == heldIndex) {
                val bytes = checkNotNull(held)
                source.healthy()
                return bytes
            }
            if (heldIndex >= 0 && index != heldIndex + 1 || queued.isNotEmpty() && queued.first.index != index) reset()
            else releaseHeld()
            if (queued.isEmpty() && priority == AppleSegmentPriority.Playback) {
                val length = declaredLength(index)
                AppleSegmentWindowMemoryBudget.acquire(priority, length)
                heldBytes = length
                val processed = CompletableDeferred<Unit>()
                next = index + 1
                var retained = false
                try {
                    val read = withContext(Dispatchers.IO) {
                        source.read(index, {}, { if (source.lookahead() > 1) fill(predecessor = processed) })
                    }
                    processed.complete(Unit)
                    val bytes = read.bytes
                    source.healthy()
                    synchronized(queued) { hold(index, bytes) }
                    retained = true
                    // Restarting on replay must not fetch ahead of the available clear audio.
                    if (!read.hit) fill()
                    source.healthy()
                    return bytes
                } catch (error: Throwable) {
                    processed.completeExceptionally(error)
                    throw error
                } finally {
                    if (!retained) releaseHeld()
                }
            }
            if (queued.isEmpty()) {
                next = index
                fill(waitForFirst = true)
            }
            val pending = queued.firstOrNull() ?: throw AppleLocalVerificationFailure(AppleMediaVerifyPoint.WindowEntry)
            val bytes = pending.result.await()
            source.healthy()
            synchronized(queued) {
                queued.removeFirst()
                hold(index, bytes)
            }
            queuedBytes -= pending.length
            setUrgentSegment(queued.peekFirst()?.index ?: -1)
            fill()
            source.healthy()
            return bytes
        } catch (error: Throwable) {
            setUrgentSegment(-1)
            throw error
        } finally {
            source.trace(index, queued.size, heldBytes, queuedBytes, System.nanoTime() - started)
        }
    }

    private fun hold(index: Int, bytes: ByteArray) {
        held = bytes
        heldIndex = index
        heldBytes = declaredLength(index)
        if (priority == AppleSegmentPriority.Playback) {
            if (delivered < 0) firstDeliveredMs = source.segment(index).startMs
            delivered = index
        }
    }

    private fun releaseHeld() {
        if (heldBytes > 0L) AppleSegmentWindowMemoryBudget.release(priority, heldBytes)
        held = null
        heldIndex = -1
        heldBytes = 0L
    }

    private fun setUrgentSegment(index: Int) {
        if (priority != AppleSegmentPriority.Playback || index == urgentIndex) return
        if (urgentIndex >= 0) source.releasePriority(urgentIndex)
        urgentIndex = index
        if (index >= 0) source.prioritize(index)
    }

    private suspend fun fill(waitForFirst: Boolean = false, predecessor: Deferred<*>? = null) {
        currentCoroutineContext().ensureActive()
        scope.coroutineContext.ensureActive()
        val lookahead = source.lookahead()
        val limit = if (priority != AppleSegmentPriority.Playback && held != null) maxOf(1, lookahead - 1) else lookahead
        val targetMs = if (priority == AppleSegmentPriority.Playback) AppleBufferPolicy.targetMs else Long.MAX_VALUE
        val localBufferLimit = when (priority) {
            AppleSegmentPriority.Playback -> AppleBufferPolicy.windowBytes(targetMs)
            AppleSegmentPriority.Download -> APPLE_DOWNLOAD_SEGMENT_BUFFER_BYTES
            AppleSegmentPriority.Background -> APPLE_ALAC_SEGMENT_BUFFER_BYTES
        }
        setUrgentSegment(queued.peekFirst()?.index ?: -1)
        while (next < source.count && queued.size < limit) {
            if (priority == AppleSegmentPriority.Playback) {
                if (source.cached(next)) break
                if (queued.isNotEmpty() && source.segment(next).startMs - source.segment(queued.first.index).startMs >= targetMs) break
            }
            // Wait before creating the flight; a playback consumer must never join a gated producer.
            if (priority == AppleSegmentPriority.Background && AppleBufferPolicy.pauseBackground) {
                if (!waitForFirst || queued.isNotEmpty()) break
                AppleBufferPolicy.awaitBackground()
            }
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            val length = declaredLength(next)
            val occupied = Math.addExact(heldBytes, queuedBytes)
            if (occupied > 0L && (length > localBufferLimit || occupied > localBufferLimit - length)) break
            val index = next
            if (queued.isEmpty()) setUrgentSegment(index)
            if (!AppleSegmentWindowMemoryBudget.tryAcquire(priority, length)) {
                if (!waitForFirst || queued.isNotEmpty()) break
                AppleSegmentWindowMemoryBudget.acquire(priority, length)
            }
            try {
                val newQueuedBytes = Math.addExact(queuedBytes, length)
                val previous = queued.peekLast()?.result ?: predecessor
                val result = scope.async(Dispatchers.IO) {
                    source.read(index, { previous?.await(); Unit }, {}).bytes
                }
                queuedBytes = newQueuedBytes
                synchronized(queued) { queued.addLast(Pending(index, length, result)) }
                next++
            } catch (error: Throwable) {
                AppleSegmentWindowMemoryBudget.release(priority, length)
                throw error
            }
        }
    }

    private fun declaredLength(index: Int): Long {
        val length = source.length(index)
        if (length <= 0L) throw IOException(BackendText.appleSegmentFailed(416))
        return length
    }

    suspend fun reset() {
        withContext(NonCancellable) {
            setUrgentSegment(-1)
            for (pending in queued) pending.result.cancel()
            try {
                for (pending in queued) pending.result.join()
            } finally {
                for (pending in queued) AppleSegmentWindowMemoryBudget.release(priority, pending.length)
                synchronized(queued) {
                    queued.clear()
                    delivered = -1
                }
                queuedBytes = 0L
                releaseHeld()
                next = 0
            }
        }
    }

    suspend fun close() {
        closed = true
        reset()
    }
}
