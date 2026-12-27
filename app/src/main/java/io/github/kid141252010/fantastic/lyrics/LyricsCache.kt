package io.github.kid141252010.fantastic.lyrics
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.playback.mediaId

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import coil3.disk.DiskCache
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.encodeUtf8
import okio.Path.Companion.toOkioPath

@Serializable
internal data class CachedLyrics(
    val source: String,
    val song: LyricSong,
    val qrcPolicy: Int = 0,
    val savedAt: Long = 0L,
    val candidateKey: String? = null,
)

// 旧版直连缓存可能是按歌名搜到的另一份录音；仅接受能核对原平台 ID 的结果。
private fun CachedLyrics.matches(track: Track): Boolean = when (source) {
    "1412" -> true
    "apple", "AMLL" -> track.source == Source.Apple
    "qq" -> track.source == Source.QQ
    "ncm" -> track.source == Source.Netease
    "qqDirect" -> track.source == Source.QQ && candidateKey == track.mediaId
    "ncmDirect" -> track.source == Source.Netease && candidateKey == track.mediaId
    else -> false
}

/** Stores the complete parsed song, including the timing and annotation data used by the renderer. */
internal class LyricsCache(context: Context, private val retained: (String) -> Boolean) {
    private val offline = File(context.noBackupFilesDir, "offline-lyrics")
    private val files = Mutex()
    private val directory = File(context.cacheDir, "lyrics-v3")
    private val disk by lazy {
        DiskCache.Builder().directory(directory.toOkioPath()).maxSizeBytes(MAX_BYTES).build()
    }

    private fun file(fileId: String, key: String) =
        AtomicFile(File(File(offline, fileId), "id-" + key.encodeUtf8().sha256().hex()))

    // The startup pass only checks presence; validate and repair the document on playback.
    suspend fun hasDownload(key: String, fileId: String): Boolean = withContext(Dispatchers.IO) {
        file(fileId, key).baseFile.length() in 1L..MAX_DOCUMENT_BYTES
    }

    suspend fun remove(fileId: String) = withContext(Dispatchers.IO) {
        files.withLock { if (!retained(fileId)) File(offline, fileId).deleteRecursively() }
    }

    suspend fun prune() = withContext(Dispatchers.IO) {
        files.withLock {
            offline.listFiles()?.forEach { if (!retained(it.name)) it.deleteRecursively() }
        }
    }

    suspend fun find(key: String, track: Track, fileId: String? = null): CachedLyrics? = withContext(Dispatchers.IO) {
        if (fileId != null) {
            val saved = files.withLock {
                // 只在首次读取旧下载时校验并迁移，之后启动补词仍只需检查文件长度。
                val target = file(fileId, key)
                val entry = if (target.baseFile.exists()) target else AtomicFile(
                    File(target.baseFile.parentFile, target.baseFile.name.removePrefix("id-")),
                )
                try {
                    entry.openRead().use { input ->
                        if (input.channel.size() !in 1L..MAX_DOCUMENT_BYTES) throw IOException(BackendText.lyricsCacheLengthInvalid)
                        json.decodeFromString<CachedLyrics>(input.readBytes().decodeToString())
                            .takeIf { it.valid && it.matches(track) }
                    }?.also {
                        if (entry !== target) entry.baseFile.renameTo(target.baseFile)
                    }
                } catch (_: FileNotFoundException) {
                    null
                } catch (error: Exception) {
                    if (error !is IOException && error !is IllegalArgumentException) throw error
                    Log.d("FantasticLyrics", "无法读取离线歌词", error)
                    null
                }
            }
            return@withContext saved
        }
        try {
            val snapshot = disk.openSnapshot(key) ?: return@withContext null
            val cached = snapshot.use {
                val size = disk.fileSystem.metadata(it.data).size ?: 0L
                if (size !in 1L..MAX_DOCUMENT_BYTES) throw IOException(BackendText.lyricsCacheLengthInvalid)
                disk.fileSystem.read(it.data) { json.decodeFromString<CachedLyrics>(readUtf8(size)) }
            }
            if (cached.valid && cached.matches(track)) return@withContext cached
            disk.remove(key)
        } catch (error: Exception) {
            if (error !is IOException && error !is IllegalArgumentException) throw error
            try { disk.remove(key) } catch (_: IOException) { }
        }
        null
    }

    suspend fun store(
        key: String,
        lyrics: CachedLyrics,
        fileId: String? = null,
        onlyIfMissing: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        if (lyrics.song.lines.isEmpty()) return@withContext
        val current = if (lyrics.isQq) lyrics.copy(qrcPolicy = QRC_POLICY) else lyrics
        val data = json.encodeToString(current).encodeToByteArray()
        if (data.size.toLong() > MAX_DOCUMENT_BYTES) return@withContext
        try {
            if (fileId != null) {
                files.withLock {
                    if (!retained(fileId)) return@withLock
                    val entry = file(fileId, key)
                    if (onlyIfMissing && entry.baseFile.isFile) return@withLock
                    val stream = entry.startWrite()
                    try {
                        stream.write(data)
                        entry.finishWrite(stream)
                    } catch (error: IOException) {
                        entry.failWrite(stream)
                        throw error
                    }
                }
                return@withContext
            }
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
        val CachedLyrics.valid get() = song.lines.isNotEmpty() && (!isQq || qrcPolicy == QRC_POLICY)
        const val MAX_BYTES = 16L * 1024 * 1024
        const val MAX_DOCUMENT_BYTES = 4L * 1024 * 1024
    }
}
