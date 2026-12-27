package io.github.kid141252010.fantastic.lyrics
import io.github.kid141252010.fantastic.data.BackendText

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.max

internal data class ParsedToken(
    val begin: Long,
    val end: Long,
    val text: String,
    val whitespace: Boolean = false,
    val spaceAfter: Boolean = false,
    val pronunciation: String = "",
    val ruby: List<LyricRubySegment> = emptyList(),
    val language: String = "",
) {
    val isTimed: Boolean get() = begin != 0L || end != 0L
}

internal class ParsedVoice(
    var text: String = "",
    var tokens: List<ParsedToken> = emptyList(),
    var translation: String = "",
    var pronunciation: String = "",
    var pronunciationLanguage: String = "",
    var pronunciationTokens: List<ParsedToken> = emptyList(),
    var qrcBegin: Long? = null,
    var qrcEnd: Long? = null,
    var qrcReadingClock: QrcReadingClock? = null,
    var agentName: String = "",
    var language: String = "",
)

internal data class QrcReadingClock(
    val sourceBegin: Long,
    val sourceEnd: Long,
    val targetBegin: Long,
    val targetEnd: Long,
)

internal class ParsedLine(
    val begin: Long,
    var end: Long,
    val main: ParsedVoice,
    val background: ParsedVoice = ParsedVoice(),
    val paragraphBegin: Long? = null,
    val paragraphEnd: Long? = null,
    val key: String = "",
    val agent: String = "",
    val backgroundBegin: Long? = null,
)

internal class ParsedSection(val begin: Long, val end: Long, val type: String, val lines: List<ParsedLine>)
internal class ParsedAgent(val type: String, val name: String)
internal class ParsedAnnotation(val language: String, val type: String, val automatic: Boolean)

internal class ParsedSong(
    val timing: String,
    val duration: Long,
    val lines: List<ParsedLine>,
    val sections: List<ParsedSection> = emptyList(),
    val agents: Map<String, ParsedAgent> = emptyMap(),
    val credits: List<String> = emptyList(),
    val audioOffsets: Map<String, Long> = emptyMap(),
    val translation: ParsedAnnotation? = null,
    val pronunciation: ParsedAnnotation? = null,
    val language: String = "",
    val authors: List<String> = emptyList(),
    val primaryLanguages: List<String> = emptyList(),
)

// Match ECMAScript whitespace, including BOM and excluding NEL and U+0085-like controls.
internal fun Char.isLyricSpace(): Boolean = when (this) {
    in '\u0009'..'\u000d', ' ', '\u00a0', '\u1680', in '\u2000'..'\u200a',
    '\u2028', '\u2029', '\u202f', '\u205f', '\u3000', '\ufeff' -> true
    else -> false
}

internal fun String.trimLyricSpace(): String = trim(Char::isLyricSpace)
internal fun String.isLyricBlank(): Boolean = all(Char::isLyricSpace)

internal fun String.collapseLyricSpace(): String = buildString(length) {
    var gap = false
    for (character in this@collapseLyricSpace) {
        if (character.isLyricSpace()) {
            gap = isNotEmpty()
        } else {
            if (gap) append(' ')
            append(character)
            gap = false
        }
    }
}

internal fun ParsedToken.tokenText(): String =
    if (spaceAfter && text.lastOrNull()?.isLyricSpace() != true) "$text " else text

internal const val MAX_SAFE_LYRIC_INTEGER = 9_007_199_254_740_991L

private val neteaseSources = arrayOf("amll", "yrc", "lrc")
private val qqSources = arrayOf("amll", "qrc", "lrc")

private fun JsonObject.stringValue(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonPrimitive.isFalsy(): Boolean = if (isString) content.isEmpty() else
    content == "false" || content.toDoubleOrNull() == 0.0

internal fun JsonObject.annotationText(key: String): String {
    val value = get(key)
    if (value == null || value == JsonNull) return ""
    if (value is JsonPrimitive) {
        if (value.isString) return value.content
        if (value.isFalsy()) return ""
    }
    error(BackendText.lyricsAnnotationNotText(key))
}

internal suspend fun selectNativeLyrics(kind: String, data: JsonObject, language: String): ParsedSong? {
    val context = currentCoroutineContext()
    val candidates = when (val value = data["candidates"]) {
        null, JsonNull -> return null
        is JsonArray -> value
        is JsonPrimitive -> if (value.isString || value.isFalsy()) return null else error(BackendText.lyricsCandidateNotArray)
        else -> error(BackendText.lyricsCandidateNotArray)
    }
    val order = if (kind == "ncm") neteaseSources else qqSources
    for (source in order) for (element in candidates) {
        context.ensureActive()
        check(element != JsonNull) { BackendText.lyricsCandidateEmpty }
        val candidate = element as? JsonObject ?: continue
        if (candidate.stringValue("source") != source) continue
        val text = candidate.stringValue("text")?.takeUnless { it.isLyricBlank() } ?: continue
        val rawNetease = kind == "ncm" && source != "amll"
        val qrc = if (kind == "qq" && source == "qrc") QrcMetadata(
            candidate.jsonLongValue("startTs") ?: data.jsonLongValue("startTs"),
            data.stringValue("rawRomaText"), data.stringValue("rawTransText"),
        ) else null
        try {
            val song = if (rawNetease) parseNativeTimedText(text, word = source == "yrc")
                else parseNativeTtml(text, language, qrc)
            if (song.lines.isEmpty()) continue
            if (rawNetease) applyTimedTextAnnotations(song, data)
            return song
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A malformed candidate must not suppress the next upstream source.
        }
    }
    return null
}

internal suspend fun ParsedSong.toLyricSong(): LyricSong {
    val context = currentCoroutineContext()
    val alignments = duetRightAlignments(this)
    return LyricSong(
        timing = timing,
        duration = duration,
        lines = lines.mapIndexed { index, line ->
            context.ensureActive()
            var earliest = Long.MAX_VALUE
            var latest = line.end
            for (token in line.main.tokens) if (token.isTimed) {
                earliest = minOf(earliest, token.begin)
                latest = max(latest, token.end)
            }
            for (token in line.background.tokens) if (token.isTimed) {
                earliest = minOf(earliest, token.begin)
                latest = max(latest, token.end)
            }
            val begin = if (line.begin != 0L) line.begin else earliest.takeUnless { it == Long.MAX_VALUE } ?: 0L
            val duetRightAligned = alignments?.get(index)
            val rightAligned = duetRightAligned == true
            LyricLine(
                begin = begin,
                end = max(begin, latest),
                main = line.main.toLyricVoice(timing == "Word", rightAligned),
                background = line.background.toLyricVoice(timing == "Word", rightAligned),
                duetRightAligned = duetRightAligned,
                paragraphBegin = line.paragraphBegin,
                paragraphEnd = line.paragraphEnd,
                backgroundBegin = line.backgroundBegin,
            )
        },
        credits = credits,
        audioOffsets = audioOffsets,
        translationAutomatic = translation?.automatic == true,
        pronunciationAutomatic = pronunciation?.automatic == true,
        declaredLanguage = language,
        primaryLanguages = primaryLanguages,
    )
}

private fun normalizeContainerTokens(tokens: List<ParsedToken>, rightAligned: Boolean): List<ParsedToken> {
    if (tokens.isEmpty()) return emptyList()
    val normalized = ArrayList<ParsedToken>(tokens.size)
    var pending = false
    for (token in tokens) {
        val value = token.text
        val first = value.indexOfFirst { !it.isLyricSpace() }
        if (first < 0) {
            pending = pending || value.isNotEmpty() || token.spaceAfter
            continue
        }
        val end = value.indexOfLast { !it.isLyricSpace() } + 1
        val gap = pending || first != 0
        var text = value.substring(first, end)
        if (gap && normalized.isNotEmpty()) {
            if (rightAligned) text = " $text"
            else {
                val previous = normalized.last()
                normalized[normalized.lastIndex] = previous.copy(text = "${previous.text} ")
            }
        }
        normalized.add(if (text == value && !token.whitespace && !token.spaceAfter) token else
            token.copy(text = text, whitespace = false, spaceAfter = false))
        pending = end != value.length || token.spaceAfter
    }
    return normalized
}

private fun readingText(tokens: List<ParsedToken>): String = tokens.joinToString("") { it.text }.trimLyricSpace()

internal fun String.isLyricPunctuationOnly(): Boolean {
    var sawPunctuation = false
    var offset = 0
    while (offset < length) {
        val codePoint = codePointAt(offset)
        if (codePoint <= Char.MAX_VALUE.code && codePoint.toChar().isLyricSpace()) {
            offset++
            continue
        }
        when (Character.getType(codePoint)) {
            Character.CONNECTOR_PUNCTUATION.toInt(),
            Character.DASH_PUNCTUATION.toInt(),
            Character.START_PUNCTUATION.toInt(),
            Character.END_PUNCTUATION.toInt(),
            Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
            Character.FINAL_QUOTE_PUNCTUATION.toInt(),
            Character.OTHER_PUNCTUATION.toInt() -> sawPunctuation = true
            else -> return false
        }
        offset += Character.charCount(codePoint)
    }
    return sawPunctuation
}

private fun pairReadings(tokens: List<ParsedToken>, readings: List<ParsedToken>): List<ParsedToken>? {
    if (readings.isEmpty() || tokens.none(ParsedToken::isTimed)) return null
    val positional = readings.size == tokens.size && readings.none(ParsedToken::isTimed)
    val starts = if (positional) emptyMap() else tokens.indices.filter { tokens[it].isTimed }.groupBy { tokens[it].begin }
    val paired = arrayOfNulls<StringBuilder>(tokens.size)
    val pendingPunctuation = StringBuilder()
    var previous = -1
    for ((readingIndex, reading) in readings.withIndex()) {
        val index = if (positional) readingIndex else {
            if (!reading.isTimed) return null
            val sameStart = starts[reading.begin]
            when {
                sameStart == null -> tokens.indices.singleOrNull {
                    val token = tokens[it]
                    token.begin < reading.begin && reading.begin < token.end && reading.end <= token.end
                }
                sameStart.size == 1 -> sameStart[0]
                else -> sameStart.singleOrNull { tokens[it].end == reading.end }
            }
        }
        if (index == null || index < previous) {
            if (!reading.isTimed || !reading.text.isLyricPunctuationOnly()) return null
            if (previous < 0) pendingPunctuation.append(reading.text)
            else (paired[previous] ?: StringBuilder().also { paired[previous] = it }).append(reading.text)
            continue
        }
        previous = index
        val text = paired[index] ?: StringBuilder().also { paired[index] = it }
        if (pendingPunctuation.isNotEmpty()) {
            text.append(pendingPunctuation)
            pendingPunctuation.setLength(0)
        }
        text.append(reading.text)
    }
    if (previous < 0) return null
    return tokens.mapIndexed { index, token -> paired[index]?.let { token.copy(pronunciation = it.toString()) } ?: token }
}

private fun ParsedVoice.toLyricVoice(wordTimed: Boolean, rightAligned: Boolean): LyricVoice {
    val normalized = normalizeContainerTokens(tokens, rightAligned)
    val readings = normalizeContainerTokens(pronunciationTokens, rightAligned)
    if (readings.isEmpty() && qrcReadingClock == null) return LyricVoice(
        text = text,
        tokens = normalized.toLyricTokens(language),
        translation = translation,
        pronunciation = pronunciation.takeUnless { it.isNotEmpty() && it.collapseLyricSpace() ==
            text.collapseLyricSpace().ifEmpty { readingText(normalized).collapseLyricSpace() } }.orEmpty(),
        pronunciationLanguage = pronunciationLanguage,
        agentName = agentName,
    )
    val original = text.collapseLyricSpace().ifEmpty { readingText(normalized).collapseLyricSpace() }
    val timed = readingText(readings)
    val timedReading = timed.takeUnless { original.isNotEmpty() && it.collapseLyricSpace() == original }.orEmpty()
    val plainReading = pronunciation.takeUnless { original.isNotEmpty() && it.collapseLyricSpace() == original }.orEmpty()
    val paired = if (wordTimed && timedReading.isNotEmpty()) {
        val clock = qrcReadingClock
        if (clock == null) pairReadings(normalized, readings) else pairQrcReadings(normalized, readings, clock)
    } else null
    val base = (paired ?: normalized).toLyricTokens(language)
    val lineReading = if (paired == null) plainReading.ifEmpty { timedReading } else ""
    val spaced = if (wordTimed && qrcReadingClock != null && ' ' in lineReading) {
        LyricSpanFragments.pairHanSyllables(base, lineReading, language, rightAligned)
    } else null
    return LyricVoice(
        text = text,
        tokens = spaced ?: base,
        translation = translation,
        pronunciation = if (spaced == null) lineReading else "",
        pronunciationLanguage = pronunciationLanguage,
        agentName = agentName,
    )
}

private fun List<ParsedToken>.toLyricTokens(voiceLanguage: String): List<LyricToken> = map { token ->
    LyricToken(token.begin, token.end, token.text, pronunciation = token.pronunciation, ruby = token.ruby,
        language = if (token.text.length > 1) token.language.ifEmpty { voiceLanguage } else "")
}
