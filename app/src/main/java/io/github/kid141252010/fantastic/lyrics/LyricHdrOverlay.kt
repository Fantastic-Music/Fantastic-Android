package io.github.kid141252010.fantastic.lyrics

import android.graphics.Color
import android.graphics.HardwareBufferRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RenderNode
import android.hardware.DataSpace
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.util.Log
import android.view.SurfaceControl
import android.view.View
import android.view.ViewTreeObserver
import android.window.SurfaceSyncGroup
import androidx.annotation.RequiresApi

/** A non-input child of the window. Only the transparent lyric layer uses extended range. */
@RequiresApi(34)
internal class LyricHdrOverlay(private val list: NativeLyricsView) : ViewTreeObserver.OnPreDrawListener {
    private val layer = SurfaceControl.Builder().setName("Fantastic lyric highlights")
        .setFormat(PixelFormat.RGBA_F16).setOpaque(false).setHidden(true).build()
    private val executor = list.context.mainExecutor
    private val location = IntArray(2)
    private val crop = Rect()
    private val slots = ArrayList<Slot>(3)
    private var pending: SurfaceSyncGroup? = null
    private var closed = false
    private var visible = false
    private var sequence = 0L
    private var attached = false
    val paint = LyricHdr()

    init {
        list.viewTreeObserver.addOnPreDrawListener(this)
    }

    // Join before ViewRoot begins drawing. A cancelled traversal must never hold the window open.
    override fun onPreDraw(): Boolean {
        if (closed || !list.isDirty || pending != null) return true
        val root = list.rootSurfaceControl ?: return true
        if (!attached) {
            val parent = root.buildReparentTransaction(layer) ?: return true
            parent.use {
                it.setLayer(layer, 1).setDataSpace(layer, DataSpace.DATASPACE_SCRGB_LINEAR)
                    .setExtendedRangeBrightness(layer, LyricHdr.GLOW, LyricHdr.GLOW).apply()
            }
            attached = true
        }
        val sync = SurfaceSyncGroup("Fantastic lyrics")
        if (sync.add(root, null)) {
            pending = sync
            executor.execute { if (pending === sync) finishPending() }
        } else {
            sync.markSyncReady()
            hide()
        }
        return true
    }

    private fun finishPending() {
        pending?.markSyncReady()
        pending = null
    }

    fun draw(topFade: Paint, bottomFade: Paint, effects: LyricBlurEffects) {
        val sync = pending ?: return
        pending = null
        val frame = ++sequence
        var submitted = false
        try {
            if (!list.getLocalVisibleRect(crop) || !hasHighlights()) {
                hide(sync)
                return
            }
            val slot = acquire() ?: run {
                hide(sync)
                if (!closed) list.postInvalidateOnAnimation()
                return
            }
            val canvas = slot.node.beginRecording()
            try {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                for (i in 0 until list.childCount) {
                    val row = list.getChildAt(i) as LyricInkView
                    if (row.visibility != View.VISIBLE || row.alpha <= 0f) continue
                    row.drawHighlight(canvas, effects)
                }
                canvas.drawRect(0f, 0f, list.width.toFloat(), list.height.toFloat(), topFade)
                canvas.drawRect(0f, 0f, list.width.toFloat(), list.height.toFloat(), bottomFade)
            } finally {
                slot.node.endRecording()
            }
            list.getLocationInSurface(location)
            val x = location[0].toFloat()
            val y = location[1].toFloat()
            slot.busy = true
            slot.renderer.obtainRenderRequest().setColorSpace(LyricHdr.linear).draw(executor) { result ->
                try {
                    // A skipped frame has no compositor release callback. Keep its producer
                    // fence until the GPU has finished writing, just like a returned buffer.
                    if (closed || frame != sequence) {
                        slot.returnBuffer(result.fence)
                    } else result.fence.use { fence ->
                        if (result.status != HardwareBufferRenderer.RenderResult.SUCCESS) {
                            fail("render status ${result.status}")
                        } else SurfaceControl.Transaction().use { tx ->
                            tx.setPosition(layer, x, y).setCrop(layer, crop)
                                .setBuffer(layer, slot.buffer, fence, slot::release).setVisibility(layer, true)
                            sync.addTransaction(tx)
                            visible = true
                        }
                    }
                } finally {
                    sync.markSyncReady()
                }
            }
            submitted = true
        } finally {
            if (!submitted) sync.markSyncReady()
        }
    }

    private fun hasHighlights(): Boolean {
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i) as LyricInkView
            if (row.hasHighlight && row.visibility == View.VISIBLE && row.alpha > 0f &&
                row.y < crop.bottom && row.y + row.height > crop.top) return true
        }
        return false
    }

    private fun acquire(): Slot? {
        for (slot in slots) if (slot.available()) return slot
        if (slots.size >= 3) return null
        val buffer = try {
            HardwareBuffer.create(list.width, list.height, HardwareBuffer.RGBA_FP16, 1,
                HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
                    HardwareBuffer.USAGE_COMPOSER_OVERLAY)
        } catch (error: IllegalArgumentException) {
            fail(error.message.orEmpty())
            return null
        }
        return Slot(buffer).also { slots.add(it) }
    }

    fun clear() {
        sequence++
        hide()
    }

    private fun hide(sync: SurfaceSyncGroup? = null) {
        if (!visible) return
        SurfaceControl.Transaction().use { tx ->
            tx.setVisibility(layer, false).setBuffer(layer, null)
            if (sync == null) tx.apply() else sync.addTransaction(tx)
        }
        visible = false
    }

    private fun fail(reason: String) {
        Log.w("FantasticLyrics", "HDR layer unavailable, using SDR: $reason")
        list.disableHdrLayer()
    }

    fun close() {
        closed = true
        list.viewTreeObserver.removeOnPreDrawListener(this)
        finishPending()
        SurfaceControl.Transaction().use { it.setVisibility(layer, false).reparent(layer, null).apply() }
        layer.release()
        for (slot in slots) slot.close()
        slots.clear()
    }

    private inner class Slot(val buffer: HardwareBuffer) {
        val node = RenderNode("Lyric highlights").apply { setPosition(0, 0, buffer.width, buffer.height) }
        val renderer = HardwareBufferRenderer(buffer).apply { setContentRoot(node) }
        var busy = false
        private var releaseFence: SyncFence? = null

        fun release(fence: SyncFence) {
            executor.execute { returnBuffer(fence) }
        }

        fun returnBuffer(fence: SyncFence) {
            if (closed) {
                fence.close()
                return
            }
            releaseFence = fence
            busy = false
        }

        fun available(): Boolean {
            if (busy) return false
            val fence = releaseFence ?: return true
            if (fence.isValid && fence.signalTime == SyncFence.SIGNAL_TIME_PENDING) return false
            fence.close()
            releaseFence = null
            return true
        }

        fun close() {
            releaseFence?.close()
            renderer.close()
            buffer.close()
        }
    }
}
