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
    private fun visibleEnds(text: String, characters: IntArray, sourceStart: Int, right: Boolean): IntArray {
        // Reuse the voice's grapheme boundaries instead of running word/phrase analysis per span.
        val first = characters.binarySearch(sourceStart).let { if (it >= 0) it else -it - 2 }
        val last = characters.binarySearch(sourceStart + text.length).let { if (it >= 0) it else -it - 1 }
        val ends = IntArray(last - first)
        var count = 0
        for (index in first until last) {
            val start = (characters[index] - sourceStart).coerceAtLeast(0)
            if (text[start].isWhitespace()) continue
            if (count > 0 && !right) ends[count - 1] = start
            ends[count++] = characters[index + 1] - sourceStart
        }
        if (count > 0) ends[count - 1] = text.length
        return if (count == ends.size) ends else ends.copyOf(count)
    }

    enum class SpanLanguage { ZH, JA, OTHER }

    /** Ignore alignment spaces around a single code point; split still checks grapheme boundaries. */
    fun mergedLanguage(text: String, language: String): SpanLanguage? {
        if (text.length < 2) return null
        val first = text.indexOfFirst { !it.isWhitespace() }
        if (first < 0) return null
        val afterFirst = first + Character.charCount(text.codePointAt(first))
        if (text.indexOfLast { !it.isWhitespace() } < afterFirst) return null
        return spanLanguage(text, language)
    }

    private fun spanLanguage(text: String, language: String): SpanLanguage {
        val tag = language.trim().substringBefore('-').substringBefore('_')
        if (tag.equals("ja", true)) return SpanLanguage.JA
        val infer = tag.isEmpty() || tag.equals("und", true)
        if (!infer && !tag.equals("zh", true)) return SpanLanguage.OTHER
        var han = false
        var offset = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.HAN -> han = true
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA ->
                    return if (infer) SpanLanguage.JA else SpanLanguage.OTHER
                Character.UnicodeScript.HANGUL -> return SpanLanguage.OTHER
                else -> Unit
            }
            offset += Character.charCount(cp)
        }
        return if (han) SpanLanguage.ZH else SpanLanguage.OTHER
    }

    /** Untimed, whole-line romanization is usable only when every syllable has exactly one base. */
    fun pairLine(
        tokens: List<LyricToken>, reading: String, fallbackLanguage: String, right: Boolean,
    ): List<LyricToken>? {
        if (reading.none { it.isWhitespace() } || tokens.none {
                mergedLanguage(it.text, it.language.ifEmpty { fallbackLanguage }) == SpanLanguage.ZH
            }) return null
        return pairHanSyllables(tokens, reading, fallbackLanguage, right)
    }

    fun pairHanSyllables(
        tokens: List<LyricToken>, reading: String, fallbackLanguage: String, right: Boolean,
    ): List<LyricToken>? {
        val ends = IntArray(tokens.size)
        var cursor = 0
        for ((index, token) in tokens.withIndex()) {
            val text = token.text
            if (!text.isLyricPunctuationOnly() &&
                spanLanguage(text, token.language.ifEmpty { fallbackLanguage }) != SpanLanguage.ZH) return null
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

    /** Return offsets into the actual reading, preserving its whitespace on the aligned side. */
    private fun readingCuts(
        text: String, reading: String, right: Boolean, visible: IntArray, counts: IntArray, size: Int,
    ): IntArray {
        val cuts = IntArray(size)
        if (text == reading) {
            for (index in 0 until size) cuts[index] = visible[counts[index] - 1]
            return cuts
        }
        if (text.trim() == reading.trim()) {
            // The two bands may have different leading/trailing spaces, but identical glyphs.
            val shift = reading.indexOfFirst { !it.isWhitespace() } - text.indexOfFirst { !it.isWhitespace() }
            for (index in 0 until size - 1) cuts[index] = visible[counts[index] - 1] + shift
            cuts[size - 1] = reading.length
            return cuts
        }

        // Proportion applies to whole words only. Leave a word for each remaining piece
        // when possible; a reading with no internal space belongs entirely to piece one.
        var words = 0
        var inWord = false
        for (char in reading) {
            val visibleChar = !Character.isWhitespace(char)
            if (visibleChar && !inWord) words++
            inWord = visibleChar
        }
        if (words == 1) {
            cuts.fill(reading.length)
            return cuts
        }
        var cursor = 0
        var used = 0
        for (index in 0 until size) {
            val target = projected(counts[index], words, visible.size)
            val next = minOf(used + 1, words)
            val takeThrough = target.coerceIn(next, maxOf(next, words - (size - index - 1)))
            while (used < takeThrough) {
                while (cursor < reading.length && Character.isWhitespace(reading[cursor])) cursor++
                while (cursor < reading.length && !Character.isWhitespace(reading[cursor])) cursor++
                used++
            }
            if (!right) while (cursor < reading.length && Character.isWhitespace(reading[cursor])) cursor++
            cuts[index] = if (used == words) reading.length else cursor
        }
        return cuts
    }

    private fun projected(count: Int, size: Int, total: Int) = ((count.toLong() * size + total / 2) / total).toInt()

    /**
     * Chinese spans always acquire per-character columns. Other scripts keep
     * contiguous runs for shaping; their visual line cuts are not language or timing boundaries.
     */
    fun split(
        text: String, reading: String, rubyCount: Int, spanLanguage: SpanLanguage, right: Boolean,
        available: Float, minimumFill: Float, phrases: IntArray, overwide: Boolean,
        source: LyricLineBreakPlanner.Boundaries, sourceStart: Int,
        boundaries: (String) -> LyricLineBreakPlanner.Boundaries,
        measure: (start: Int, end: Int, readingStart: Int, readingEnd: Int, rubyStart: Int, rubyEnd: Int) -> Float,
    ): List<LyricSpanPart> {
        val visible = visibleEnds(text, source.characters, sourceStart, right)
        if (visible.size < 2) return emptyList()
        val chinese = spanLanguage == SpanLanguage.ZH
        val syllables = if (chinese && reading.isNotBlank()) syllableEnds(text, visible, reading, right) else null
        fun countAt(offset: Int): Int {
            val index = visible.binarySearch(offset)
            return if (index >= 0) index + 1 else -index - 1
        }
        fun rubyAt(count: Int) = projected(count, rubyCount, visible.size)
        val greedy = overwide && spanLanguage == SpanLanguage.OTHER && !LyricBreakHints.hasHyphen(text)
        val readingChars = if (!chinese && !greedy && reading.isNotBlank()) boundaries(reading).characters else null
        fun readingAt(count: Int): Int = when {
            greedy || count == 0 -> 0
            syllables != null -> syllables[count - 1]
            readingChars != null -> readingChars[projected(count, readingChars.lastIndex, visible.size)]
            else -> 0
        }
        // A chain or pause can straddle provider span boundaries. The outer planner sees every seam.
        val rows = if (chinese || !overwide) null else {
            LyricLineBreakPlanner.fragmentEnds(text, boundaries(text), available, minimumFill, phrases, greedy) { start, end ->
                val a = countAt(start)
                val b = countAt(end)
                if (spanLanguage == SpanLanguage.JA) {
                    // Keep the original shaped run and its reading together when measuring Japanese cuts.
                    measure(start, end, readingAt(a), readingAt(b), rubyAt(a), rubyAt(b))
                } else {
                    val from = if (a == 0) 0 else visible[a - 1]
                    val to = if (b == 0) 0 else visible[b - 1]
                    if (to == from) 0f else measure(from, to, readingAt(a), readingAt(b), rubyAt(a), rubyAt(b))
                }
            }
        }
        if (greedy && rows != null) {
            // Consume only the farthest legal cuts: do not offer internal punctuation again
            // to the outer planner. A space-only cut may coincide with the preceding glyph.
            var size = 0
            for (end in rows) {
                val count = countAt(end)
                if (count > 0 && (size == 0 || rows[size - 1] < count)) rows[size++] = count
            }
            if (size < 2) return emptyList()
            val readingEnds = if (reading.isBlank()) null else readingCuts(text, reading, right, visible, rows, size)
            return List(size) { index ->
                val count = rows[index]
                LyricSpanPart(visible[count - 1], readingEnds?.get(index) ?: 0, rubyAt(count),
                    if (index == 0) 0 else rows[index - 1], visible.size)
            }
        }
        val parts = ArrayList<LyricSpanPart>(if (chinese) visible.size else 2)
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
            if (!chinese && !rowEnd && !source.hints.seam(sourceStart + end) && end != text.length) continue
            if (prior == 0 && end == text.length) return emptyList()
            parts += LyricSpanPart(end, readingAt(count), rubyAt(count), prior, visible.size)
            prior = count
        }
        return parts
    }
}
