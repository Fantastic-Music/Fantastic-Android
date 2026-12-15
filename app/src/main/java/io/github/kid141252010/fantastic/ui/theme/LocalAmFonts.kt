package io.github.kid141252010.fantastic.ui.theme

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.util.Log
import android.util.TypedValue
import java.io.IOException
import java.util.Locale
import io.github.kid141252010.fantastic.fonts.FontSnapshot
import io.github.kid141252010.fantastic.fonts.PingFangFont
import kotlin.math.roundToInt

/** Both flavors render from the same verified process snapshot. */
internal object LocalAmFonts {
    private const val typefaceCacheSize = 128
    private val cjkCollections = arrayOf("hiragino_sans.ttc", "apple_sd_gothic_neo.ttc")
    private data class TypefaceKey(val generation: Long, val style: Long)
    private val typefaces = FontCache<TypefaceKey, Typeface?>(typefaceCacheSize)
    private val fallbackFiles = arrayOf(
        "sf_armenian.ttf", "sf_georgian.ttf", "sf_hebrew.ttf", "sf_bangla.ttf",
        "sf_devanagari.ttf", "sf_gujarati.ttf", "sf_gurmukhi.ttf", "sf_kannada.ttf",
        "sf_malayalam.ttf", "sf_odia.ttf", "sf_tamil.ttf", "sf_telugu.ttf", "sf_arabic.ttf",
    )

    private class FontCache<K, T>(private val limit: Int) : LinkedHashMap<K, T>(limit, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, T>?): Boolean = size > limit
    }

    fun resolvedWeight(weight: Int): Int = when (weight) {
        500 -> 510
        600 -> 590
        900 -> 1000
        else -> weight
    }

    @Synchronized
    fun typeface(
        context: Context, sizeSp: Float, weight: Int, snapshot: FontSnapshot,
        rounded: Boolean = false, exactWeight: Boolean = false,
    ): Typeface? {
        val pingfang = snapshot.pingfang ?: return null
        val primary = if (rounded) "sf_pro_rounded_android_ui.ttf" else "sf_pro_android_ui.ttf"

        val metrics = context.resources.displayMetrics
        val opticalSize = (TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, metrics) /
            metrics.density).roundToInt().coerceAtLeast(1)
        val resolvedWeight = if (exactWeight) weight else resolvedWeight(weight)
        val locale = context.resources.configuration.locales[0]
        val nastaliq = locale.language == "ur"
        val cjkIndex = cjkFamilyIndex(locale)
        val key = TypefaceKey(snapshot.generation,
            (opticalSize.toLong() shl 15) or (resolvedWeight.toLong() shl 5) or
                ((cjkIndex + 1L) shl 2) or (if (rounded) 1L else 0L) or (if (nastaliq) 2L else 0L))
        val cached = typefaces[key]
        // Cache failed loads too; otherwise every recomposition would retry the same invalid font.
        if (cached != null || typefaces.containsKey(key)) return cached

        val variations = "'wght' $resolvedWeight, 'opsz' $opticalSize"
        val typeface = try {
            buildFallbackChain(primary, variations, resolvedWeight, rounded, nastaliq, cjkIndex, snapshot, pingfang)
        } catch (error: IOException) {
            Log.w("LocalAmFonts", "Cannot load local font $primary; using Android fonts.", error)
            null
        } catch (error: RuntimeException) {
            Log.w("LocalAmFonts", "Invalid local font $primary; using Android fonts.", error)
            null
        }
        typefaces.put(key, typeface)
        return typeface
    }

    // Apple Pages' CJK recommendation: PingFang SC/TC/HK, Hiragino Sans and Apple SD Gothic Neo.
    private fun cjkFamilyIndex(locale: Locale): Int = when {
        locale.language == "ja" -> 3
        locale.language == "ko" -> 4
        locale.language != "zh" || locale.script == "Hans" -> 0
        locale.country == "HK" || locale.country == "MO" -> 2
        locale.country == "TW" || locale.script == "Hant" -> 1
        else -> 0
    }

    private fun buildFallbackChain(
        primary: String, variations: String,
        weight: Int, rounded: Boolean, nastaliq: Boolean, cjkIndex: Int, snapshot: FontSnapshot,
        pingfang: PingFangFont,
    ): Typeface {
        fun family(file: String, variable: Boolean = true): FontFamily {
            val source = snapshot.sources.getValue(file)
            val font = if (variable) {
                Font.Builder(source).setWeight(weight).setFontVariationSettings(variations).build()
            } else source
            return FontFamily.Builder(font).build()
        }

        val builder = Typeface.CustomFallbackBuilder(family(primary))
        fun addCjk(index: Int) {
            if (index in 0..2) {
                builder.addCustomFallback(pingfang.family(index, weight))
            } else {
                builder.addCustomFallback(snapshot.collections.getValue(cjkCollections[index - 3]))
            }
        }
        if (cjkIndex == 3 || cjkIndex == 4) addCjk(cjkIndex)
        addCjk(if (cjkIndex in 0..2) cjkIndex else 0)
        if (cjkIndex != 3) addCjk(3)
        if (cjkIndex != 4) addCjk(4)
        for (file in fallbackFiles) {
            if (nastaliq && file == "sf_arabic.ttf") continue
            val selected = if (rounded) when (file) {
                "sf_armenian.ttf" -> "sf_armenian_rounded.ttf"
                "sf_georgian.ttf" -> "sf_georgian_rounded.ttf"
                "sf_hebrew.ttf" -> "sf_hebrew_rounded.ttf"
                "sf_arabic.ttf" -> "sf_arabic_rounded.ttf"
                else -> file
            } else file
            builder.addCustomFallback(family(selected))
        }
        if (nastaliq) {
            val selected = if (weight == 700) "noto_nastaliq_urdu_ui_bold.ttf" else "noto_nastaliq_urdu_ui.ttf"
            builder.addCustomFallback(family(selected, variable = false))
        }
        return builder.setStyle(FontStyle(weight, FontStyle.FONT_SLANT_UPRIGHT))
            .setSystemFallback("sans-serif")
            .build()
    }
}
