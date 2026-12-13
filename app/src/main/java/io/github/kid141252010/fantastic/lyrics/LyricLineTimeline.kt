package io.github.kid141252010.fantastic.lyrics

/** The source event clock and the visual presentation queue share one acceptance policy. */
internal class LyricLineTimeline(
    private val lines: List<LyricLine>,
    private val wordTimed: Boolean,
    /**
     * 该行在列表里的上一行是间奏呼吸点：呼吸点要先把自己的退场播完，这一行不得提前进组。
     * 该行在列表里的下一行是间奏呼吸点或创作者信息行：没有可赶的后继歌词行，这一行不得提前离组。
     * 两类行都不在 [lines] 里，由调用方按行顺序给出。
     */
    private val naturalBegin: BooleanArray,
    private val naturalEnd: BooleanArray,
) {
    private val begins = LongArray(lines.size) { index ->
        val line = lines[index]
        val begin = line.paragraphBegin
        val end = line.paragraphEnd
        if (begin != null && end != null && end > begin) begin else line.begin
    }
    private val ends = LongArray(lines.size) { index ->
        val line = lines[index]
        val begin = line.paragraphBegin
        val end = line.paragraphEnd
        if (begin != null && end != null && end > begin) minOf(end, line.end) else line.end
    }
    private val durations = LongArray(lines.size) { index ->
        val gap = if (!naturalEnd[index] && index + 1 < lines.size) begins[index + 1] - ends[index] else -1L
        LyricMotion.lineDuration(gap)
    }
    private val preparationBegins = LongArray(lines.size) { index ->
        begins[index] - when {
            naturalBegin[index] -> 0L
            !wordTimed || index == 0 -> 500L
            else -> durations[index]
        }
    }
    private val prepared = BooleanArray(lines.size)
    private val presented = BooleanArray(lines.size)
    private val candidate = BooleanArray(lines.size)
    private val accepted = BooleanArray(lines.size)
    private val backgroundBound = BooleanArray(lines.size)
    private val mainWordsStarted = BooleanArray(lines.size)
    private val wordPosition = LongArray(lines.size) { Long.MIN_VALUE }
    private val departures = LongArray(lines.size) { Long.MAX_VALUE }
    private val pending = ArrayDeque<IntArray>()
    var anchor = -1
        private set
    var tail = -1
        private set
    var duration = 560L
        private set
    var groupChanged = false
        private set
    var motionChanged = false
        private set
    var predictionsDirty = true
        private set

    val hasPending: Boolean get() = pending.isNotEmpty()
    fun contains(index: Int): Boolean = accepted[index]
    fun departureAt(index: Int): Long = departures[index]
    /** 下一行是间奏呼吸点或创作者信息行：没有可赶的后继，扫亮按自然节奏走完。 */
    fun hasNaturalEnd(index: Int): Boolean = naturalEnd[index]
    fun hasEnded(index: Int, position: Long): Boolean = position >= ends[index]
    fun invalidatePredictions() { predictionsDirty = true }

    fun bind(index: Int) {
        val voice = lines[index].background
        if (!backgroundBound[index] && (voice.text.isNotBlank() || voice.tokens.any { it.text.isNotBlank() })) {
            backgroundBound[index] = true
            predictionsDirty = true
        }
    }

    fun resetForSeek() {
        pending.clear()
        prepared.fill(false)
        presented.fill(false)
        accepted.fill(false)
        mainWordsStarted.fill(false)
        wordPosition.fill(Long.MIN_VALUE)
        departures.fill(Long.MAX_VALUE)
        anchor = -1
        tail = -1
        predictionsDirty = true
    }

    /** Only a newly entered real word interval adds to the consumed-word history. */
    fun observeMainWords(index: Int, time: Long) {
        val before = wordPosition[index]
        wordPosition[index] = time
        if (!accepted[index]) return
        for (token in lines[index].main.tokens) {
            if (!token.isTimed || token.text.isBlank()) continue
            if (time >= token.begin && time < token.end && (before < token.begin || before >= token.end)) {
                if (!mainWordsStarted[index]) predictionsDirty = true
                mainWordsStarted[index] = true
                return
            }
        }
    }

    /** Preparation is queued behind motion; sung membership never waits for that queue. */
    fun update(position: Long, motionBusy: Boolean): Boolean {
        groupChanged = false
        motionChanged = false
        var preparationChanged = false
        var count = 0
        for (index in lines.indices) {
            val inside = position >= preparationBegins[index] && position < ends[index] && ends[index] > begins[index]
            if (prepared[index] != inside) preparationChanged = true
            prepared[index] = inside
            if (inside) count++
        }
        if (preparationChanged) {
            val ids = IntArray(count)
            var at = 0
            for (index in lines.indices) if (prepared[index]) ids[at++] = index
            pending.addLast(ids)
        }
        if (!motionBusy) while (pending.isNotEmpty()) {
            present(pending.removeFirst(), position)
        }

        // All members contain this same source instant. Equal endpoints cannot share a group,
        // and a chain never keeps an already-ended member alive through a neighbouring pair.
        count = 0
        for (index in lines.indices) {
            val inside = position >= begins[index] && position < ends[index]
            candidate[index] = inside
            if (!inside) mainWordsStarted[index] = false
            if (inside) count++
        }
        if (wordTimed && count >= 2 && lines.indices.any { candidate[it] && backgroundBound[it] }) {
            val last = candidate.indexOfLast { it }
            var preceding = last - 1
            while (preceding >= 0 && !candidate[preceding]) preceding--
            val keepPreceding = preceding == last - 1 &&
                (!mainWordsStarted[preceding] || !backgroundBound[preceding] || !backgroundBound[last])
            candidate.fill(false)
            candidate[last] = true
            if (keepPreceding) candidate[preceding] = true
        }
        for (index in lines.indices) {
            if (candidate[index] == accepted[index]) continue
            accepted[index] = candidate[index]
            groupChanged = true
        }
        if (groupChanged || motionChanged) predictionsDirty = true
        return groupChanged || motionChanged
    }

    private fun present(ids: IntArray, position: Long) {
        candidate.fill(false)
        for (index in ids) {
            // A queued preparation must not revive a line that finished while motion was busy.
            if (position < ends[index]) candidate[index] = true
        }
        if (lines.indices.none { candidate[it] != presented[it] }) return
        val entered = lines.indices.lastOrNull { candidate[it] && !presented[it] } ?: -1
        val first = candidate.indexOfFirst { it }
        val nextAnchor = when {
            entered >= 0 -> entered
            anchor >= 0 && candidate[anchor] -> anchor
            first >= 0 -> first
            else -> anchor // Keep the resting list position through a gap, without keeping emphasis.
        }
        val last = candidate.indexOfLast { it }
        if (nextAnchor != anchor || last != tail) motionChanged = true
        anchor = nextAnchor
        tail = last
        if (entered >= 0) duration = durations[entered]
        candidate.copyInto(presented)
    }

    /** Membership ends at the source boundary, independently of pending motion or later entries. */
    fun predictDepartures() {
        predictionsDirty = false
        for (index in lines.indices) {
            departures[index] = if (accepted[index]) ends[index] else Long.MAX_VALUE
        }
    }
}
