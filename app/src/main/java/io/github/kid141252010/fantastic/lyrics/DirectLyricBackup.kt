package io.github.kid141252010.fantastic.lyrics

import android.os.SystemClock
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 一次原平台请求。服务端兜底可沿用本次返回的起唱时间，不再重复请求 QRC。 */
internal class DirectLyricBackup(
    private val qq: QqLyricClient,
    private val ncm: Lazy<NeteaseLyricClient>,
    private val diagnostic: (String) -> Unit,
) {
    var qqStartTs: Long? = null
        private set

    suspend fun fetchLyric(track: Track): ParsedLyrics? {
        val platform = track.source.mediaPrefix
        var requestMs = 0L
        var parseMs = 0L
        val song = try {
            when (track.source) {
                Source.QQ -> {
                    val started = SystemClock.elapsedRealtime()
                    val payload = qq.lyric(track.id)
                    qqStartTs = payload.startTs
                    requestMs = SystemClock.elapsedRealtime() - started
                    val parseStarted = SystemClock.elapsedRealtime()
                    val song = parseQq(payload)
                    parseMs = SystemClock.elapsedRealtime() - parseStarted
                    if (song != null || payload.qrc == null) song else {
                        // 正常 QRC 一次取齐；仅解析失败后才补取逐行文本。
                        val fallbackStart = SystemClock.elapsedRealtime()
                        val fallback = qq.lyric(track.id, qrc = false)
                        if (qqStartTs == null) qqStartTs = fallback.startTs
                        val fallbackParse = SystemClock.elapsedRealtime()
                        requestMs += fallbackParse - fallbackStart
                        parseQq(fallback).also { parseMs += SystemClock.elapsedRealtime() - fallbackParse }
                    }
                }
                Source.Netease -> {
                    val started = SystemClock.elapsedRealtime()
                    val payload = ncm.value.lyric(track.id)
                    requestMs = SystemClock.elapsedRealtime() - started
                    val parseStarted = SystemClock.elapsedRealtime()
                    parseNcm(payload).also { parseMs = SystemClock.elapsedRealtime() - parseStarted }
                }
                Source.Apple -> null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: DirectLyricFailure) {
            diagnostic(BackendText.lyricDirectFailed(platform, failure.stage, failure.kind.name))
            null
        } catch (error: Exception) {
            diagnostic(BackendText.lyricDirectFailedOther(platform, "lyric"))
            null
        } ?: return null
        if (song.lines.isEmpty()) return null
        val chars = song.lines.sumOf { it.main.text.length }
        return ParsedLyrics("${platform}Direct", song, requestMs, parseMs, chars)
    }

    private suspend fun parseQq(payload: QqLyricPayload): LyricSong? = parseOnWorker {
        val romans = payload.romanization?.let(QrcCodec::unwrapEnvelope)
        val translations = payload.translation?.let(QrcCodec::unwrapEnvelope)
        if (payload.qrc != null) {
            val metadata = QrcMetadata(payload.startTs, romans, translations)
            val song = QrcCodec.parseMainLyrics(payload.qrc, metadata)
            if (song.lines.isNotEmpty()) return@parseOnWorker song.toLyricSong()
        }
        val text = payload.lrc ?: payload.qrc ?: return@parseOnWorker null
        val parsed = parseNativeTimedText(QrcCodec.unwrapEnvelope(text), word = false)
        if (parsed.lines.isEmpty()) return@parseOnWorker null
        applyQrcAnnotations(parsed.lines, romans, translations)
        parsed.toLyricSong()
    }

    private suspend fun parseNcm(payload: NeteaseLyricPayload): LyricSong? = parseOnWorker {
        val parsed = when {
            !payload.yrc.isNullOrBlank() -> parseNativeTimedText(payload.yrc, word = true)
            !payload.lrc.isNullOrBlank() -> parseNativeTimedText(payload.lrc, word = false)
            else -> return@parseOnWorker null
        }
        if (parsed.lines.isEmpty()) return@parseOnWorker null
        val annotations = buildJsonObject {
            payload.translation?.let { put("rawTransText", it) }
            payload.romanization?.let { put("rawRomaText", it) }
        }
        applyTimedTextAnnotations(parsed, annotations)
        parsed.toLyricSong()
    }

    private suspend fun parseOnWorker(block: suspend () -> LyricSong?): LyricSong? = withTimeout(PARSE_TIMEOUT_MS) {
        withContext(Dispatchers.Default) { block()?.also { LyricTextWrapEngine.prepare(it) } }
    }

    private companion object {
        const val PARSE_TIMEOUT_MS = 5_000L
    }
}
