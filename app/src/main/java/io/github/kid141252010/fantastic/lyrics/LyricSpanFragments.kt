package io.github.kid141252010.fantastic.lyrics

/** A display range, not a new lyric timestamp. Ends are exclusive UTF-16 offsets, except ruby (segment index). */
internal class LyricSpanPart(
    val end: Int,
    val readingEnd: Int,
    val rubyEnd: Int,
    val glyphStart: Int,
    val glyphCount: Int,
) {
    var from = 0f
    var to = 1f
}

internal object LyricSpanFragments {
    /** Preserve graphemes, including variation selectors. Whitespace belongs to the aligned side. */
    private fun visibleEnds(text: String, characters: IntArray, right: Boolean): IntArray {
        val ends = IntArray(characters.lastIndex)
        var count = 0
        for (index in 0 until characters.lastIndex) {
            val start = characters[index]
            if (text[start].isWhitespace()) continue
            if (count > 0 && !right) ends[count - 1] = start
            ends[count++] = characters[index + 1]
        }
        if (count > 0) ends[count - 1] = text.length
        return if (count == ends.size) ends else ends.copyOf(count)
    }

    private fun isChinese(text: String, language: String): Boolean {
        val tag = language.substringBefore('-').substringBefore('_')
        if (tag.isNotEmpty() && !tag.equals("zh", true) && !tag.equals("und", true)) return false
        var han = false
        var offset = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.HAN -> han = true
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
                Character.UnicodeScript.HANGUL -> return false
                else -> Unit
            }
            offset += Character.charCount(cp)
        }
        return han
    }

    /** Untimed, whole-line romanization is usable only when every syllable has exactly one base. */
    fun pairLine(
        tokens: List<LyricToken>, reading: String, fallbackLanguage: String, right: Boolean,
        overwide: (String) -> Boolean,
    ): List<LyricToken>? {
        if (reading.none { it.isWhitespace() } || tokens.none {
                it.text.length > 1 && isChinese(it.text, it.language.ifEmpty { fallbackLanguage }) && overwide(it.text)
            }) return null
        val ends = IntArray(tokens.size)
        var cursor = 0
        for ((index, token) in tokens.withIndex()) {
            val text = token.text
            if (!text.isLyricPunctuationOnly() && !isChinese(text, token.language.ifEmpty { fallbackLanguage })) return null
            var offset = 0
            while (offset < text.length) {
                val codePoint = text.codePointAt(offset)
                offset += Character.charCount(codePoint)
                if (!Character.isLetterOrDigit(codePoint)) continue
                if (Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.HAN) return null
                while (cursor < reading.length && reading[cursor].isWhitespace()) cursor++
                if (cursor == reading.length) return null
                cursor = syllableEnd(reading, cursor, right)
            }
            ends[index] = cursor
        }
        if (cursor != reading.length) return null
        return tokens.mapIndexed { index, token ->
            val start = if (index == 0) 0 else ends[index - 1]
            if (start == ends[index]) token else token.copy(pronunciation = reading.substring(start, ends[index]))
        }
    }

    private fun syllableEnd(reading: String, start: Int, right: Boolean): Int {
        var cursor = start
        while (cursor < reading.length && !reading[cursor].isWhitespace()) cursor++
        if (!right) while (cursor < reading.length && reading[cursor].isWhitespace()) cursor++
        return cursor
    }

    /** Pauses and whitespace do not consume a syllable. Keep unmatched reading text, never duplicate it. */
    private fun syllableEnds(text: String, ends: IntArray, reading: String, right: Boolean): IntArray {
        val result = IntArray(ends.size)
        var cursor = 0
        var start = 0
        for (index in ends.indices) {
            while (start < ends[index] && text[start].isWhitespace()) start++
            if (start < ends[index] && Character.isLetterOrDigit(text.codePointAt(start))) {
                while (cursor < reading.length && reading[cursor].isWhitespace()) cursor++
                cursor = syllableEnd(reading, cursor, right)
            }
            result[index] = cursor
            start = ends[index]
        }
        result[result.lastIndex] = reading.length
        return result
    }

    /**
     * Only over-wide Chinese spans acquire per-character reading columns. Other scripts keep
     * contiguous runs for shaping; their visual line cuts are not language or timing boundaries.
     */
    fun split(
        text: String, reading: String, rubyCount: Int, language: String, right: Boolean,
        available: Float, minimumFill: Float, phrases: IntArray, overwide: Boolean,
        analysis: LyricLineBreakPlanner.Boundaries, readingChars: IntArray?,
        sourceHints: LyricBreakHints, sourceStart: Int,
        measure: (start: Int, end: Int, readingStart: Int, readingEnd: Int, rubyStart: Int, rubyEnd: Int) -> Float,
    ): List<LyricSpanPart> {
        val visible = visibleEnds(text, analysis.characters, right)
        if (visible.size < 2) return emptyList()
        val chinese = isChinese(text, language)
        val perCharacter = chinese && overwide
        val syllables = if (chinese && reading.isNotBlank()) syllableEnds(text, visible, reading, right) else null
        fun countAt(offset: Int): Int {
            val index = visible.binarySearch(offset)
            return if (index >= 0) index + 1 else -index - 1
        }
        fun projected(count: Int, size: Int) = ((count.toLong() * size + visible.size / 2) / visible.size).toInt()
        fun readingAt(count: Int): Int = when {
            count == 0 -> 0
            syllables != null -> syllables[count - 1]
            readingChars != null -> readingChars[projected(count, readingChars.lastIndex)]
            else -> 0
        }
        // A chain or pause can straddle provider span boundaries. The outer planner sees every seam.
        val rows = if (chinese || !overwide) null else {
            LyricLineBreakPlanner.fragmentEnds(text, analysis, available, minimumFill, phrases) { start, end ->
                val a = countAt(start)
                val b = countAt(end)
                measure(start, end, readingAt(a), readingAt(b), projected(a, rubyCount), projected(b, rubyCount))
            }
        }
        val parts = ArrayList<LyricSpanPart>(if (perCharacter) visible.size else 2)
        var prior = 0
        var row = 0
        var nextRow = if (rows == null) Int.MAX_VALUE else countAt(rows[0])
        for (index in visible.indices) {
            val end = visible[index]
            val count = index + 1
            val rowEnd = count >= nextRow
            if (rowEnd && rows != null) {
                row++
                nextRow = if (row < rows.size) countAt(rows[row]) else Int.MAX_VALUE
            }
            if (!perCharacter && !rowEnd && !sourceHints.seam(sourceStart + end) && end != text.length) continue
            if (prior == 0 && end == text.length) return emptyList()
            parts += LyricSpanPart(end, readingAt(count), projected(count, rubyCount), prior, visible.size)
            prior = count
        }
        return parts
    }
}
