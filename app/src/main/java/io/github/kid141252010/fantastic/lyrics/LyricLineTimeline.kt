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
        // 段落结束可以晚于本行最后一个字，甚至越过下一行的起唱；行窗口以实际唱完为准，
        // 否则这一行会一直留在组里，把离组与上移拖到下一行之后。
        if (begin != null && end != null && end > begin) minOf(end, line.end) else line.end
    }
    // 上一行扫亮自然完成并停留后的最早进组时刻；长句间隙下不再等下一行起唱。
    private val earlyBegins = LongArray(lines.size) { index ->
        if (index == 0 || !wordTimed || naturalBegin[index] || naturalEnd[index - 1]) Long.MAX_VALUE
        else ends[index - 1] - LyricMotion.wordLeadMs + LyricMotion.rowHoldMs
    }
    private val candidate = BooleanArray(lines.size)
    private val accepted = BooleanArray(lines.size)
    private val backgroundBound = BooleanArray(lines.size)
    private val mainWordsStarted = BooleanArray(lines.size)
    private val wordPosition = LongArray(lines.size) { Long.MIN_VALUE }
    private val departures = LongArray(lines.size) { Long.MAX_VALUE }
    private val pending = ArrayDeque<IntArray>()
    private var previous = Long.MIN_VALUE
    private var offset = -500L
    private var pendingDelta = 0L
    private var forecast: LyricLineTimeline? = null
    var anchor = -1
        private set
    var tail = -1
        private set
    var duration = 560L
        private set
    var groupChanged = false
        private set
    var predictionsDirty = true
        private set

    val hasPending: Boolean get() = pending.isNotEmpty()
    fun contains(index: Int): Boolean = accepted[index]
    fun departureAt(index: Int): Long = departures[index]
    /** 下一行是间奏呼吸点或创作者信息行：没有可赶的后继，扫亮按自然节奏走完。 */
    fun hasNaturalEnd(index: Int): Boolean = naturalEnd[index]
    fun invalidatePredictions() { predictionsDirty = true }

    fun bind(index: Int) {
        val voice = lines[index].background
        if (!backgroundBound[index] && (voice.text.isNotBlank() || voice.tokens.any { it.text.isNotBlank() })) {
            backgroundBound[index] = true
            predictionsDirty = true
        }
    }

    fun resetForSeek() {
        previous = Long.MIN_VALUE
        pendingDelta = 0L
        pending.clear()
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

    /** Source events keep running while motion owns the list; completed motion releases the FIFO batch. */
    fun update(position: Long, playing: Boolean, motionBusy: Boolean): Boolean {
        groupChanged = false
        val query = (position + pendingDelta).coerceAtLeast(0L)
        var changed = false
        var last = -1
        var count = 0
        var nextBoundary = Long.MAX_VALUE
        for (index in lines.indices) {
            val begin = if (naturalBegin[index]) begins[index]
                else minOf(begins[index] + offset, earlyBegins[index])
            val end = ends[index] + if (naturalEnd[index]) 0L else offset
            val inside = query >= begin && query < end
            val wasInside = previous >= begin && previous < end
            candidate[index] = inside
            if (inside) {
                last = index
                count++
            }
            if (inside != wasInside) changed = true
            if (begin > query) nextBoundary = minOf(nextBoundary, begin)
            if (end > query) nextBoundary = minOf(nextBoundary, end)
        }
        previous = query
        pendingDelta = 0L
        if (changed) {
            // 间奏后的间隔不是行间间隔，不让它改写全局提前量与位移时长。
            if (wordTimed && last >= 0 && !naturalEnd[last]) {
                val gap = if (last + 1 < lines.size) begins[last + 1] - ends[last] else -1L
                duration = LyricMotion.lineDuration(gap)
                val nextOffset = -duration
                if (offset != nextOffset) {
                    val delta = nextOffset - offset
                    offset = nextOffset
                    if (previous > 0L) {
                        previous += delta
                        pendingDelta = delta
                    }
                }
            }
            if (count > 0 || nextBoundary - query >= LyricMotion.interludeMinimum) {
                val ids = IntArray(count)
                var at = 0
                for (index in lines.indices) if (candidate[index]) ids[at++] = index
                pending.addLast(ids)
            }
        }
        if (playing && pendingDelta != 0L) update(position, playing = true, motionBusy = true)
        var dispatched = false
        if (!motionBusy) while (pending.isNotEmpty()) {
            accept(pending.removeFirst())
            dispatched = true
        }
        if (changed || dispatched) predictionsDirty = true
        return changed || dispatched
    }

    private fun accept(ids: IntArray) {
        candidate.fill(false)
        var count = 0
        val firstAccepted = accepted.indexOfFirst { it }
        for (index in ids) {
            // A seek clears the accepted group before this filter; lyric ordinal zero is retained.
            if (firstAccepted >= 0 && index > 0 && index < firstAccepted) continue
            candidate[index] = true
            count++
        }
        if (ids.isNotEmpty() && count == 0) return
        if (wordTimed && count >= 2 && lines.indices.any { candidate[it] && backgroundBound[it] }) {
            val last = candidate.indexOfLast { it }
            var preceding = last - 1
            while (preceding >= 0 && !candidate[preceding]) preceding--
            val keepPreceding = preceding == last - 1 &&
                (!mainWordsStarted[preceding] || !backgroundBound[preceding] || !backgroundBound[last])
            candidate.fill(false)
            candidate[last] = true
            if (keepPreceding) candidate[preceding] = true
            count = if (keepPreceding) 2 else 1
        }
        if (count > 0 && lines.indices.none { candidate[it] && !accepted[it] }) return
        val first = candidate.indexOfFirst { it }
        val last = candidate.indexOfLast { it }
        val oldTail = accepted.indexOfLast { it }
        val intersects = lines.indices.any { candidate[it] && accepted[it] }
        anchor = if (intersects && last > oldTail && last - first != count - 1) last else first
        tail = last
        candidate.copyInto(accepted)
        mainWordsStarted.fill(false)
        groupChanged = true
    }

    /** Predict only through the next accepted change; that change supplies the next real motion gate. */
    fun predictDepartures(position: Long, releaseAt: Long) {
        predictionsDirty = false
        departures.fill(Long.MAX_VALUE)
        if (anchor < 0 || releaseAt == Long.MAX_VALUE) return
        val next = forecast ?: LyricLineTimeline(lines, wordTimed, naturalBegin, naturalEnd).also { forecast = it }
        accepted.copyInto(next.accepted)
        backgroundBound.copyInto(next.backgroundBound)
        mainWordsStarted.copyInto(next.mainWordsStarted)
        wordPosition.copyInto(next.wordPosition)
        next.pending.clear()
        next.pending.addAll(pending)
        next.previous = previous
        next.offset = offset
        next.pendingDelta = pendingDelta
        next.duration = duration
        next.anchor = anchor
        next.tail = tail
        var cursor = position
        if (next.pendingDelta != 0L) next.update(cursor, playing = true, motionBusy = cursor < releaseAt)
        while (true) {
            var boundary = if (releaseAt >= cursor && (next.hasPending || next.pendingDelta != 0L)) releaseAt else Long.MAX_VALUE
            for (index in lines.indices) {
                val begin = if (naturalBegin[index]) begins[index]
                    else minOf(begins[index] + next.offset, earlyBegins[index])
                val end = ends[index] + if (naturalEnd[index]) 0L else next.offset
                if (begin > cursor) boundary = minOf(boundary, begin)
                if (end > cursor) boundary = minOf(boundary, end)
                if (next.accepted[index] && next.backgroundBound[index]) {
                    for (token in lines[index].main.tokens) {
                        if (!token.isTimed || token.text.isBlank()) continue
                        val wordBegin = token.begin - LyricMotion.wordLeadMs
                        val wordEnd = token.end - LyricMotion.wordLeadMs
                        if (wordBegin > cursor) boundary = minOf(boundary, wordBegin)
                        if (wordEnd > cursor) boundary = minOf(boundary, wordEnd)
                    }
                }
            }
            if (boundary == Long.MAX_VALUE) return
            next.update(boundary, playing = true, motionBusy = boundary < releaseAt)
            if (next.groupChanged) {
                for (index in lines.indices) if (accepted[index] && !next.accepted[index]) departures[index] = boundary
                return
            }
            next.observeWordsAt(boundary)
            cursor = boundary
        }
    }


    private fun observeWordsAt(position: Long) {
        for (index in lines.indices) if (accepted[index] && backgroundBound[index]) {
            observeMainWords(index, position + LyricMotion.wordLeadMs)
        }
    }
}
