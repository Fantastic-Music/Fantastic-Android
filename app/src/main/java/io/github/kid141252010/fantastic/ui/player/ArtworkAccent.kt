package io.github.kid141252010.fantastic.ui.player

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import kotlin.math.abs

/**
 * Accent colour of a cover frame: a saturation-weighted mean.
 * Greys, deep shadows and blown highlights barely contribute, so the result keeps the
 * hue a viewer would call the cover's own colour instead of its average luminance.
 */
internal object ArtworkAccent {
    private const val Samples = 48

    fun of(bitmap: Bitmap): Color? {
        if (bitmap.width <= 0 || bitmap.height <= 0) return null
        val small = if (bitmap.width > Samples || bitmap.height > Samples) {
            Bitmap.createScaledBitmap(bitmap, Samples, Samples, true)
        } else bitmap
        val width = small.width
        val height = small.height
        val pixels = IntArray(width * height)
        small.getPixels(pixels, 0, width, 0, 0, width, height)
        if (small !== bitmap) small.recycle()

        var red = 0f
        var green = 0f
        var blue = 0f
        var total = 0f
        var plainRed = 0f
        var plainGreen = 0f
        var plainBlue = 0f
        var count = 0
        for (pixel in pixels) {
            if (pixel ushr 24 < 128) continue
            val r = (pixel ushr 16 and 255) / 255f
            val g = (pixel ushr 8 and 255) / 255f
            val b = (pixel and 255) / 255f
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            val saturation = if (max > 0f) (max - min) / max else 0f
            val weight = saturation * saturation * (1f - abs(max - .6f)).coerceAtLeast(0f)
            red += r * weight
            green += g * weight
            blue += b * weight
            total += weight
            plainRed += r
            plainGreen += g
            plainBlue += b
            count++
        }
        if (count == 0) return null
        // A fully desaturated cover still needs a colour; fall back to the plain mean.
        return if (total > 1e-3f) {
            Color(red / total, green / total, blue / total)
        } else {
            Color(plainRed / count, plainGreen / count, plainBlue / count)
        }
    }
}
