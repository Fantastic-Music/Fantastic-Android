package io.github.kid141252010.fantastic.lyrics

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** QRC 密文解密，以及原始 QRC 文本到主歌词的解析。 */
internal object QrcCodec {
    private val KEY = "!@#)(*$%123ZXC!@!@#)(NHL".toByteArray(Charsets.UTF_8)
    private const val MAX_PLAINTEXT_BYTES = 4 * 1024 * 1024
    private const val MAX_ROWS = 768
    private const val MAX_SEGMENTS = 256
    private val qrcRow = Regex("\\[([0-9]+),([0-9]+)]")
    private val marker = Regex("\\(([^()]*)\\)")
    private val tuple = Regex("([0-9]+),([0-9]+)")
    private val cdata = Regex("<!\\[CDATA\\[([\\s\\S]*?)]]>")
    private val productionCredit = Regex(
        "^(?:作词|作曲|词曲|编曲|制作人|制作|监制|出品人?|发行人?|演唱|统筹|企划|录音(?:师|棚)?|混音(?:师)?|母带(?:处理)?|配唱|和声|人声|吉他|贝斯|鼓|钢琴|键盘|弦乐|製作人|監製|編曲|作詞|詞曲|錄音|混音|母帶)\\s*[:：]\\s*\\S"
    )

    /** Filter only explicitly labelled credits whose QRC token clock advances at a steady rate. */
    internal fun isQrcProductionInfo(text: String, tokens: List<ParsedToken>): Boolean {
        if (!productionCredit.containsMatchIn(text.trimStart())) return false
        val timed = tokens.filter { it.text.isNotBlank() && it.end > it.begin }
        if (timed.size < 3 || timed.size != tokens.count { it.text.isNotBlank() }) return false
        var minPace = Double.POSITIVE_INFINITY
        var maxPace = 0.0
        for (token in timed) {
            val characters = token.text.codePointCount(0, token.text.length)
            if (characters == 0) return false
            val pace = (token.end - token.begin).toDouble() / characters
            minPace = minOf(minPace, pace)
            maxPace = maxOf(maxPace, pace)
        }
        return minPace > 0.0 && maxPace <= minPace * 1.15
    }

    private val tag = Regex("<[^>]*>")

    /** 十六进制密文 → 原文；依次尝试 zlib、原始 deflate、gzip，都失败时按明文判定。 */
    fun decrypt(hex: String): String {
        val encrypted = hexToBytes(hex)
        val plain = QrcDes.decrypt(encrypted, KEY)
        inflate(plain)?.let { return it }
        val text = plain.toString(Charsets.UTF_8)
        if (text.contains('[') || text.contains('<')) return text
        throw DirectLyricFailure("qq", "decrypt", DirectLyricFailure.Kind.Decode, "QRC 解密结果不可识别")
    }

    /**
     * XML 包裹体 → 纯 QRC 文本；不是包裹体时原样返回。
     *
     * 包裹体形如 `<QrcInfos><LyricInfo …><Lyric_1 LyricContent="…"/></LyricInfo></QrcInfos>`，
     * 也可能是 `LyricContent="…"></Lyric_1>`、CDATA 或直接写在元素文本里；残留标签一律不进入歌词。
     */
    fun unwrapEnvelope(text: String): String {
        if (!text.trimStart().startsWith("<")) return text
        cdata.find(text)?.let { return it.groupValues[1] }
        val raw = lyricContentRaw(text) ?: return decodeEntities(tag.replace(text, " "))
        // 截断在反转义之前，歌词里以实体写的 `<` 不受影响。
        val cut = raw.indexOf('<')
        return decodeEntities(if (cut >= 0) raw.substring(0, cut) else raw)
    }

    /** 原始 QRC 主歌词；逐词标记缺失时退化为逐行。 */
    suspend fun parseMainLyrics(text: String): ParsedSong {
        val source = unwrapEnvelope(text)
        val context = currentCoroutineContext()
        val rows = ArrayList<ParsedLine>()
        val matches = qrcRow.findAll(source).iterator()
        var next = if (matches.hasNext()) matches.next() else null
        var lastEnd = 0L
        while (next != null && rows.size < MAX_ROWS) {
            context.ensureActive()
            val row = next
            next = if (matches.hasNext()) matches.next() else null
            val begin = row.groupValues[1].toLongOrNull()?.takeIf { it.valid() } ?: continue
            val length = row.groupValues[2].toLongOrNull()?.takeIf { it.valid() } ?: continue
            val end = begin + length
            if (!end.valid()) continue
            val body = source.substring(row.range.last + 1, next?.range?.first ?: source.length)
            val tokens = ArrayList<ParsedToken>()
            val parts = StringBuilder(body.length)
            var cursor = 0
            for (match in marker.findAll(body)) {
                val segment = body.substring(cursor, match.range.first)
                parts.append(segment)
                val value = match.groupValues[1]
                val timing = tuple.matchEntire(value)
                if (timing != null) {
                    val start = timing.groupValues[1].toLongOrNull()?.takeIf { it.valid() }
                    val duration = timing.groupValues[2].toLongOrNull()?.takeIf { it.valid() }
                    if (start != null && duration != null && (start + duration).valid() && tokens.size <= MAX_SEGMENTS) {
                        tokens.appendQrcSegment(start, start + duration, segment)
                    }
                } else if (',' !in value) {
                    parts.append(match.value)
                }
                cursor = match.range.last + 1
            }
            val tail = body.substring(cursor)
            parts.append(tail)
            if (tokens.isNotEmpty() && tail.isNotEmpty()) {
                val last = tokens.last()
                tokens[tokens.lastIndex] = last.copy(text = last.text + tail)
            }
            val value = parts.toString().collapseLyricSpace().trimLyricSpace()
            if (value.isEmpty()) continue
            val kept = if (tokens.size > MAX_SEGMENTS) emptyList() else tokens
            if (isQrcProductionInfo(value, kept)) continue
            rows.add(ParsedLine(begin, end, ParsedVoice(value, kept)))
            lastEnd = maxOf(lastEnd, end)
        }
        rows.sortBy { it.begin }
        val timing = if (rows.any { it.main.tokens.isNotEmpty() }) "Word" else "Line"
        return ParsedSong(timing, lastEnd, rows)
    }

    private fun Long.valid(): Boolean = this in 0..MAX_SAFE_LYRIC_INTEGER

    private fun hexToBytes(hex: String): ByteArray {
        val trimmed = hex.trim()
        if (trimmed.isEmpty() || trimmed.length % 2 != 0) {
            throw DirectLyricFailure("qq", "decrypt", DirectLyricFailure.Kind.Decode, "QRC 密文长度无效")
        }
        val bytes = ByteArray(trimmed.length / 2)
        for (index in bytes.indices) {
            val high = Character.digit(trimmed[index * 2], 16)
            val low = Character.digit(trimmed[index * 2 + 1], 16)
            if (high < 0 || low < 0) {
                throw DirectLyricFailure("qq", "decrypt", DirectLyricFailure.Kind.Decode, "QRC 密文不是十六进制")
            }
            bytes[index] = ((high shl 4) or low).toByte()
        }
        return bytes
    }

    private fun inflate(data: ByteArray): String? {
        if (data.isEmpty()) return null
        val zlib = attempt { InflaterInputStream(ByteArrayInputStream(data)) }
        if (zlib != null) return zlib
        val rawInflater = Inflater(true)
        val raw = try {
            attempt { InflaterInputStream(ByteArrayInputStream(data), rawInflater) }
        } finally {
            rawInflater.end()
        }
        if (raw != null) return raw
        return attempt { GZIPInputStream(ByteArrayInputStream(data)) }
    }

    private inline fun attempt(open: () -> InputStream): String? = try {
        readAll(open()).takeIf { it.isNotEmpty() }?.toString(Charsets.UTF_8)
    } catch (failure: DirectLyricFailure) {
        throw failure
    } catch (_: Exception) {
        null
    }

    private fun readAll(stream: InputStream): ByteArray = stream.use { source ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = source.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_PLAINTEXT_BYTES) {
                throw DirectLyricFailure("qq", "decrypt", DirectLyricFailure.Kind.Oversize, "QRC 明文超过大小上限")
            }
            output.write(buffer, 0, read)
        }
        output.toByteArray()
    }
}

internal fun MutableList<ParsedToken>.appendQrcSegment(begin: Long, end: Long, segment: String) {
    if (segment.isEmpty()) return
    if (segment.isLyricBlank()) {
        // QRC 会给词间空格单独标时。保留分隔，不让空格参与扫亮、音译配对或逐词数量限制。
        val previous = lastOrNull() ?: return
        if (!previous.spaceAfter) this[lastIndex] = previous.copy(text = previous.text + " ", spaceAfter = true)
        return
    }
    add(ParsedToken(begin, end, segment, spaceAfter = segment.last().isLyricSpace()))
}
