package io.github.kid141252010.fantastic.fonts

import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import java.io.File
import java.io.FileInputStream
import java.nio.channels.FileChannel
import kotlinx.serialization.Serializable

@Serializable
internal data class FontPack(val schema: Int, val version: Long, val count: Int, val fonts: List<FontSpec>)

@Serializable
internal data class FontSpec(val file: String, val bytes: Long, val sha256: String, val faces: List<Int> = emptyList())

internal sealed interface FontState {
    data object Checking : FontState
    data class Preparing(val percent: Int) : FontState
    data class Ready(val snapshot: FontSnapshot) : FontState
    data class NeedsFull(val freshInstall: Boolean) : FontState
    data class Failed(val insufficientSpace: Boolean) : FontState
}

/** Only publish after every required face was built. No font I/O during composition or lyric layout. */
internal class FontSnapshot private constructor(
    val generation: Long,
    val sources: Map<String, Font>,
    val collections: Map<String, FontFamily>,
    val pingfang: PingFangFont?,
) {
    companion object {
        val System = FontSnapshot(0, emptyMap(), emptyMap(), null)

        fun load(pack: FontPack, objectFile: (FontSpec) -> File): FontSnapshot {
            val sources = mutableMapOf<String, Font>()
            val collections = mutableMapOf<String, FontFamily>()
            var pingfang: PingFangFont? = null
            for (spec in pack.fonts) {
                val file = objectFile(spec)
                if (spec.faces.isEmpty()) {
                    sources[spec.file] = Font.Builder(file).build()
                    continue
                }
                val buffer = FileInputStream(file).use { input ->
                    input.channel.map(FileChannel.MapMode.READ_ONLY, 0, spec.bytes)
                }
                if (spec.file == "pingfang_ui_vf.ttc") {
                    pingfang = PingFangFont(buffer, spec.faces)
                } else {
                    fun face(index: Int) = Font.Builder(buffer).setTtcIndex(index).build()
                    val builder = FontFamily.Builder(face(spec.faces.first()))
                    for (i in 1 until spec.faces.size) builder.addFont(face(spec.faces[i]))
                    collections[spec.file] = builder.build()
                }
            }
            return FontSnapshot(pack.version, sources, collections, requireNotNull(pingfang))
        }
    }
}
