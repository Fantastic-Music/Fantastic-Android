package io.github.kid141252010.fantastic.lyrics

/** Source-time emphasis and the list's playback-driven movement schedule. */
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
    private class MoveGroup(
        val anchor: Int,
        val begin: Long,
        val boundary: Long,
        val duration: Long,
        val natural: Boolean,
    ) {
        // A fast successor leaves the previous group its singing frame before taking the slot.
        fun earliest(frameMs: Long): Long = when {
            natural || frameMs == 0L -> begin
            boundary == Long.MIN_VALUE -> 0L
            else -> minOf(begin, boundary + frameMs)
        }

        fun arrival(frameMs: Long): Long {
            if (natural) return begin + duration
            val beforeOnset = begin - frameMs
            return if (beforeOnset >= earliest(frameMs)) beforeOnset else begin
        }
    }

    private val groups = ArrayList<MoveGroup>()
    private val groupOf = IntArray(lines.size) { -1 }
    private val overlaps = BooleanArray(lines.size)
    private val overlapsNext = BooleanArray(lines.size)

    init {
        val ordered = lines.indices.filter { ends[it] > begins[it] }.sortedBy { begins[it] }
        var previousEnd = Long.MIN_VALUE
        var groupStartsNaturally = false
        for (i in ordered.indices) {
            val index = ordered[i]
            val begin = begins[index]
            groupStartsNaturally = groupStartsNaturally || naturalBegin[index]
            val next = ordered.getOrNull(i + 1)
            overlapsNext[index] = next != null && begins[next] < ends[index]
            overlaps[index] = previousEnd > begin || overlapsNext[index]
            previousEnd = maxOf(previousEnd, ends[index])
            groupOf[index] = groups.size
            if (next != null && begins[next] == begin) continue
            val previous = groups.lastOrNull()?.begin ?: Long.MIN_VALUE
            groups.add(MoveGroup(index, begin, previous, durations[index], groupStartsNaturally))
            groupStartsNaturally = false
        }
    }


    private val candidate = BooleanArray(lines.size)
    private val accepted = BooleanArray(lines.size)
    private val backgroundBound = BooleanArray(lines.size)
    private val mainWordsStarted = BooleanArray(lines.size)
    private val wordPosition = LongArray(lines.size) { Long.MIN_VALUE }
    private var anchorGroup = -1
    private var nextMembershipAt = Long.MIN_VALUE
    var membershipDirty = true
        private set
    var lastSinging = -1
        private set
    var anchor = -1
        private set
    var moveStartsAt = 0L
        private set
    var moveArrivesAt = 0L
        private set
    var moveEarliestAt = 0L
        private set
    var moveStartsNaturally = false
        private set
    private var moveFrameMs = -1L
    var duration = 560L
        private set
    var groupChanged = false
        private set

    fun contains(index: Int): Boolean = accepted[index]

    // A voice that continues past the incoming onset still owns its own visual emphasis.
    fun yieldsTo(index: Int, incoming: Int): Boolean = ends[index] <= begins[incoming]

    fun beforeOnset(index: Int, position: Long): Boolean = position < begins[index]

    private fun start(group: MoveGroup, frameMs: Long): Long =
        maxOf(group.earliest(frameMs), group.arrival(frameMs) - group.duration)

    /** Keep a completed line bright through a normal gap until its own stagger starts. */
    fun holdsPresentationFocus(index: Int, position: Long, frameMs: Long, firstVisible: Int): Boolean {
        if (index !in lines.indices || position < ends[index] || naturalEnd[index] || overlapsNext[index]) return false
        val currentGroup = groupOf[index]
        if (currentGroup < 0) return false
        val next = groups.getOrNull(currentGroup + 1) ?: return false
        if (next.natural || next.anchor <= index) return false
        val moveStart = start(next, frameMs)
        val staggerFrom = if (firstVisible == Int.MAX_VALUE) next.anchor else minOf(firstVisible, next.anchor)
        val rowStagger = maxOf(
            LyricMotion.stagger(maxOf(index, staggerFrom) - next.anchor),
            next.earliest(frameMs) - moveStart,
        )
        val departureAt = moveStart + rowStagger
        return departureAt > ends[index] && position < departureAt
    }


    /** Work in source time; the caller applies the word lead when entering the mask clock. */
    fun sweepCompletionAt(index: Int, frameMs: Long): Long {
        if (naturalEnd[index]) return Long.MAX_VALUE
        val group = groupOf[index]
        val next = groups.getOrNull(group + 1)
        if (group < 0 || overlaps[index] || next == null || next.natural) return ends[index]
        val handoff = start(next, frameMs)
        // A compressed first-frame handoff leaves no usable sweep window.
        if (handoff <= begins[index] + frameMs || handoff >= next.arrival(frameMs)) return ends[index]
        return minOf(ends[index], handoff)
    }

    fun bind(index: Int) {
        val voice = lines[index].background
        if (!backgroundBound[index] && (voice.text.isNotBlank() || voice.tokens.any { it.text.isNotBlank() })) {
            backgroundBound[index] = true
            membershipDirty = true
        }
    }

    fun resetForSeek() {
        anchorGroup = -1
        nextMembershipAt = Long.MIN_VALUE
        lastSinging = -1
        accepted.fill(false)
        mainWordsStarted.fill(false)
        wordPosition.fill(Long.MIN_VALUE)
        membershipDirty = true
        anchor = -1
    }

    /** Only a newly entered real word interval adds to the consumed-word history. */
    fun observeMainWords(index: Int, time: Long) {
        val before = wordPosition[index]
        wordPosition[index] = time
        if (!accepted[index] || mainWordsStarted[index]) return
        for (token in lines[index].main.tokens) {
            if (!token.isTimed || token.text.isBlank()) continue
            if (time >= token.begin && time < token.end && (before < token.begin || before >= token.end)) {
                membershipDirty = true
                mainWordsStarted[index] = true
                return
            }
        }
    }

    fun update(position: Long, frameMs: Long, firstVisible: Int, seeking: Boolean) {
        groupChanged = false
        if (membershipDirty || position >= nextMembershipAt) updateMembership(position)

        // A frame arriving after several boundaries uses the latest eligible group, skipping stale geometry.
        var next = anchorGroup
        while (next + 1 < groups.size) {
            val group = groups[next + 1]
            val handoff = if (seeking || group.natural || frameMs == 0L) group.begin else maxOf(
                group.earliest(frameMs), start(group, frameMs) + LyricMotion.stagger(minOf(0, firstVisible - group.anchor)),
            )
            if (position < handoff) break
            next++
        }
        if (next < 0 || (next == anchorGroup && moveFrameMs == frameMs)) return
        moveFrameMs = frameMs
        anchorGroup = next
        val group = groups[next]
        anchor = group.anchor
        duration = group.duration
        moveStartsAt = start(group, frameMs)
        moveEarliestAt = group.earliest(frameMs)
        moveArrivesAt = group.arrival(frameMs)
        moveStartsNaturally = group.natural
    }

    private fun updateMembership(position: Long) {
        membershipDirty = false
        nextMembershipAt = Long.MAX_VALUE
        var last = -1
        var preceding = -1
        var hasBacking = false
        // Every accepted interval contains the same instant, including when only an exit occurs.
        for (index in lines.indices) {
            val begin = begins[index]
            val end = ends[index]
            val inside = position >= begin && position < end
            candidate[index] = inside
            if (begin > position) nextMembershipAt = minOf(nextMembershipAt, begin)
            if (end > position) nextMembershipAt = minOf(nextMembershipAt, end)
            if (inside) {
                preceding = last
                last = index
                hasBacking = hasBacking || backgroundBound[index]
            } else {
                mainWordsStarted[index] = false
            }
        }
        if (wordTimed && preceding >= 0 && hasBacking) {
            val keepPreceding = preceding == last - 1 &&
                (!mainWordsStarted[preceding] || !backgroundBound[preceding] || !backgroundBound[last])
            candidate.fill(false)
            candidate[last] = true
            if (keepPreceding) candidate[preceding] = true
        }
        lastSinging = last
        for (index in lines.indices) {
            if (candidate[index] == accepted[index]) continue
            accepted[index] = candidate[index]
            groupChanged = true
        }
    }
}
