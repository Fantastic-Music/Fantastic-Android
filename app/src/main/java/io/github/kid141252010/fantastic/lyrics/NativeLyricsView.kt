package io.github.kid141252010.fantastic.lyrics

import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.data.LyricLayoutOptions
import io.github.kid141252010.fantastic.fonts.FontSnapshot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.SparseBooleanArray
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.VelocityTracker
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.roundToInt

/** Android RecyclerView owns touch slop, fling, scroll bar, click and long-click dispatch. */
internal class NativeLyricsView(context: Context) : RecyclerView(context) {
    private data class Row(
        val id: Int,
        val begin: Long,
        val end: Long,
        val presentationAt: Long = begin,
        val duration: Long = 560L,
        val lyric: LyricLine? = null,
        val dots: Boolean = false,
        val credits: String = "",
        val attribution: String = "",
        val lyricIndex: Int = -1,
        val gapBeforeOrdinal: Int = -1,
    ) {
        // A shorter duet voice can finish below the playback slot and wait there for the next move.
        var singingSlotId = id
        var retiring = false
        val blur = LyricBlurTransition()
        val sweepState = LyricInkView.SweepState()
        val move = LyricMotion.LineMove()
        var moveLayout = -1L
        var moveSnapshot = -1L
        var moveVisualTop = 0f
    }
    private val layout = object : LinearLayoutManager(context) {
        override fun calculateExtraLayoutSpace(state: State, extraLayoutSpace: IntArray) {
            super.calculateExtraLayoutSpace(state, extraLayoutSpace)
            if (moveExtraPx > 0) {
                extraLayoutSpace[0] = maxOf(extraLayoutSpace[0], moveExtraPx)
                extraLayoutSpace[1] = maxOf(extraLayoutSpace[1], moveExtraPx)
            }
        }
    }
    private val ink = InkAdapter()


    private val viewportCompositePaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    }
    private val fading = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val bottomFading = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val bottomFadeColors = intArrayOf(Color.BLACK, 0x0d000000, Color.TRANSPARENT, Color.TRANSPARENT)
    private val bottomFadeStops = floatArrayOf(0f, 0f, 0f, 1f)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var song: LyricSong? = null
    private var rows = emptyList<Row>()
    private var lyricRows = emptyList<Row>()
    private var gapRows = emptyList<Row>()
    private var creditRow: Row? = null
    private var displayed = emptyList<Row>()
    private var selected = NO_POSITION
    private var selectedTailId = NO_POSITION
    private var selectedDuration = 560L
    private val emphasizedLyricIds = SparseBooleanArray()
    private val activeSweepRows = ArrayList<Row>()
    private var lineTimeline: LyricLineTimeline? = null
    private var scrubPreview: ScrubPreview? = null
    private val scrubPreviewActive get() = scrubPreview != null

    private inner class ScrubPreview(
        val index: LyricLineTimeline.PreviewIndex, position: Long, seed: Double, now: Long,
    ) : Runnable {
        val wasBrowsing = browsing
        var target = position.coerceAtLeast(0L)
        var committed = false
        var mask = seed
            private set
        private var sampledAt = now
        var segment = index.segmentAt(currentTime)
            private set
        private var sampledPosition = currentTime
        private var firstSample = true

        fun sample(frameTime: Long) {
            val next = if (target == sampledPosition) segment else index.segmentAt(target)
            val crossed = next != segment
            segment = next
            sampledPosition = target
            if (firstSample || crossed) {
                firstSample = false
                for (i in 0 until childCount) {
                    val view = getChildAt(i) as LyricInkView
                    val row = rowFor(view) ?: continue
                    if (row.lyric != null) view.setScrubBacking(index.contains(row.lyricIndex, target), frameTime)
                }
            }
            val destination = (target + LyricMotion.wordLeadMs).toDouble()
            if (crossed || !animate) {
                mask = destination
                sampledAt = frameTime
                return
            }
            val elapsed = frameTime - sampledAt
            if (elapsed <= 0L) return
            sampledAt = frameTime
            if (mask == destination) return
            val previous = mask.toLong()
            mask += (destination - mask) * (1.0 - exp(-elapsed.toDouble() / LyricMotion.scrubMaskTauMs))
            if (abs(destination - mask) < 0.5) mask = destination
            // The edge keeps following even when the finger has stopped on the same line.
            if (mask.toLong() != previous) invalidate()
        }

        fun landed(position: Long) = committed && abs(position - target) <= 100L

        override fun run() {
            if (scrubPreview === this) cancelScrubPreview()
        }
    }

    private var nextGapId = 0
    private var gapSlotHeight = LayoutParams.WRAP_CONTENT
    private var returningFromScrub = false
    private var restoringGap: Row? = null
    private var restoreOffset = 0f
    private var restorePitch = 0f
    private var openingGap = false
    private var instant = true
    private var snapScaleChanges = true
    private var hasPlaybackAnchor = false
    private var positionCorrectionRequested = false
    private var browsing = false
    private var touch = false
    private var explicitJump = false
    private var followRestorePending = false
    private var returnMovePending = false
    private val restoreFollow = Runnable {
        // The callback is consumed even when it bails out, so a later call may queue it again.
        followRestorePending = false
        // Paused playback has nothing to follow, so the list stays where the user left it.
        if (!playing || touch || scrollState != SCROLL_STATE_IDLE || !isAttachedToWindow) return@Runnable
        browsing = false
        // Focus blur returns together with the return move instead of on its own timer.
        if (blurBrowsing) {
            cancelBlurRestore()
            blurBrowsing = false
            scrubBlurRestoreAt = 0L
            blurTargetsDirty = true
        }
        positionCorrectionRequested = true
        returnMovePending = true
        updatePosition(force = true)
        returnMovePending = false
    }
    private var generation = 0
    private val blurEffects = if (Build.VERSION.SDK_INT >= 31) LyricBlurEffects() else null
    private var blurEnabled = true
    private var blurOffsetPx = 0
    private var blurBrowsing = false
    private var scrubBlurRestoreAt = 0L
    private var blurPlaybackGeneration = 0
    private var blurRestore: Runnable? = null
    private var blurGap: Row? = null
    private var blurGapBeforeOrdinal = NO_POSITION
    private var blurTargetsDirty = true
    private var motionFocus = NO_POSITION
    private var overlapHandoff = false
    private var blurHandoff = false
    private var lyricEndMs = 0L
    private val blurFocus = SparseBooleanArray()
    private val nextBlurFocus = SparseBooleanArray()
    private val blurTextIds = SparseBooleanArray()
    private val nextBlurTextIds = SparseBooleanArray()
    private var moveExtraPx = 0
    private var movesRunning = false
    private val scrubMove = LyricMotion.LineMove()
    private var movingScrub = false
    private var moveLayout = 0L
    private var moveInPlaybackTime = false
    private var moveSourceSample = 0L
    private var moveStaggerFrom = NO_POSITION
    private var firstVisibleLyric = Int.MAX_VALUE
    private var pendingMovePosition = NO_POSITION
    private var pendingMoveDuration = 0L
    private var pendingResponse = 0.0
    private var pendingMoveAt = 0L
    private var pendingArrivalAt = 0L
    private var pendingEarliestAt = 0L
    private var pendingPlaybackMove = false
    private var pendingStaggerFrom = NO_POSITION
    private var pendingBackingShare = 0.0
    private var snapToSelection = false
    private var pendingResize = false
    private object AnnotationChange
    private var translation = true
    private var pronunciation = false
    private var showAgentNames = false
    private var tailAccelerationEnabled = true
    private var lyricFontWeight = 0
    private var fontSnapshot = FontSnapshot.System
    private var pendingFontSnapshot: FontSnapshot? = null
    private val applyPendingFonts = Runnable { applyFontSnapshotIfSafe() }
    private var layoutOptions = LyricLayoutOptions.DEFAULT
    private var phraseMatcher: LyricPhraseMatcher? = null
    private var phraseMatches: LyricPhraseMatcher.Matches? = null
    private val phraseScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var phraseJob: Job? = null
    private var playing = false
    private val playbackClock = LyricPlaybackClock()
    private var currentTime = 0L
    private var lastDispatched = Long.MIN_VALUE
    private var fadeTopSize = 0
    private var fadeBottomSize = 0
    private var controlsInset = 0
    private var controlsVisibility = 1f
    private var sideBySide = false
    private var bottomFadeFirstClear = 0f
    private var bottomFadeSecondClear = 0f
    private var tapTargetStartY = NO_POSITION
    private var controlsTapExclusive: () -> Boolean = { false }
    private var onControlsTap: (() -> Unit)? = null
    private val revealUnclaimedTap = Runnable { onControlsTap?.invoke() }
    private var tapTargetDown = false
    private var tapTargetExclusive = false
    private var tapTargetMoved = false
    private var tapTargetDownX = 0f
    private var tapTargetDownY = 0f
    private var tapTargetDownAt = 0L
    private var sheetTouchTracker: VelocityTracker? = null
    private var lastRawTouchY = 0f
    private var animate = true
    private var frameMs = 0L
    private var lastClockSampleAt = 0L
    private var plannedFrameMs = 0L
    private var framePosted = false
    private val playbackFrame = Choreographer.FrameCallback { nanos ->
        framePosted = false
        if (canRunPlaybackFrames()) {
            updateFramePeriod()
            val preview = scrubPreview
            if (preview?.committed == true) {
                val position = playbackPosition()
                if (preview.landed(position)) {
                    sync(position, playing, discontinuity = true)
                    return@FrameCallback
                }
            }
            updatePosition(now = nanos / 1_000_000L, fromFrame = true)
            // A frame-clock handoff continues during a pause or a wait for audio synchronization.
            if (movesRunning && !moveInPlaybackTime && (motionFocus != NO_POSITION || openingGap)) invalidate()
            sampleLineMoves()
            schedulePlaybackFrame()
        }
    }

    var onSeek: (Long) -> Unit = {}
    internal var playbackPosition: () -> Long = { 0L }
    internal var onUserScroll: (() -> Unit)? = null
    internal var onLyricSeek: (() -> Unit)? = null
    internal var onSheetDragBy: ((Float) -> Boolean)? = null
    internal var onSheetScrollEnd: ((Float, Float) -> Boolean)? = null

    internal val hasSheetTouch get() = sheetTouchTracker != null && touch

    val visibleLyricCount: Int get() = (0 until childCount).count { getChildAt(it).contentDescription?.isNotBlank() == true }
    internal fun setControlsInset(value: Int, visibility: Float, sideBySide: Boolean) {
        val inset = value.coerceAtLeast(0)
        val fraction = visibility.coerceIn(0f, 1f)
        val insetChanged = controlsInset != inset || this.sideBySide != sideBySide
        if (!insetChanged && controlsVisibility == fraction) return
        controlsInset = inset
        this.sideBySide = sideBySide
        controlsVisibility = fraction
        if (insetChanged) {
            updateViewport()
            if (selected != NO_POSITION && mayMoveList()) layout.scrollToPositionWithOffset(selected, 0)
        } else updateBottomFade()
        invalidate()
    }

    internal fun setControlsTapTarget(startY: Int, exclusive: () -> Boolean, onTap: (() -> Unit)?) {
        tapTargetStartY = startY
        controlsTapExclusive = exclusive
        onControlsTap = onTap
    }

    private fun updateViewport() {
        val h = height
        if (h <= 0) return
        fadeTopSize = (.07f * h).roundToInt()
        fadeBottomSize = ((.2775f * h).roundToInt() + controlsInset).coerceAtMost(h)
        fading.shader = LinearGradient(0f, 0f, 0f, fadeTopSize.coerceAtLeast(1).toFloat(),
            Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
        val fadeHeight = fadeBottomSize.coerceAtLeast(1).toFloat()
        bottomFadeFirstClear = (.24f * h / fadeHeight).coerceIn(0f, 1f)
        bottomFadeSecondClear = (.2775f * h / fadeHeight).coerceIn(bottomFadeFirstClear, 1f)
        updateBottomFade()
        val topAnchor = if (song?.timing == "None") 0 else focusOffset()
        setPadding(0, topAnchor, 0, fadeBottomSize)
    }

    private fun updateBottomFade() {
        if (height <= 0) return
        // W1 / k: fixed fade bounds; interpolate the shown and hidden palettes and stops.
        val hidden = 1f - controlsVisibility
        bottomFadeColors[1] = ((13f + 140f * hidden).toInt() shl 24)
        bottomFadeColors[2] = ((77f * hidden).toInt() shl 24)
        bottomFadeStops[1] = bottomFadeFirstClear + (.3f - bottomFadeFirstClear) * hidden
        bottomFadeStops[2] = bottomFadeSecondClear + (.6f - bottomFadeSecondClear) * hidden
        bottomFading.shader = LinearGradient(0f, (height - fadeBottomSize).toFloat(), 0f, height.toFloat(),
            bottomFadeColors, bottomFadeStops, Shader.TileMode.CLAMP)
    }


    init {
        layoutManager = layout
        adapter = ink
        itemAnimator = null // Native move timing includes position-dependent delays, not DefaultItemAnimator's easing.
        setHasFixedSize(true)
        overScrollMode = OVER_SCROLL_NEVER
        clipChildren = false
        clipToPadding = false
        isVerticalScrollBarEnabled = false
        addOnScrollListener(object : OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                cancelBlurRestore()
                if (newState == SCROLL_STATE_DRAGGING) beginBlurBrowsing()
                if (newState == SCROLL_STATE_DRAGGING) {
                    pauseFollowing()
                    isVerticalScrollBarEnabled = true
                    onUserScroll?.invoke()
                }
                scheduleFollowRestore()
                scheduleBlurRestore()
                invalidate()
                updateScrollBarVisibility()
                if (newState == SCROLL_STATE_IDLE && pendingFontSnapshot != null) post(applyPendingFonts)
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateScrollBarVisibility()
                invalidate()
            }
        })
    }

    fun setSong(value: LyricSong?, agentNamesVisible: Boolean) {
        clearScrubPreviewSession()
        generation++
        removeCallbacks(revealUnclaimedTap)
        cancelBlurRestore()
        cancelFollowRestore()
        for (i in 0 until childCount) (getChildAt(i) as LyricInkView).clearBlur()
        blurFocus.clear()
        blurTextIds.clear()
        blurGap = null
        blurGapBeforeOrdinal = NO_POSITION
        blurTargetsDirty = true
        lyricEndMs = value?.lines?.maxOfOrNull { it.end } ?: 0L
        showAgentNames = agentNamesVisible
        song = value
        phraseMatches = null
        updateViewport()
        activeSweepRows.clear()
        rows = makeRows(value)
        lyricRows = rows.filter { it.lyric != null }
        gapRows = rows.filter { it.dots }
        creditRow = rows.lastOrNull()?.takeIf { it.lyric == null && !it.dots }
        firstVisibleLyric = Int.MAX_VALUE
        plannedFrameMs = 0L
        lineTimeline = value?.let { createLineTimeline(it) }
        if (!tailAccelerationEnabled) updateSweepSchedule()
        displayed = rows.filterNot { it.dots }
        selected = NO_POSITION
        selectedTailId = NO_POSITION
        selectedDuration = 560L
        emphasizedLyricIds.clear()
        lastDispatched = Long.MIN_VALUE
        playbackClock.reset(spanStarts(value))
        instant = true
        snapScaleChanges = true
        hasPlaybackAnchor = false
        positionCorrectionRequested = false
        explicitJump = false
        browsing = false
        touch = false
        nextGapId = 0
        gapSlotHeight = LayoutParams.WRAP_CONTENT
        stopScroll()
        finishMoves()
        ink.notifyDataSetChanged()
        layout.scrollToPositionWithOffset(0, 0)
        updatePosition(force = true)
        updateScrollBarVisibility()
        scheduleBlurRestore()
        preparePhraseMatches()
    }

    private fun createLineTimeline(value: LyricSong): LyricLineTimeline {
        val naturalBegin = BooleanArray(value.lines.size)
        val naturalEnd = BooleanArray(value.lines.size)
        for ((index, row) in rows.withIndex()) {
            if (row.lyric == null) continue
            if (value.timing == "Word") row.sweepState.updateTiming(row.lyric, pronunciation)
            val lyricIndex = row.lyricIndex
            if (rows.getOrNull(index - 1)?.dots == true) naturalBegin[lyricIndex] = true
            val next = rows.getOrNull(index + 1)
            if (next != null && next.lyric == null) naturalEnd[lyricIndex] = true
        }
        return LyricLineTimeline(value.lines, naturalBegin, naturalEnd)
    }

    internal fun setFontSnapshot(value: FontSnapshot) {
        pendingFontSnapshot = if (fontSnapshot.generation == value.generation) null else value
        applyFontSnapshotIfSafe()
    }

    private fun applyFontSnapshotIfSafe() {
        val next = pendingFontSnapshot ?: return
        if (touch || scrollState != SCROLL_STATE_IDLE) return
        if (isComputingLayout || pendingMovePosition != NO_POSITION || pendingResize) {
            removeCallbacks(applyPendingFonts)
            ViewCompat.postOnAnimation(this, applyPendingFonts)
            return
        }
        val anchor = layout.findFirstVisibleItemPosition()
        val offset = layout.findViewByPosition(anchor)?.let {
            layout.getDecoratedTop(it) - (it.layoutParams as LayoutParams).topMargin - paddingTop
        }
        prepareResize()
        fontSnapshot = next
        pendingFontSnapshot = null
        ink.notifyItemRangeChanged(0, displayed.size, AnnotationChange)
        if (anchor != NO_POSITION && offset != null) layout.scrollToPositionWithOffset(anchor, offset)
    }

    fun setFontWeight(value: Int) {
        if (lyricFontWeight == value) return
        lyricFontWeight = value
        prepareResize()
        ink.notifyItemRangeChanged(0, displayed.size, AnnotationChange)
    }

    fun setLayoutOptions(value: LyricLayoutOptions) {
        if (layoutOptions == value) return
        layoutOptions = value
        prepareResize()
        ink.notifyItemRangeChanged(0, displayed.size, AnnotationChange)

    }

    internal fun setPhraseMatcher(value: LyricPhraseMatcher?) {
        if (phraseMatcher === value) return
        phraseMatcher = value
        preparePhraseMatches()
    }

    private fun preparePhraseMatches() {
        phraseJob?.cancel()
        val matcher = phraseMatcher
        val currentSong = song
        if (matcher == null || matcher === LyricPhraseMatcher.EMPTY || currentSong == null) {
            applyPhraseMatches(null)
        } else if (isAttachedToWindow) {
            phraseJob = phraseScope.launch {
                val matches = withContext(Dispatchers.Default) { matcher.prepare(currentSong) }
                if (song === currentSong && phraseMatcher === matcher) applyPhraseMatches(matches)
            }
        }
    }

    private fun applyPhraseMatches(value: LyricPhraseMatcher.Matches?) {
        if (phraseMatches === value) return
        phraseMatches = value
        prepareResize()
        ink.notifyItemRangeChanged(0, displayed.size, AnnotationChange)
    }

    fun showAnnotations(translation: Boolean, pronunciation: Boolean, agentNamesVisible: Boolean) {
        if (this.translation == translation && this.pronunciation == pronunciation && showAgentNames == agentNamesVisible) return
        if (this.pronunciation != pronunciation && song?.timing == "Word") {
            for (row in lyricRows) row.sweepState.updateTiming(row.lyric ?: continue, pronunciation)
            if (!tailAccelerationEnabled) updateSweepSchedule()
        }
        this.translation = translation
        this.pronunciation = pronunciation
        showAgentNames = agentNamesVisible
        prepareResize()
        ink.notifyItemRangeChanged(0, displayed.size, AnnotationChange)
    }

    internal fun setTailAcceleration(enabled: Boolean) {
        if (tailAccelerationEnabled == enabled) return
        tailAccelerationEnabled = enabled
        if (!enabled) for (row in activeSweepRows) row.sweepState.stopTail()
        updateSweepSchedule()
        invalidate()
    }

    private fun updateSweepSchedule() {
        val timeline = lineTimeline ?: return
        if (song?.timing != "Word") return
        timeline.planSweeps(tailAccelerationEnabled) { lyricRows[it].sweepState.naturalEnd }
    }

    internal fun setBlur(enabled: Boolean, radiusOffsetPx: Int) {
        val offset = radiusOffsetPx.coerceIn(-10, 10)
        if (blurEnabled == enabled && blurOffsetPx == offset) return
        blurEnabled = enabled
        blurOffsetPx = offset
        blurTargetsDirty = true
        if (!enabled) {
            cancelBlurRestore()
            for (row in rows) row.blur.reset()
            for (i in 0 until childCount) (getChildAt(i) as LyricInkView).clearBlur()
        } else scheduleBlurRestore()
        invalidate()
    }

    private fun pauseFollowing() {
        cancelFollowRestore()
        browsing = true
        firstVisibleLyric = Int.MAX_VALUE
        finishMoves()
    }

    private fun cancelFollowRestore() {
        removeCallbacks(restoreFollow)
        followRestorePending = false
    }

    /** A finger, a fling or the post-interaction hold owns the list; only an explicit jump may move it. */
    private fun userOwnsList(): Boolean = !scrubPreviewActive && (touch || browsing || scrollState != SCROLL_STATE_IDLE)

    /** Automatic follow only runs while playing; an explicit jump still positions the list while paused. */
    private fun mayMoveList(): Boolean = scrubPreviewActive || (!userOwnsList() && (playing || explicitJump))

    private fun scheduleFollowRestore() {
        // A queued restore keeps its own deadline; a later call must not extend the hold.
        if (scrubPreviewActive || followRestorePending) return
        if (playing && browsing && !touch && scrollState == SCROLL_STATE_IDLE && isAttachedToWindow) {
            followRestorePending = postDelayed(restoreFollow, LyricMotion.followRestoreMs)
        }
    }

    private fun beginBlurBrowsing() {
        cancelBlurRestore()
        scrubBlurRestoreAt = 0L
        if (blurBrowsing) return
        blurBrowsing = true
        blurTargetsDirty = true
        invalidate()
    }

    private fun cancelBlurRestore() {
        blurRestore?.let { removeCallbacks(it) }
        blurRestore = null
    }

    private fun scheduleBlurRestore() {
        if (scrubPreviewActive || (!blurBrowsing && scrubBlurRestoreAt == 0L) ||
            blurEffects == null || !blurEnabled || blurRestore != null || touch ||
            scrollState != SCROLL_STATE_IDLE || !isAttachedToWindow) return
        val document = generation
        val playback = blurPlaybackGeneration
        val restore = Runnable {
            blurRestore = null
            if (document != generation || playback != blurPlaybackGeneration || !isAttachedToWindow ||
                touch || scrollState != SCROLL_STATE_IDLE) return@Runnable
            blurBrowsing = false
            scrubBlurRestoreAt = 0L
            blurTargetsDirty = true
            invalidate()
        }
        blurRestore = restore
        // A seek can replace the callback, but the hold still starts at finger-up.
        val delay = if (scrubBlurRestoreAt == 0L) {
            LyricMotion.followRestoreMs
        } else {
            (scrubBlurRestoreAt - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        }
        postDelayed(restore, delay)
    }

    private fun carryMovesToFrameTime(now: Long) {
        if (!moveInPlaybackTime) return
        for (i in 0 until childCount) {
            val row = rowFor(getChildAt(i)) ?: continue
            if (row.moveLayout == moveLayout) row.move.shiftTime(now - moveSourceSample)
        }
        moveInPlaybackTime = false
    }

    /** Uses the playback clock; physical scroll position is independent while a finger/fling owns the list. */
    fun sync(position: Long, playing: Boolean, discontinuity: Boolean) {
        updateFramePeriod()
        refreshAnimationScale()
        val now = SystemClock.uptimeMillis()
        // LyricsController already reports a new seek generation as a discontinuity. A matching
        // position can arrive first, and must also allow a backward jump on the playback clock.
        val jump = discontinuity || scrubPreview?.landed(position) == true
        if (jump) {
            if (scrubPreviewActive) clearScrubPreviewSession(restoreBlur = true)
            carryMovesToFrameTime(now)
        }
        playbackClock.sync(position, playing, now, jump)
        positionCorrectionRequested = true
        this.playing = playing
        if (jump || !hasPlaybackAnchor) {
            cancelBlurRestore()
            blurPlaybackGeneration++
            setMotionFocus(NO_POSITION)
            blurTextIds.clear()
            blurTargetsDirty = true
            // First load snaps; an in-song seek retargets from the rows' current visible positions.
            instant = !hasPlaybackAnchor || !isLaidOut || !isAttachedToWindow
            snapScaleChanges = snapScaleChanges || instant || !animate
            activeSweepRows.clear()
            for (row in lyricRows) {
                row.sweepState.reset()
                row.singingSlotId = row.id
            }
            emphasizedLyricIds.clear()
            lineTimeline?.resetForSeek()
            firstVisibleLyric = Int.MAX_VALUE
            lastDispatched = Long.MIN_VALUE
            positionCorrectionRequested = true
            // A seek, a track change, a published document or a fresh surface positions the list even while paused.
            explicitJump = true
            cancelFollowRestore()
            browsing = false
            stopScroll()
            if (instant) finishMoves()
        }
        hasPlaybackAnchor = true
        updatePosition(force = true, now = now)
        sampleLineMoves()
        scheduleBlurRestore()
        if (playing) scheduleFollowRestore() else cancelFollowRestore()
        schedulePlaybackFrame()
    }

    /** The pane became visible again: follow without waiting for any pointer event inside the player. */
    internal fun onSurfaceVisible() {
        refreshAnimationScale()
        updateFramePeriod()
        if (touch || scrollState != SCROLL_STATE_IDLE) {
            schedulePlaybackFrame()
            return
        }
        cancelFollowRestore()
        browsing = false
        positionCorrectionRequested = true
        updatePosition(force = true)
        sampleLineMoves()
        schedulePlaybackFrame()
    }

    private fun clearScrubPreviewSession(restoreBlur: Boolean = false) {
        returningFromScrub = restoreBlur && scrubPreviewActive
        if (!restoreBlur) scrubBlurRestoreAt = 0L
        val preview = scrubPreview ?: return
        if (restoreBlur && !preview.committed) {
            scrubBlurRestoreAt = SystemClock.uptimeMillis() + LyricMotion.followRestoreMs
        }
        removeCallbacks(preview)
        scrubPreview = null
        setItemViewCacheSize(DEFAULT_ROW_CACHE)
    }

    internal fun beginScrubPreview(position: Long) {
        if (!hasTimedLyrics()) return
        val index = lineTimeline?.previewIndex ?: return
        val now = SystemClock.uptimeMillis()
        val seed = scrubPreview?.mask ?: (currentTime + LyricMotion.wordLeadMs).toDouble()
        clearScrubPreviewSession()
        // Keep one attached layout's worth of measured rows for a reverse drag. RecyclerView
        // invalidates them on adapter changes; width and backing visibility are checked on reuse.
        setItemViewCacheSize(maxOf(DEFAULT_ROW_CACHE, childCount))
        stopScroll()
        // Take over even if the first preview target is already selected mid-stagger.
        if (movesRunning || pendingMovePosition != NO_POSITION || pendingResize || compensatingBacking) {
            captureMoveLayout()
            pendingMovePosition = NO_POSITION
            pendingResize = true
            movesRunning = false
            movingScrub = false
            moveInPlaybackTime = false
            compensatingBacking = false
            requestLayout()
        }
        clearGapRestore()
        openingGap = false
        setMotionFocus(NO_POSITION)
        cancelFollowRestore()
        cancelBlurRestore()
        scrubPreview = ScrubPreview(index, position, seed, now)
        positionCorrectionRequested = true
        invalidate()
        schedulePlaybackFrame()
    }

    internal fun updateScrubPreview(position: Long) {
        val preview = scrubPreview ?: return
        if (preview.committed) return
        preview.target = position.coerceAtLeast(0L)
        schedulePlaybackFrame()
    }

    internal fun commitScrubPreview(position: Long) {
        val preview = scrubPreview ?: return
        if (preview.committed) return
        preview.target = position.coerceAtLeast(0L)
        preview.committed = true
        scrubBlurRestoreAt = SystemClock.uptimeMillis() + LyricMotion.followRestoreMs
        postDelayed(preview, 1_500L)
        schedulePlaybackFrame()
    }

    internal fun cancelScrubPreview() {
        val preview = scrubPreview ?: return
        clearScrubPreviewSession(restoreBlur = true)
        browsing = preview.wasBrowsing
        // Cancellation must also return a paused list to its playback row.
        explicitJump = !browsing
        positionCorrectionRequested = true
        updatePosition(force = true)
        scheduleFollowRestore()
        scheduleBlurRestore()
        schedulePlaybackFrame()
    }

    private fun canRunPlaybackFrames(): Boolean = isAttachedToWindow && windowVisibility == View.VISIBLE && isShown

    private fun hasTimedLyrics(): Boolean = hasPlaybackAnchor && lyricRows.isNotEmpty() && song?.timing != "None"

    private fun needsPlaybackFrame(): Boolean {
        if (scrubPreviewActive) return true
        if (movesRunning && !moveInPlaybackTime) return true
        if ((pendingMovePosition != NO_POSITION || pendingResize) && !isLayoutRequested) return true
        if (!hasTimedLyrics()) return false
        return playing && (lastDispatched < (creditRow?.presentationAt ?: lyricEndMs) || movesRunning)
    }

    private fun schedulePlaybackFrame() {
        if (framePosted || !canRunPlaybackFrames() || !needsPlaybackFrame()) return
        framePosted = true
        Choreographer.getInstance().postFrameCallback(playbackFrame)
    }

    private fun cancelPlaybackFrame() {
        if (!framePosted) return
        Choreographer.getInstance().removeFrameCallback(playbackFrame)
        framePosted = false
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && canRunPlaybackFrames()) {
            updateFramePeriod()
            val now = SystemClock.uptimeMillis()
            // Screen-off time need not advance uptime, and an interlude has no word boundary to resync at.
            if (playing && hasTimedLyrics()) {
                playbackClock.sync(playbackPosition(), playing, now, discontinuity = false)
                positionCorrectionRequested = true
            }
            updatePosition(force = true, now = now)
            sampleLineMoves()
            schedulePlaybackFrame()
        } else cancelPlaybackFrame()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) postInvalidateOnAnimation()
    }

    private fun updateFramePeriod() {
        val rate = display?.refreshRate ?: 0f
        frameMs = if (rate.isFinite() && rate > 0f) ceil(1_000.0 / rate).toLong().coerceAtLeast(1L) else 0L
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateFramePeriod()
        refreshAnimationScale()
        snapScaleChanges = true
        updatePosition(force = true)
        blurTargetsDirty = true
        scheduleBlurRestore()
        schedulePlaybackFrame()
        scheduleFollowRestore()
        preparePhraseMatches()
        applyFontSnapshotIfSafe()
    }

    private fun refreshAnimationScale() {
        val resolver = context.contentResolver
        val enabled = Settings.Global.getFloat(resolver, "transition_animation_scale", 1f) != 0f ||
            Settings.Global.getFloat(resolver, "window_animation_scale", 1f) != 0f
        if (enabled == animate) return
        animate = enabled
        snapScaleChanges = true
        blurTargetsDirty = true
        if (!enabled) {
            for (row in activeSweepRows) row.sweepState.stopTail(finish = true)
            finishMoves()
        }
        invalidate()
    }

    override fun stopNestedScroll(type: Int) {
        super.stopNestedScroll(type)
        if (type == ViewCompat.TYPE_TOUCH) onSheetScrollEnd?.invoke(0f, 0f)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(revealUnclaimedTap)
        cancelPlaybackFrame()
        clearScrubPreviewSession()
        frameMs = 0L
        finishMoves()
        phraseJob?.cancel()
        cancelBlurRestore()
        cancelFollowRestore()
        browsing = false
        explicitJump = false
        blurBrowsing = blurBrowsing || touch || scrollState != SCROLL_STATE_IDLE
        touch = false
        removeCallbacks(applyPendingFonts)
        for (i in 0 until childCount) (getChildAt(i) as LyricInkView).clearBlur()
        onSheetScrollEnd?.invoke(0f, 0f)
        sheetTouchTracker?.recycle()
        sheetTouchTracker = null
        super.onDetachedFromWindow()
    }

    private fun trackSheetTouch(event: MotionEvent) {
        val tracker = sheetTouchTracker ?: return
        // The sheet can move under the finger. Track in window coordinates.
        val dx = event.rawX - event.x
        val dy = event.rawY - event.y
        event.offsetLocation(dx, dy)
        try {
            tracker.addMovement(event)
        } finally {
            event.offsetLocation(-dx, -dy)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        var sheetFinished = false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touch = true
                removeCallbacks(revealUnclaimedTap)
                tapTargetDown = onControlsTap != null && tapTargetStartY >= 0 && event.y >= tapTargetStartY
                // Read at DOWN: the previous row click may have rearmed the target before recomposition.
                tapTargetExclusive = tapTargetDown && controlsTapExclusive()
                // A press that may only reveal the transport must not suspend following; a drag still does.
                if (!tapTargetDown) pauseFollowing()
                beginBlurBrowsing()
                sheetTouchTracker?.recycle()
                sheetTouchTracker = if (isNestedScrollingEnabled && onSheetDragBy != null) VelocityTracker.obtain() else null
                lastRawTouchY = event.rawY
                trackSheetTouch(event)
                tapTargetMoved = false
                tapTargetDownX = event.x
                tapTargetDownY = event.y
                tapTargetDownAt = event.eventTime
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.x - tapTargetDownX) > touchSlop || abs(event.y - tapTargetDownY) > touchSlop) tapTargetMoved = true
                val rawY = event.rawY
                val delta = rawY - lastRawTouchY
                lastRawTouchY = rawY
                trackSheetTouch(event)
                if (hasSheetTouch && onSheetDragBy?.invoke(delta) == true) return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                tapTargetMoved = true
                onSheetScrollEnd?.invoke(0f, 0f)
                sheetTouchTracker?.recycle()
                sheetTouchTracker = null
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touch = false
                parent?.requestDisallowInterceptTouchEvent(false)
                updateScrollBarVisibility()
                val tracker = sheetTouchTracker
                if (onSheetDragBy?.invoke(0f) == true) {
                    if (event.actionMasked == MotionEvent.ACTION_UP && tracker != null) {
                        trackSheetTouch(event)
                        tracker.computeCurrentVelocity(1000)
                        sheetFinished = onSheetScrollEnd?.invoke(tracker.xVelocity, tracker.yVelocity) == true
                    } else {
                        sheetFinished = onSheetScrollEnd?.invoke(0f, 0f) == true
                    }
                }
                tracker?.recycle()
                sheetTouchTracker = null
            }
        }
        val controlsTap = event.actionMasked == MotionEvent.ACTION_UP && tapTargetDown && !tapTargetMoved &&
            event.eventTime - tapTargetDownAt < ViewConfiguration.getLongPressTimeout()
        val handled = if (sheetFinished && event.actionMasked == MotionEvent.ACTION_UP) {
            // RecyclerView must end its touch scroll without starting a competing fling.
            event.action = MotionEvent.ACTION_CANCEL
            try {
                super.dispatchTouchEvent(event)
            } finally {
                event.action = MotionEvent.ACTION_UP
            }
        } else super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) tapTargetDown = false
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) scheduleBlurRestore()
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) scheduleFollowRestore()
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            // A line change during the press updated the selection without moving; re-check the alignment now.
            positionCorrectionRequested = true
            schedulePlaybackFrame()
            invalidate()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (pendingFontSnapshot != null) post(applyPendingFonts)
        }
        if (controlsTap && !sheetFinished) {
            // A child can post its click from UP. Let a valid seek claim this tap before revealing controls.
            if (tapTargetExclusive) onControlsTap?.invoke() else post(revealUnclaimedTap)
            return true
        }
        return handled
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        val intercepted = super.onInterceptTouchEvent(event)
        // Own the gesture from DOWN; a row may otherwise post its click after UP dispatch returns.
        return intercepted || (tapTargetDown && tapTargetExclusive)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateViewport()
        if (selected != NO_POSITION && mayMoveList()) layout.scrollToPositionWithOffset(selected, 0)
    }

    override fun dispatchDraw(canvas: Canvas) {
        updateVisiblePresentation(snapScaleChanges)
        val blurAnimating = updateBlur(SystemClock.uptimeMillis())
        val layer = if (fading.shader != null) canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), viewportCompositePaint) else -1
        super.dispatchDraw(canvas)
        if (layer >= 0) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fading)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bottomFading)
            canvas.restoreToCount(layer)
        }
        if (blurAnimating && isAttachedToWindow) postInvalidateOnAnimation()
    }

    private fun samplePlayback(now: Long): Long {
        lastClockSampleAt = maxOf(now, lastClockSampleAt)
        val position = playbackClock.position(lastClockSampleAt, playbackPosition)
        if (playbackClock.didSynchronize) positionCorrectionRequested = true
        return position
    }

    private fun updatePosition(force: Boolean = false, now: Long = SystemClock.uptimeMillis(), fromFrame: Boolean = false) {
        val preview = scrubPreview
        val previewing = preview != null
        if (preview != null) {
            // Sync and visibility callbacks can occur between two display frames.
            if (!fromFrame) {
                positionCorrectionRequested = true
                schedulePlaybackFrame()
                return
            }
            // Line travel runs on frame time even when playback is paused or the target is fixed.
            lastClockSampleAt = maxOf(lastClockSampleAt, now)
            preview.sample(lastClockSampleAt)
            currentTime = preview.target
        } else {
            currentTime = samplePlayback(now)
        }
        val timeline = if (previewing) null else lineTimeline
        val refreshChanged = plannedFrameMs != frameMs
        val moveNeedsRecovery = (pendingMovePosition != NO_POSITION || pendingResize) && !isLayoutRequested
        if (!force && !positionCorrectionRequested && currentTime == lastDispatched &&
            !refreshChanged && !moveNeedsRecovery) return
        val value = song ?: return
        if (isComputingLayout) return
        plannedFrameMs = frameMs
        lastDispatched = currentTime
        val selectedId = displayed.getOrNull(selected)?.id ?: NO_POSITION
        if (moveNeedsRecovery) {
            Log.d("FantasticLyrics", "歌词位移重新请求布局 pendingMove=$pendingMovePosition pendingResize=$pendingResize")
            requestLayout()
        }
        val timed = hasTimedLyrics()
        if (timed) timeline?.update(currentTime, frameMs, if (animate) firstVisibleLyric else Int.MAX_VALUE,
            sourceOnly = explicitJump || browsing || returnMovePending)
        val anchorIndex = preview?.index?.anchor(preview.segment) ?: timeline?.anchor ?: NO_POSITION
        val tailIndex = preview?.index?.tail(preview.segment) ?: timeline?.lastSinging ?: NO_POSITION
        var target = if (timed) lyricRows.getOrNull(anchorIndex) else null
        // A long intro normally anchors on dots. Use the first row for position, not emphasis.
        if (previewing && target == null) target = lyricRows.first()
        var tailId = lyricRows.getOrNull(tailIndex)?.id ?: target?.id ?: NO_POSITION
        var duration = timeline?.duration ?: 560L
        val gap = if (timed && !previewing) gapRows.firstOrNull { currentTime >= it.begin && currentTime < it.end } else null
        // Vacate the playback slot once, at the end of the verse. The dots still light at presentationAt.
        // Keep the dots in the adapter through their exit, but release the slot to the incoming spring.
        val gapAnchors = gap != null && (timeline?.lastSinging ?: -1) < gap.gapBeforeOrdinal &&
            (!animate || (timeline?.anchor ?: -1) < gap.gapBeforeOrdinal)
        val activeBlurGap = gap?.takeIf { currentTime >= it.presentationAt }
        if (blurGap !== activeBlurGap) {
            blurGap = activeBlurGap
            blurTargetsDirty = true
        }
        if (timed && timeline?.groupChanged == true) {
            for (row in lyricRows) {
                if (!timeline.contains(row.lyricIndex)) continue
                if (!emphasizedLyricIds[row.id] && value.timing == "Word" &&
                    row.sweepState.activate(currentTime + LyricMotion.wordLeadMs) && !activeSweepRows.contains(row)) {
                    activeSweepRows.add(row)
                }
                row.singingSlotId = minOf(row.id, target?.id ?: row.id)
                emphasizedLyricIds.put(row.id, true)
            }
            blurTargetsDirty = true
        }
        if (gapAnchors) {
            target = gap
            tailId = gap.id
            duration = gap.duration
        }
        val credits = creditRow
        if (timed && credits != null && currentTime >= credits.presentationAt) {
            target = credits
            tailId = credits.id
            duration = credits.duration
        }
        val gapId = gap?.id ?: 0
        val topologyReflow = gapId != nextGapId
        if (restoringGap != null && (restoringGap !== gap || !gapAnchors)) {
            clearGapRestore()
            resetLineTranslations()
            clearMoveSpace()
        }
        if (returningFromScrub && topologyReflow && gapAnchors && animate && !instant && mayMoveList()) {
            restoringGap = gap
        }
        returningFromScrub = false
        if (!gapAnchors || explicitJump || returnMovePending || userOwnsList()) openingGap = false
        if (topologyReflow) {
            gapSlotHeight = if (gapAnchors) measureGapSlot(gap) else LayoutParams.WRAP_CONTENT
            openingGap = gapAnchors && gap.gapBeforeOrdinal > 0 && !explicitJump && !returnMovePending && !userOwnsList()
            val old = displayed.indexOfFirst { it.id == nextGapId }
            if (old >= 0) {
                displayed = displayed.toMutableList().apply { removeAt(old) }
                ink.notifyItemRemoved(old)
                // Removing dots shifts an already prewarmed destination, not its playback deadline.
                if (pendingMovePosition > old) pendingMovePosition--
                if (pendingStaggerFrom > old) pendingStaggerFrom--
                if (moveStaggerFrom > old) moveStaggerFrom--
            }
            if (gap != null) {
                val at = gap.gapBeforeOrdinal
                displayed = displayed.toMutableList().apply { add(at, gap) }
                ink.notifyItemInserted(at)
            }
            nextGapId = gapId
            selected = displayed.indexOfFirst { it.id == selectedId }
        }
        val targetIndex = when {
            target == null -> NO_POSITION
            target.dots -> target.gapBeforeOrdinal
            target.lyric == null -> displayed.lastIndex
            gap != null && target.lyricIndex >= gap.gapBeforeOrdinal -> target.lyricIndex + 1
            else -> target.lyricIndex
        }
        if (timed) {
            val selectionChanged = targetIndex != selected
            val snap = instant || (!previewing && topologyReflow && userOwnsList())
            selected = targetIndex
            selectedTailId = tailId
            selectedDuration = duration
            if (explicitJump && (selected == NO_POSITION || !mayMoveList())) finishMoves()
            if (selected != NO_POSITION && mayMoveList() &&
                (selectionChanged || topologyReflow || snap || positionCorrectionRequested || moveNeedsRecovery)) {
                val anchor = layout.findViewByPosition(selected)
                val aligned = anchor != null && layout.getDecoratedTop(anchor) -
                    (anchor.layoutParams as LayoutParams).topMargin == paddingTop
                // A matching seek can finish the shared travel without starting a stagger on release.
                val seekReplacesMove = explicitJump && ((movesRunning && !movingScrub) || pendingMovePosition != NO_POSITION || pendingResize)
                if (!previewing && topologyReflow && gap == null && !selectionChanged && !snap && !explicitJump) {
                    layout.scrollToPositionWithOffset(selected, 0)
                } else if (topologyReflow || snap || seekReplacesMove ||
                    (pendingMovePosition != selected && (selectionChanged || !aligned))) {
                    val playbackMove = if (!previewing && playing && !explicitJump && !returnMovePending && target?.lyric != null &&
                        (selectionChanged || topologyReflow || moveNeedsRecovery ||
                            (timeline != null && currentTime < timeline.moveStartsAt))) timeline else null
                    val addedGap = if (gap != null && firstVisibleLyric >= gap.gapBeforeOrdinal) 1 else 0
                    val staggerFrom = if (playbackMove == null || firstVisibleLyric == Int.MAX_VALUE) selected else
                        minOf(selected, firstVisibleLyric + addedGap)
                    val departingId = if (playbackMove != null && selectionChanged && !topologyReflow &&
                        selectedId < displayed[selected].id) selectedId else NO_POSITION
                    moveTo(selected, snap, playbackMove, staggerFrom, departingId)
                }
                snapScaleChanges = snapScaleChanges || snap || !animate
            }
            if (!previewing && refreshChanged && !selectionChanged && !topologyReflow && !explicitJump && timeline != null &&
                target?.lyric != null) {
                if (pendingMovePosition == selected && pendingPlaybackMove) setPlaybackMoveTimes(timeline)
                else if (pendingMovePosition == NO_POSITION && !pendingResize && movesRunning && moveInPlaybackTime) {
                    refreshPlaybackMove(timeline)
                }
            }
        }
        if (timed && value.timing == "Word" && timeline != null && playing && animate &&
            !explicitJump && !userOwnsList() && !returnMovePending &&
            timeline.shouldFinishGroup(currentTime, frameMs)) {
            val time = currentTime + LyricMotion.wordLeadMs
            for (i in activeSweepRows.indices) {
                val row = activeSweepRows[i]
                val state = row.sweepState
                if (timeline.leavesWithGroup(row.lyricIndex, currentTime, state.lastWordEnd)) {
                    state.startTail(time)
                }
            }
        }
        positionCorrectionRequested = false
        explicitJump = false
        instant = false
        updateScrollBarVisibility()
        invalidate()
    }

    /** Hold a visible verse only when it follows a single row at the playback slot. */
    private fun measureGapSlot(gap: Row): Int {
        val next = gap.gapBeforeOrdinal
        if (next == 0 || nextGapId != 0 || selected != next - 1 || instant || explicitJump ||
            returnMovePending || userOwnsList() || !isLaidOut) return LayoutParams.WRAP_CONTENT
        val previous = findViewHolderForItemId(lyricRows[next - 1].id.toLong())?.itemView as? LyricInkView
            ?: return LayoutParams.WRAP_CONTENT
        val waiting = findViewHolderForItemId(lyricRows[next].id.toLong())?.itemView
            ?: return LayoutParams.WRAP_CONTENT
        // A restored list can still have off-screen or displaced holders from an earlier verse.
        if (!previous.isShown || !waiting.isShown || previous.height <= 0 || waiting.height <= 0 ||
            previous.y.roundToInt() != paddingTop || waiting.y >= height || previous.hasMultipleTextRows()) {
            return LayoutParams.WRAP_CONTENT
        }
        val pitch = previous.height + (previous.layoutParams as LayoutParams).bottomMargin
        return if (waiting.y.roundToInt() == paddingTop + pitch) pitch else LayoutParams.WRAP_CONTENT
    }

    private fun presentationLayoutReady() = isLaidOut && !isComputingLayout && !isLayoutRequested &&
        pendingMovePosition == NO_POSITION && !pendingResize

    private fun updateSweepRows() {
        if (scrubPreviewActive) return
        val time = currentTime + LyricMotion.wordLeadMs
        for (i in activeSweepRows.lastIndex downTo 0) {
            val row = activeSweepRows[i]
            val state = row.sweepState
            state.advanceTail(time)
            if (!state.active && !state.tailRunning) {
                activeSweepRows.removeAt(i)
                continue
            }
            state.observe(time)
            if (!state.active || lineTimeline?.contains(row.lyricIndex) == true) continue

            val view = findViewHolderForItemId(row.id.toLong())?.itemView
            if (view?.parent !== this) {
                state.retire(time)
                row.retiring = true
                blurTargetsDirty = true
                if (!state.tailRunning) activeSweepRows.removeAt(i)
            }
        }
    }

    private fun updateVisiblePresentation(snap: Boolean) {
        val now = SystemClock.uptimeMillis()
        retireDepartingRows()
        // Browsing and seeks invalidate the playback viewport. Wait for realignment
        // before using it for stagger again, even if a new move interrupts the return.
        val trackViewport = !browsing && (firstVisibleLyric != Int.MAX_VALUE ||
            (pendingMovePosition == NO_POSITION && !movesRunning))
        firstVisibleLyric = Int.MAX_VALUE
        for (i in 0 until childCount) {
            val view = getChildAt(i) as LyricInkView
            val position = getChildAdapterPosition(view)
            if (position == NO_POSITION) continue
            val row = displayed.getOrNull(position) ?: continue
            // 移除通知之后、布局趟之前，下标可能已经指向相邻行；按稳定 id 复核。
            if (getChildViewHolder(view).itemId != row.id.toLong()) continue
            updateInk(view, row, snap, now)
            // Dots are still unlit when the outgoing backing needs the room below the lead.
            val next = getChildAt(if (openingGap && position + 1 == selected) i + 2 else i + 1)
            view.updateBackingRoom(getChildAt(i - 1) as? LyricInkView, next, now)
            val visualTop = view.top + view.translationY
            if (trackViewport && visualTop < height && visualTop + view.visibleContentHeight(now) > 0f) {
                val ordinal = if (row.dots) row.gapBeforeOrdinal else row.lyricIndex
                if (ordinal >= 0) firstVisibleLyric = minOf(firstVisibleLyric, ordinal)
            }
        }
        updateSweepRows()
        // A bind or a backing height change may have requested layout while applying the presentation.
        if (presentationLayoutReady()) snapScaleChanges = false
    }

    /** Reserve the longer of the two row exits. Reduced motion keeps the original fade cutoff. */
    private fun dotsPresented(row: Row): Boolean {
        val lead = if (animate) LyricMotion.dotRowExitMs else LyricMotion.lineAlphaEnterMs
        return currentTime >= row.presentationAt && currentTime < row.end - lead
    }

    /** Publish a playback destination only when layout commits it, not while the move is queued. */
    private fun setMotionFocus(index: Int) {
        val overlap = index != NO_POSITION && lineTimeline?.overlapMove == true
        if (motionFocus == index && overlapHandoff == overlap) return
        overlapHandoff = overlap
        motionFocus = index
        blurHandoff = index != NO_POSITION
        blurTargetsDirty = true
    }

    private fun yieldsFocus(row: Row): Boolean {
        if (motionFocus == NO_POSITION || row.lyric == null) return false
        val timeline = lineTimeline ?: return false
        if (!timeline.contains(row.lyricIndex)) return lyricRows[motionFocus].id > row.singingSlotId
        return !overlapHandoff && timeline.yieldsTo(row.lyricIndex, motionFocus)
    }

    // Sample after layout and translation, including frame-clock handoffs while playback is paused.
    private fun retireDepartingRows() {
        if (scrubPreviewActive) return
        val timeline = lineTimeline ?: return
        val destinationId = displayed.getOrNull(selected)?.id ?: NO_POSITION
        val manual = userOwnsList()
        for (slot in emphasizedLyricIds.size() - 1 downTo 0) {
            val row = rows[emphasizedLyricIds.keyAt(slot) - 1]
            if (timeline.contains(row.lyricIndex)) continue
            if (!manual) {
                if (destinationId <= row.singingSlotId || pendingMovePosition != NO_POSITION) continue
                val view = findViewHolderForItemId(row.id.toLong())?.itemView as? LyricInkView
                if (view != null && moveProgress(view, row) <= 0f) continue
            }
            emphasizedLyricIds.delete(row.id)
            blurTargetsDirty = true
        }
        if (motionFocus != NO_POSITION && !timeline.beforeOnset(motionFocus, currentTime) &&
            !emphasizedLyricIds[lyricRows[motionFocus].id]) {
            setMotionFocus(NO_POSITION)
        }
    }

    private fun movingToCredits(): Boolean = creditRow != null && displayed.getOrNull(selected) === creditRow

    private fun moveProgress(view: LyricInkView, row: Row): Float =
        if (movesRunning && row.moveLayout == moveLayout &&
            (openingGap || movingToCredits() || (motionFocus != NO_POSITION && moveStaggerFrom != NO_POSITION)))
            row.move.progress(view.top + view.translationY) else 1f

    private fun leavingFocus(row: Row): Boolean = when {
        row.lyric == null -> false
        openingGap || movingToCredits() -> row.lyricIndex < selected
        else -> yieldsFocus(row)
    }

    private fun updateInk(view: LyricInkView, row: Row, snap: Boolean, now: Long) {
        val preview = scrubPreview
        val previewing = preview != null
        val sourceEmphasized = row.lyric != null && (preview?.index?.contains(row.lyricIndex, currentTime)
            ?: (lineTimeline?.contains(row.lyricIndex) == true))
        val emphasized = when {
            previewing -> sourceEmphasized
            row.dots -> dotsPresented(row)
            else -> row.lyric != null && emphasizedLyricIds[row.id]
        }
        val leadingSweep = !previewing && !emphasized && hasPlaybackAnchor && row.lyric != null &&
            row.sweepState.canLead(currentTime) && lineTimeline?.beforeOnset(row.lyricIndex, currentTime) == true
        val paintChanged = view.reduceMotion != !animate ||
            (view.position != currentTime && (sourceEmphasized || leadingSweep || view.paintsPlaybackTime(now)))
        view.setScrubPreview(preview?.mask?.toLong() ?: 0L, previewing)
        view.position = currentTime
        view.reduceMotion = !animate
        val focus = when {
            previewing -> LyricMotion.FocusMotion.NONE
            leavingFocus(row) -> LyricMotion.FocusMotion.EXIT
            !overlapHandoff && motionFocus != NO_POSITION && row.lyricIndex == motionFocus -> LyricMotion.FocusMotion.ENTER
            else -> LyricMotion.FocusMotion.NONE
        }
        if (row.dots) {
            view.interludeStart = row.begin
            view.interludeEnd = row.end
        }
        val manual = userOwnsList()
        val retirementStarted = view.setLinePresentation(
            emphasized, sourceEmphasized, leadingSweep, snap || !animate, now, focus, moveProgress(view, row),
            focusTop = if (manual) NO_POSITION else paddingTop,
            drawing = !isComputingLayout,
            backingPreview = if (!previewing && view.canAnimateBacking && hasPlaybackAnchor && !snap && !emphasized &&
                !manual && !returnMovePending && !explicitJump && focus == LyricMotion.FocusMotion.NONE) {
                lineTimeline?.backingPreview(row.lyricIndex, currentTime, frameMs) ?: 0f
            } else 0f,
            scrubPreview = previewing,
        )
        if (!previewing) {
            if (emphasized || leadingSweep) {
                if (row.retiring) {
                    row.retiring = false
                    blurTargetsDirty = true
                }
            } else if (retirementStarted && !row.retiring) {
                row.retiring = true
                blurTargetsDirty = true
            }
        }
        if (paintChanged) view.invalidate()
    }

    private fun sameIds(first: SparseBooleanArray, second: SparseBooleanArray): Boolean {
        if (first.size() != second.size()) return false
        for (i in 0 until first.size()) if (first.keyAt(i) != second.keyAt(i)) return false
        return true
    }

    private fun copyIds(from: SparseBooleanArray, to: SparseBooleanArray) {
        to.clear()
        for (i in 0 until from.size()) to.put(from.keyAt(i), true)
    }

    private fun updateBlur(now: Long): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        val effects = blurEffects ?: return false
        val value = song
        if (!blurEnabled || !hasPlaybackAnchor || value == null || value.timing == "None" || value.lines.isEmpty()) {
            for (i in 0 until childCount) (getChildAt(i) as LyricInkView).clearBlur()
            return false
        }
        if (scrubPreviewActive || scrubBlurRestoreAt != 0L) {
            // Newly bound rows must also start the eventual fade from zero.
            for (i in 0 until childCount) {
                val view = getChildAt(i) as LyricInkView
                rowFor(view)?.blur?.retarget(0f, now, snap = true)
                view.setBlurRadius(0, effects)
            }
            blurHandoff = false
            blurTargetsDirty = true
            return false
        }
        nextBlurTextIds.clear()
        for (i in 0 until childCount) {
            val view = getChildAt(i) as LyricInkView
            val row = rowFor(view) ?: continue
            if (row.lyric != null && !row.retiring && !yieldsFocus(row) && view.hasActiveTextSweep(now)) {
                nextBlurTextIds.put(row.id, true)
            }
        }
        if (!sameIds(blurTextIds, nextBlurTextIds)) {
            copyIds(nextBlurTextIds, blurTextIds)
            blurTargetsDirty = true
        }
        nextBlurFocus.clear()
        if (motionFocus != NO_POSITION) nextBlurFocus.put(motionFocus, true)
        for (i in 0 until emphasizedLyricIds.size()) {
            val row = rows.getOrNull(emphasizedLyricIds.keyAt(i) - 1) ?: continue
            if (row.lyric != null && !yieldsFocus(row)) nextBlurFocus.put(row.lyricIndex, true)
        }
        var gapBefore = NO_POSITION
        val gap = blurGap
        if (nextBlurFocus.size() == 0 && gap != null) {
            val view = findViewHolderForItemId(gap.id.toLong())?.itemView
            if (gap.gapBeforeOrdinal > 0 || (view != null && view.isShown && view.width > 0 && view.height > 0)) {
                gapBefore = gap.gapBeforeOrdinal
            }
        }
        if (nextBlurFocus.size() == 0 && gapBefore == NO_POSITION) {
            for (i in 0 until blurTextIds.size()) {
                val row = rows.getOrNull(blurTextIds.keyAt(i) - 1) ?: continue
                nextBlurFocus.put(row.lyricIndex, true)
            }
            if (nextBlurFocus.size() == 0) {
                // A short vocal gap is not a browsing gesture. Keep a single spatial reference.
                val anchor = lineTimeline?.anchor ?: NO_POSITION
                val fallback = when {
                    currentTime >= lyricEndMs -> value.lines.lastIndex
                    anchor != NO_POSITION -> anchor
                    else -> 0
                }
                nextBlurFocus.put(fallback, true)
            }
        }
        if (gapBefore != blurGapBeforeOrdinal || !sameIds(blurFocus, nextBlurFocus)) {
            blurGapBeforeOrdinal = gapBefore
            copyIds(nextBlurFocus, blurFocus)
            blurTargetsDirty = true
        }
        if (blurTargetsDirty) {
            for (row in rows) if (row.blur.initialized) {
                val follow = blurHandoff && !blurBrowsing && row.moveLayout == moveLayout
                row.blur.retarget(targetBlur(row), now, !animate, follow)
            }
            blurHandoff = false
            blurTargetsDirty = false
        }
        var running = false
        for (i in 0 until childCount) {
            val view = getChildAt(i) as LyricInkView
            val row = rowFor(view)
            if (row == null) {
                view.clearBlur()
                continue
            }
            if (!row.blur.initialized) row.blur.retarget(targetBlur(row), now, !animate)
            view.setBlurRadius(row.blur.radius(now, moveProgress(view, row)), effects)
            running = running || row.blur.running(now)
        }
        return running
    }

    private fun targetBlur(row: Row): Float {
        if (row.dots || blurBrowsing || (!row.retiring && blurTextIds[row.id])) return 0f
        val ordinal = if (row.lyric != null) row.lyricIndex else song?.lines?.lastIndex ?: return 0f
        val gap = blurGapBeforeOrdinal
        val radius = if (gap != NO_POSITION) {
            val relative = ordinal - gap
            LyricBlur.radius(if (relative < 0) relative else relative + 1)
        } else {
            var nearest = 18f
            for (i in 0 until blurFocus.size()) nearest = minOf(nearest, LyricBlur.radius(ordinal - blurFocus.keyAt(i)))
            nearest
        }
        return LyricBlur.offset(radius, blurOffsetPx)
    }

    private fun rowFor(child: View): Row? = rows.getOrNull(getChildViewHolder(child).itemId.toInt() - 1)

    /** Save screen coordinates before RecyclerView can consume the scroll during measure. */
    private fun captureMoveLayout(departingId: Int = NO_POSITION) {
        if (pendingMovePosition != NO_POSITION || pendingResize) return
        pendingBackingShare = 0.0
        var top = 0f
        var bottom = height.toFloat()
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val row = rowFor(child) ?: continue
            val visualTop = child.top + child.translationY
            row.moveSnapshot = moveLayout + 1L
            row.moveVisualTop = visualTop
            if (row.id == departingId && child is LyricInkView && child.backingSpaceToRelease > 0) {
                // Only the expanded share of the reserved slot contributes to travel.
                val visible = child.visibleContentHeight(lastClockSampleAt)
                val extra = child.backingSpaceToRelease - (child.height - visible)
                if (extra > 0) {
                    val pitch = visible + (child.layoutParams as LayoutParams).bottomMargin
                    pendingBackingShare = extra.toDouble() / pitch
                }
            }
            if (!movesRunning || row.moveLayout != moveLayout) row.move.reset(visualTop)
            val visualBottom = visualTop + child.height
            // Ignore prior extra-layout children when sizing the retained layout envelope.
            if (visualBottom > 0f && visualTop < height) {
                top = minOf(top, visualTop)
                bottom = maxOf(bottom, visualBottom)
            }
        }
        moveExtraPx = maxOf(height, ceil(bottom - top).toInt())
    }

    private fun clearMoveSpace() {
        if (moveExtraPx == 0) return
        moveExtraPx = 0
        requestLayout()
    }

    private fun prepareResize() {
        if (scrubPreviewActive || !animate || !isLaidOut || !isAttachedToWindow || !hasPlaybackAnchor || displayed.isEmpty() ||
            pendingResize || pendingMovePosition != NO_POSITION) return
        // Keep both playback and frame-clock handoffs on the geometry-only rebase path.
        if (movesRunning && (motionFocus != NO_POSITION || openingGap)) return
        captureMoveLayout()
        pendingResize = true
        pendingMoveDuration = selectedDuration
        schedulePlaybackFrame()
    }

    private fun setPlaybackMoveTimes(timeline: LyricLineTimeline) {
        pendingMoveAt = timeline.moveStartsAt
        pendingArrivalAt = timeline.moveArrivesAt
        pendingEarliestAt = timeline.moveEarliestAt
    }

    private fun refreshPlaybackMove(timeline: LyricLineTimeline) {
        setPlaybackMoveTimes(timeline)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val row = rowFor(child) ?: continue
            val position = getChildAdapterPosition(child)
            if (position == NO_POSITION || row.moveLayout != moveLayout) continue
            val stagger = LyricMotion.playbackStagger(position, selected, moveStaggerFrom, pendingMoveAt, pendingEarliestAt)
            row.move.reschedule(pendingMoveAt + stagger, pendingArrivalAt + stagger, currentTime)
        }
        applyLineMoves(lastClockSampleAt, currentTime)
    }

    private fun moveTo(
        position: Int, snap: Boolean, playbackMove: LyricLineTimeline?, staggerFrom: Int, departingId: Int,
    ) {
        val useMotion = animate && !snap && isLaidOut && isAttachedToWindow
        if (useMotion) {
            captureMoveLayout(departingId)
            pendingResize = false
            pendingMovePosition = position
            pendingMoveDuration = if (returnMovePending) LyricMotion.followReturnMs else selectedDuration
            pendingResponse = playbackMove?.response ?: 0.0
            val playbackSchedule = playbackMove?.takeUnless { it.moveStartsNaturally || it.overlapMove }
            pendingPlaybackMove = playbackSchedule != null
            pendingStaggerFrom = if (playbackMove == null) NO_POSITION else staggerFrom
            if (playbackSchedule != null) setPlaybackMoveTimes(playbackSchedule)
            if (playbackMove != null && !snapScaleChanges) {
                val incoming = findViewHolderForItemId(displayed[position].id.toLong())?.itemView as? LyricInkView
                incoming?.prepareBackingEnter(lastClockSampleAt, playbackMove.overlapMove)
            }
            schedulePlaybackFrame()
        } else {
            finishMoves()
            if (playbackMove != null && !playbackMove.overlapMove) setMotionFocus(playbackMove.anchor)
            snapToSelection = true
        }
        layout.scrollToPositionWithOffset(position, 0)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val position = pendingMovePosition
        val managed = position != NO_POSITION || pendingResize
        val tracking = managed || movesRunning
        super.onLayout(changed, l, t, r, b)
        moveLayout++
        if (!userOwnsList() && (scrubPreviewActive || playing || position != NO_POSITION || snapToSelection)) {
            // Keep the requested playback offset when LinearLayoutManager closes its end gap.
            val anchor = layout.findViewByPosition(selected)
            if (anchor != null) {
                val offset = paddingTop - layout.getDecoratedTop(anchor) + (anchor.layoutParams as LayoutParams).topMargin
                if (offset != 0) layout.offsetChildrenVertical(offset)
            }
        }
        snapToSelection = false
        if (!tracking) {
            // A clock correction can finish the entire batch before the final collapse layout.
            if (compensatingBacking) {
                resetLineTranslations()
                compensatingBacking = false
            }
            return
        }
        pendingMovePosition = NO_POSITION
        pendingResize = false
        if (userOwnsList()) {
            finishMoves()
            return
        }

        val gap = restoringGap
        if (scrubPreviewActive || gap != null || (!managed && movingScrub)) {
            // Layout owns all row heights, including wrapped text and changing backing vocals.
            // Translate the list as a unit; a geometry-only layout must not restart the clock.
            if (managed) {
                val now = maxOf(lastClockSampleAt, SystemClock.uptimeMillis())
                lastClockSampleAt = now
                if (gap != null) {
                    // The adapter already owns the final slot. Unfold its height and margin together
                    // in screen coordinates, without remeasuring the list on each animation frame.
                    val dots = layout.findViewByPosition(gap.gapBeforeOrdinal)
                    restorePitch = if (dots == null) 0f else (dots.height + (dots.layoutParams as LayoutParams).bottomMargin).toFloat()
                    restoreOffset = scrubLayoutOffset(gap)
                    scrubMove.followScrub(1f, now, continuing = false)
                } else {
                    scrubMove.followScrub(scrubLayoutOffset(null), now, continuing = movingScrub)
                }
                moveInPlaybackTime = false
                movingScrub = true
                moveStaggerFrom = NO_POSITION
            }
            applyLineMoves(lastClockSampleAt, currentTime)
            schedulePlaybackFrame()
            return
        }
        movingScrub = false
        val scheduledMove = position != NO_POSITION && pendingStaggerFrom != NO_POSITION
        if (position != NO_POSITION) {
            val destination = if (scheduledMove) displayed.getOrNull(position)?.lyricIndex else null
            setMotionFocus(destination ?: NO_POSITION)
        }
        val playbackScheduled = scheduledMove && pendingPlaybackMove
        // A geometry-only pass must place rows at the frame already sampled by playbackFrame.
        val frameAt = if (managed) SystemClock.uptimeMillis() else lastClockSampleAt
        val sourceTime = when {
            !managed && moveInPlaybackTime -> moveSourceSample
            moveInPlaybackTime || playbackScheduled -> samplePlayback(frameAt)
            else -> currentTime
        }
        val frameTime = maxOf(frameAt, lastClockSampleAt)
        // Overlap handoffs and missed prewarms start at layout with the row's own spring duration.
        val playbackMove = if (managed) playbackScheduled &&
            pendingArrivalAt - maxOf(sourceTime, pendingMoveAt) > frameMs
            else moveInPlaybackTime
        if (managed && !playbackMove) {
            pendingMoveAt = frameTime
            pendingEarliestAt = frameTime
            pendingArrivalAt = frameTime + pendingMoveDuration
        } else if (playbackScheduled) {
            // A late layout must not put an upper row's entire stagger in the past.
            pendingEarliestAt = maxOf(pendingEarliestAt, minOf(sourceTime, pendingMoveAt))
        }
        lastClockSampleAt = frameTime
        val previousTime = if (moveInPlaybackTime) sourceTime else frameTime
        val now = if (playbackMove) sourceTime else frameTime
        val shift = if (playbackMove == moveInPlaybackTime) 0L else now - previousTime
        moveInPlaybackTime = playbackMove
        if (managed) moveStaggerFrom = if (scheduledMove) pendingStaggerFrom else NO_POSITION
        var fallback = 0f
        var first = NO_POSITION
        var foundSnapshot = false
        if (managed) for (i in 0 until childCount) {
            val child = getChildAt(i)
            val row = rowFor(child) ?: continue
            if (row.moveSnapshot != moveLayout) continue
            val p = getChildAdapterPosition(child)
            if (p == NO_POSITION) continue
            if (!foundSnapshot || row.moveVisualTop + child.height > 0f) {
                fallback = row.moveVisualTop - child.top
                first = p
                foundSnapshot = true
            }
            if (row.moveVisualTop + child.height > 0f) break
        }
        val pivot = if (position != NO_POSITION) position else selected
        val staggerFrom = if (scheduledMove) pendingStaggerFrom else if (first == NO_POSITION) pivot else first
        val backingShare = if (scheduledMove) pendingBackingShare else 0.0
        // The old row keeps its drawing bounds until its backing disappears. Remove that
        // space from each destination above the pivot, including the retiring row itself.
        var releasedSpace = 0
        for (i in childCount - 1 downTo 0) {
            val child = getChildAt(i) as LyricInkView
            val row = rowFor(child) ?: continue
            val p = getChildAdapterPosition(child)
            if (p == NO_POSITION) continue
            if (openingGap && (p == pivot || (p > pivot && gapSlotHeight > 0))) {
                // Keep dots at the playback slot. Only a single-line exit holds the following verse.
                if (managed || row.moveLayout != moveLayout - 1L) {
                    val held = p > pivot && row.moveSnapshot == moveLayout
                    row.move.reset(if (held) row.moveVisualTop else child.top.toFloat())
                }
                row.moveLayout = moveLayout
                continue
            }
            if (p < pivot && leavingFocus(row)) releasedSpace += child.backingSpaceToRelease
            val top = (child.top + releasedSpace).toFloat()
            if (managed) {
                val visualTop = if (row.moveSnapshot == moveLayout) row.moveVisualTop else child.top + fallback
                if (row.moveSnapshot != moveLayout) row.move.reset(visualTop)
                else if (shift != 0L) row.move.shiftTime(shift)
                val stagger = if (scheduledMove) {
                    LyricMotion.playbackStagger(p, pivot, staggerFrom, pendingMoveAt, pendingEarliestAt)
                } else LyricMotion.stagger(maxOf(p, staggerFrom) - staggerFrom)
                val start = pendingMoveAt + stagger
                val end = if (scheduledMove) pendingArrivalAt + stagger else start + pendingMoveDuration
                // Only the incoming row and its followers travel the extra backing height.
                row.move.retarget(top, visualTop, start, end, now, if (p >= pivot) backingShare else 0.0,
                    response = if (scheduledMove) pendingResponse else 0.0,
                    keepEarlierStart = scheduledMove && p > pivot, replacePendingTiming = !scheduledMove)
            } else if (row.moveLayout == moveLayout - 1L) {
                row.move.rebase(top, now)
            } else {
                row.move.reset(top)
            }
            row.moveLayout = moveLayout
        }
        compensatingBacking = releasedSpace != 0
        applyLineMoves(frameTime, sourceTime)
        schedulePlaybackFrame()
    }

    // Only a surviving on-screen row can bridge the two layouts. A distant jump with no
    // common row goes directly to its destination rather than replaying skipped screens.
    private fun scrubLayoutOffset(gap: Row?): Float {
        var offset = 0f
        var nearest = Float.POSITIVE_INFINITY
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val row = rowFor(child) ?: continue
            if (row.moveSnapshot != moveLayout || row.dots) continue
            val top = row.moveVisualTop
            if (top >= height || top + child.height <= 0f) continue
            val distance = abs(top - paddingTop)
            if (distance < nearest) {
                nearest = distance
                offset = top - child.top + if (gap != null && row.id > gap.id) restorePitch else 0f
            }
        }
        return offset
    }

    private fun sampleLineMoves() {
        if (pendingMovePosition != NO_POSITION || pendingResize) return
        if (movesRunning && (!moveInPlaybackTime || currentTime != moveSourceSample)) {
            applyLineMoves(lastClockSampleAt, currentTime)
        }
    }

    private fun applyLineMoves(frameTime: Long, sourceTime: Long) {
        if (movingScrub) {
            movingScrub = scrubMove.sample(frameTime)
            movesRunning = movingScrub
            val gap = restoringGap
            val remaining = scrubMove.position
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (gap == null) {
                    setLineTranslation(child, remaining)
                    continue
                }
                val row = rowFor(child) ?: continue
                val offset = if (row.id > gap.id) restoreOffset - restorePitch else restoreOffset
                setLineTranslation(child, offset * remaining)
                if (row === gap) {
                    child.pivotY = 0f
                    child.scaleY = 1f - remaining
                }
            }
            if (!movesRunning) {
                clearGapRestore()
                clearMoveSpace()
            }
            return
        }
        val now = if (moveInPlaybackTime) sourceTime else frameTime
        if (moveInPlaybackTime) moveSourceSample = sourceTime
        val anchor = layout.findViewByPosition(selected)
        val pivot = (if (anchor == null) 0 else indexOfChild(anchor)).coerceAtLeast(0)
        lineMovesInFrame = false
        if (pivot < childCount) {
            // Keep the playback slot fixed and resolve any crossing outward from it.
            val top = placeMovingRow(pivot, now, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)
            var upperLimit = if (openingGap) Float.POSITIVE_INFINITY else top
            for (i in pivot - 1 downTo 0) upperLimit = placeMovingRow(i, now, Float.NEGATIVE_INFINITY, upperLimit - 1f)
            var lowerLimit = top
            for (i in pivot + 1 until childCount) lowerLimit = placeMovingRow(i, now, lowerLimit + 1f, Float.POSITIVE_INFINITY)
        }
        movesRunning = lineMovesInFrame
        if (!movesRunning) {
            openingGap = false
            moveInPlaybackTime = false
            if (pendingMovePosition == NO_POSITION && !pendingResize) clearMoveSpace()
        }
    }

    private var lineMovesInFrame = false
    private var compensatingBacking = false

    private fun placeMovingRow(index: Int, now: Long, minimum: Float, maximum: Float): Float {
        val child = getChildAt(index)
        val row = rowFor(child)
        var top = child.top.toFloat()
        if (row != null && row.moveLayout == moveLayout) {
            if (row.move.sample(now)) lineMovesInFrame = true
            top = row.move.position
        }
        val visualTop = top.coerceIn(minimum, maximum)
        setLineTranslation(child, visualTop - child.top)
        return visualTop
    }

    private fun setLineTranslation(child: View, offset: Float) {
        if (child.translationY == offset) return
        child.translationY = offset
    }

    private fun resetLineTranslations() {
        for (i in 0 until childCount) setLineTranslation(getChildAt(i), 0f)
    }

    private fun clearGapRestore() {
        val gap = restoringGap ?: return
        findViewHolderForItemId(gap.id.toLong())?.itemView?.scaleY = 1f
        restoringGap = null
        movingScrub = false
        movesRunning = false
    }

    private fun finishMoves() {
        clearGapRestore()
        setMotionFocus(NO_POSITION)
        openingGap = false
        pendingMovePosition = NO_POSITION
        pendingResize = false
        snapToSelection = false
        movesRunning = false
        movingScrub = false
        moveInPlaybackTime = false
        compensatingBacking = false
        clearMoveSpace()
        resetLineTranslations()
    }

    private fun isActiveVisible(): Boolean {
        if (song?.timing == "None") return false
        if (isAdapterPositionVisible(selected) || isAdapterPositionVisible(displayed.indexOfFirst { it.id == selectedTailId })) return true
        val first = layout.findFirstVisibleItemPosition()
        val last = layout.findLastVisibleItemPosition()
        return first != NO_POSITION && last != NO_POSITION && (first..last).any { displayed.getOrNull(it)?.dots == true }
    }

    private fun isAdapterPositionVisible(position: Int): Boolean {
        if (position !in displayed.indices) return false
        val first = layout.findFirstVisibleItemPosition()
        val last = layout.findLastVisibleItemPosition()
        return first != NO_POSITION && last != NO_POSITION && position in first..last
    }

    private fun updateScrollBarVisibility() {
        val keepVisible = !scrubPreviewActive && browsing && !touch && scrollState == SCROLL_STATE_IDLE &&
            song?.timing != "None" && !isActiveVisible()
        if (scrollState == SCROLL_STATE_IDLE && !keepVisible) isVerticalScrollBarEnabled = false
    }

    private fun focusOffset(): Int {
        // Landscape lyrics start below the track header, not at the top of the sheet.
        val anchor = if (sideBySide) .14f else .08f
        return ((anchor * height).roundToInt() - dp(2f)).coerceAtLeast(0)
    }
    private fun dp(value: Float) = (value * resources.displayMetrics.density).roundToInt()

    private fun spanStarts(song: LyricSong?): LongArray {
        if (song == null || song.timing == "None") return longArrayOf()
        val starts = HashSet<Long>()
        fun addVoice(voice: LyricVoice) {
            for (token in voice.tokens) {
                starts.add(token.begin)
                for (ruby in token.ruby) starts.add(ruby.begin)
            }
        }
        for (line in song.lines) {
            starts.add(line.begin)
            line.upperBackingBegin?.let { starts.add(it) }
            val paragraphBegin = line.paragraphBegin
            val paragraphEnd = line.paragraphEnd
            if (paragraphBegin != null && paragraphEnd != null && paragraphEnd > paragraphBegin) {
                starts.add(paragraphBegin)
            }
            addVoice(line.main)
            addVoice(line.background)
        }
        return starts.toLongArray().apply { sort() }
    }

    private fun makeRows(song: LyricSong?): List<Row> = buildList {
        if (song == null) return@buildList
        var end = 0L
        var id = 1
        for ((index, lyric) in song.lines.withIndex()) {
            val entry = lyric.entryBegin()
            val gapEnd = if (index == 0) entry else lyric.playbackBegin()
            val gap = gapEnd - end
            // Empty trailing paragraphs and zero-length markers have no upcoming vocal onset.
            if (song.timing != "None" && gap >= LyricMotion.interludeMinimum && gapEnd < lyric.end &&
                (lyric.main.hasLyricText() || lyric.background.hasLyricText())) {
                val gapPresentationAt = if (index == 0) end else end + 300L
                add(Row(id++, end, gapEnd, gapPresentationAt, 750, dots = true, gapBeforeOrdinal = index))
            }
            add(Row(id++, entry, lyric.end, lyric = lyric, lyricIndex = index))
            end = maxOf(end, lyric.end)
        }
        val creditNames = song.credits.filter { it.isNotBlank() }
        val credits = creditNames.takeIf { it.isNotEmpty() }?.joinToString(", ")
            ?.let { AppText.get(R.string.player_creators, it) }.orEmpty()
        val attribution = if (song.timing == "None") "" else when {
            song.translationAutomatic && song.pronunciationAutomatic -> AppText.get(R.string.player_automatic_translation_pronunciation)
            song.translationAutomatic -> AppText.get(R.string.player_automatic_translation)
            song.pronunciationAutomatic -> AppText.get(R.string.player_automatic_pronunciation)
            else -> ""
        }
        if (credits.isNotEmpty() || attribution.isNotEmpty()) {
            add(Row(id, end + 1000, Long.MAX_VALUE, end + 1000, 850, credits = credits, attribution = attribution))
        }
    }

    private inner class InkAdapter : Adapter<ViewHolder>() {
        init { setHasStableIds(true) }
        override fun getItemCount() = displayed.size
        override fun getItemId(position: Int) = displayed[position].id.toLong()
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LyricInkView(parent.context)
            view.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            return object : ViewHolder(view) {}
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it === AnnotationChange }) {
                val row = displayed[position]
                val view = holder.itemView as LyricInkView
                view.bind(row.lyric, song, row.credits, row.attribution, row.dots,
                    translation, showAgentNames, pronunciation, lyricFontWeight, layoutOptions.minimumFillFraction, phraseMatches, fontSnapshot,
                    row.sweepState)
                updateInk(view, row, snapScaleChanges, SystemClock.uptimeMillis())
                return
            }
            onBindViewHolder(holder, position)
        }


        override fun onViewAttachedToWindow(holder: ViewHolder) {
            val view = holder.itemView as LyricInkView
            view.translationY = 0f
            view.scaleY = 1f
            val preview = scrubPreview ?: return
            val row = rows.getOrNull(holder.itemId.toInt() - 1) ?: return
            if (row.lyric != null) {
                view.setScrubBacking(preview.index.contains(row.lyricIndex, currentTime), lastClockSampleAt)
            }
        }

        override fun onViewRecycled(holder: ViewHolder) {
            (holder.itemView as LyricInkView).clearBlur()
            super.onViewRecycled(holder)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val view = holder.itemView as LyricInkView
            view.clearBlur()
            val row = displayed[position]
            val serial = generation
            val timing = song?.timing ?: "None"
            view.translationY = 0f
            view.layoutParams = (view.layoutParams as LayoutParams).apply {
                height = if (row.dots) gapSlotHeight else LayoutParams.WRAP_CONTENT
                topMargin = if (timing == "None" && position == 0) dp(30f) else 0
                bottomMargin = when {
                    position == itemCount - 1 || (row.dots && gapSlotHeight > 0) -> 0
                    timing == "None" -> dp(40f)
                    else -> dp(20f)
                }
            }
            view.bind(row.lyric, song, row.credits, row.attribution, row.dots,
                translation, showAgentNames, pronunciation, lyricFontWeight, layoutOptions.minimumFillFraction, phraseMatches, fontSnapshot,
                row.sweepState)
            if (row.lyric != null) {
                view.setOnClickListener {
                    if (view.rowActivationAllowed && serial == generation && timing != "None") {
                        removeCallbacks(revealUnclaimedTap)
                        onSeek(row.begin)
                        sync(row.begin, playing, true)
                        onLyricSeek?.invoke()
                    }
                }
                view.isClickable = timing != "None"
            } else {
                view.setOnClickListener(null)
                view.isClickable = false
            }
            updateInk(view, row, snapScaleChanges, SystemClock.uptimeMillis())
            if (position == pendingMovePosition && pendingStaggerFrom != NO_POSITION && !snapScaleChanges) {
                view.prepareBackingEnter(lastClockSampleAt, lineTimeline?.overlapMove == true)
            }
        }
    }

    private companion object {
        // RecyclerView's default off-screen cache outside a drag.
        const val DEFAULT_ROW_CACHE = 2
    }
}
