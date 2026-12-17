package io.github.kid141252010.fantastic.lyrics
import io.github.kid141252010.fantastic.data.BackendText

import android.content.Context
import android.util.Log
import coil3.disk.DiskCache
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Path.Companion.toOkioPath

@Serializable
internal data class CachedLyrics(val source: String, val song: LyricSong, val qrcPolicy: Int = 0)

/** Stores the complete parsed song, including the timing and annotation data used by the renderer. */
internal class LyricsCache(context: Context) {
    private val directory = File(context.cacheDir, "lyrics-v3")
    private val disk by lazy {
        DiskCache.Builder().directory(directory.toOkioPath()).maxSizeBytes(MAX_BYTES).build()
    }

    suspend fun find(key: String): CachedLyrics? = withContext(Dispatchers.IO) {
        try {
            val snapshot = disk.openSnapshot(key) ?: return@withContext null
            val cached = snapshot.use {
                val size = disk.fileSystem.metadata(it.data).size ?: 0L
                if (size !in 1L..MAX_DOCUMENT_BYTES) throw IOException(BackendText.lyricsCacheLengthInvalid)
                disk.fileSystem.read(it.data) { json.decodeFromString<CachedLyrics>(readUtf8(size)) }
            }
            if (cached.isQq && cached.qrcPolicy != QRC_POLICY) return@withContext null
            if (cached.song.lines.isNotEmpty()) {
                withContext(Dispatchers.Default) { LyricTextWrapEngine.prepare(cached.song) }
                return@withContext cached
            }
            disk.remove(key)
        } catch (error: Exception) {
            if (error !is IOException && error !is IllegalArgumentException) throw error
            try { disk.remove(key) } catch (_: IOException) { }
        }
        null
    }

    suspend fun store(key: String, lyrics: CachedLyrics) = withContext(Dispatchers.IO) {
        if (lyrics.song.lines.isEmpty()) return@withContext
        val current = if (lyrics.isQq) lyrics.copy(qrcPolicy = QRC_POLICY) else lyrics
        val data = json.encodeToString(current).encodeToByteArray()
        if (data.size.toLong() > MAX_DOCUMENT_BYTES) return@withContext
        try {
            val editor = disk.openEditor(key) ?: return@withContext
            try {
                disk.fileSystem.write(editor.metadata) { }
                disk.fileSystem.write(editor.data) { write(data) }
            } catch (error: IOException) {
                editor.abort()
                throw error
            }
            editor.commit()
        } catch (error: IOException) {
            Log.d("FantasticLyrics", "无法写入歌词缓存", error)
        }
    }

    private companion object {
        // Older lyrics-v3 entries also stored a per-line narrow flag.
        val json = Json { ignoreUnknownKeys = true }
        const val QRC_POLICY = 1
        val CachedLyrics.isQq get() = source == "qq" || source == "qqDirect"
        const val MAX_BYTES = 16L * 1024 * 1024
        const val MAX_DOCUMENT_BYTES = 4L * 1024 * 1024
    }
}
