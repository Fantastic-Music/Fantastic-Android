package io.github.kid141252010.fantastic.lyrics

/** Offsets in the original text, shared by timed columns and ordinary text. */
internal class LyricBreakHints private constructor(
    private val kinds: ByteArray,
    val compounds: List<Compound>,
) {
    class Compound(val start: Int, val seam: Int, val end: Int)

    val cacheUnits get() = kinds.size + 6 * compounds.size
    fun punctuation(offset: Int) = kinds.getOrNull(offset) == PAUSE
    fun chain(offset: Int) = kinds.getOrNull(offset) == CHAIN
    fun seam(offset: Int) = kinds.isNotEmpty() && kinds[offset] != NONE

    fun hasInteriorSeam(start: Int, end: Int): Boolean {
        if (kinds.isEmpty()) return false
        for (offset in start + 1 until end) if (kinds[offset] != NONE) return true
        return false
    }

    // ICU need not offer a cut between e.g. a colon and a Latin letter. Never add
    // a cut inside a grapheme, before trailing whitespace, or inside a number.
    fun lineOffsets(source: String, lines: IntArray, characters: IntArray): IntArray {
        if (kinds.isEmpty()) return lines
        var line = 0
        var count = 0
        val result = IntArray(characters.size)
        for (offset in characters) {
            while (line < lines.size && lines[line] < offset) line++
            if ((line < lines.size && lines[line] == offset) || (kinds[offset] != NONE && offset < source.length &&
                    Character.isLetterOrDigit(source.codePointAt(offset)))) result[count++] = offset
        }
        return if (count == result.size) result else result.copyOf(count)
    }

    fun keepCompounds(lines: IntArray, fits: (Int, Int) -> Boolean): IntArray {
        if (compounds.isEmpty()) return lines
        var output: IntArray? = null
        var start = 0
        var count = 0
        for (word in compounds) {
            val index = lines.binarySearch(word.seam)
            if (index < 0 || !fits(word.start, word.end)) continue
            val kept = output ?: IntArray(lines.size).also { output = it }
            lines.copyInto(kept, count, start, index)
            count += index - start
            start = index + 1
        }
        val kept = output ?: return lines
        lines.copyInto(kept, count, start)
        return kept.copyOf(count + lines.size - start)
    }

    companion object {
        private const val NONE: Byte = 0
        private const val PAUSE: Byte = 1
        private const val HYPHEN: Byte = 2
        private const val CHAIN: Byte = 3
        private const val PAUSES = ",;:!?，、；：。！？…،؛؟"
        private const val HYPHENS = "-‐﹣－\u00ad"
        private const val LETTER = "[\\p{L}\\p{M}\\p{N}]"
        private val compound = Regex("(?<!$LETTER)$LETTER++(?:[$HYPHENS]$LETTER++)++")
        val EMPTY = LyricBreakHints(ByteArray(0), emptyList())

        fun hasHyphen(text: String): Boolean = text.any { it in HYPHENS }

        fun analyze(source: String): LyricBreakHints {
            var kinds: ByteArray? = null
            var hyphen = false
            for (index in source.indices) {
                val char = source[index]
                if (char in HYPHENS) hyphen = true
                if (char !in PAUSES) continue
                if (char in ",:，：" && source.getOrNull(index - 1)?.isDigit() == true &&
                    source.getOrNull(index + 1)?.isDigit() == true) continue
                val hints = kinds ?: ByteArray(source.length + 1).also { kinds = it }
                var end = index + 1
                hints[end] = PAUSE
                while (end < source.length && Character.isWhitespace(source[end])) hints[++end] = PAUSE
            }
            if (!hyphen && kinds == null) return EMPTY
            val singles = ArrayList<Compound>()
            if (hyphen) for (match in compound.findAll(source)) {
                val hints = kinds ?: ByteArray(source.length + 1).also { kinds = it }
                var first = -1
                for (index in match.range) {
                    if (source[index] !in HYPHENS) continue
                    val seam = index + 1
                    if (first < 0) {
                        first = seam
                        hints[seam] = HYPHEN
                    } else {
                        hints[first] = CHAIN
                        hints[seam] = CHAIN
                    }
                }
                if (hints[first] == HYPHEN) singles += Compound(match.range.first, first, match.range.last + 1)
            }
            return LyricBreakHints(kinds ?: return EMPTY, singles)
        }
    }
}
