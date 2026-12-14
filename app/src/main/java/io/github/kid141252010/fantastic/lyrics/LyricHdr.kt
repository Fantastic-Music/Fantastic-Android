package io.github.kid141252010.fantastic.lyrics

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.Gainmap
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.Build
import android.text.StaticLayout
import android.view.Window
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

/** One window request and one set of paints shared by the attached lyric rows on the UI thread. */
internal class LyricHdr @RequiresApi(34) constructor(private val window: Window) {
    private val previousMode = window.colorMode
    private val previousHeadroom = if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom else 0f

    // Match the Android gainmap's full-white default. HWUI scales the gain with available headroom.
    private val white = BitmapShader(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.WHITE)
        val gain = Bitmap.createBitmap(1, 1, Bitmap.Config.ALPHA_8).apply { eraseColor(Color.WHITE) }
        gainmap = Gainmap(gain).apply {
            setRatioMax(WHITE_RATIO, WHITE_RATIO, WHITE_RATIO)
            setDisplayRatioForFullHdr(WHITE_RATIO)
        }
    }, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    private val sweep = ComposeShader(white,
        LinearGradient(0f, 0f, 1f, 0f, Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP),
        PorterDuff.Mode.DST_IN)
    private val transform = Matrix()
    private val tint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP) }

    init {
        window.colorMode = ActivityInfo.COLOR_MODE_HDR
        if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom = WHITE_RATIO
    }

    fun close() {
        if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom = previousHeadroom
        window.colorMode = previousMode
    }

    fun drawLine(canvas: Canvas, layout: StaticLayout, ink: Float) {
        if (ink >= 1f) {
            layout.paint.shader = white
            layout.draw(canvas)
            layout.paint.shader = null
            return
        }
        // Only a fading line needs isolation. Allow for glyphs overhanging the layout bounds.
        val pad = layout.paint.textSize
        val layer = canvas.saveLayer(-pad, -pad, layout.width + pad, layout.height + pad, null)
        layout.draw(canvas)
        tint.shader = white
        tint.alpha = (255 * ink).roundToInt()
        canvas.drawRect(-pad, -pad, layout.width + pad, layout.height + pad, tint)
        canvas.restoreToCount(layer)
    }

    fun tintBand(
        canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float,
        ink: Float, lit: Boolean, bright: Float, frontier: Float,
    ) {
        // SRC_ATOP leaves glyph coverage intact for the normal opacity mask, including retirement.
        if (lit) {
            tint.shader = white
        } else {
            transform.setScale(frontier - bright, 1f)
            transform.postTranslate(bright, 0f)
            sweep.setLocalMatrix(transform)
            tint.shader = sweep
        }
        tint.alpha = (255 * ink).roundToInt()
        canvas.drawRect(left, top, right, bottom, tint)
    }

    private companion object {
        const val WHITE_RATIO = 2f
    }
}
