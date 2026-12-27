package io.github.kid141252010.fantastic.lyrics

import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.data.LyricLayoutOptions

import android.content.Context
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.icu.text.BreakIterator
import android.os.Build
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import io.github.kid141252010.fantastic.ui.theme.LocalAmFonts
import io.github.kid141252010.fantastic.fonts.FontSnapshot
import io.github.kid141252010.fantastic.R
import java.text.Bidi
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Paints one actual wrapped row, then masks its glyphs AND glow together as in the APK. */
internal class LyricInkView(context: Context) : View(context) {
    /** Persist the takeover sample and progress, never pixels from a recycled or reflowed view. */
    internal class SweepState {
        var active = false
            private set
        private var startedThrough = Long.MIN_VALUE
        var settledThrough = Long.MIN_VALUE
            private set
        var playbackGeneration = 0
            private set
        private var naturalBegin = Long.MAX_VALUE
        var naturalEnd = Long.MIN_VALUE
            private set
        var lastWordEnd = Long.MAX_VALUE
            private set
        var tailAt = Long.MIN_VALUE
            private set
        var tailProgress = 0f
            private set
        var tailRunning = false
            private set

        fun activate(time: Long): Boolean {
            // A backwards output correction may revisit an old presentation group, not restart it.
            if (active || (settledThrough != Long.MIN_VALUE && time <= settledThrough)) return false
            active = true
            startedThrough = time
            settledThrough = Long.MIN_VALUE
            clearTail()
            return true
        }

        fun startTail(time: Long) {
            if (!active || tailAt != Long.MIN_VALUE || time >= naturalEnd) return
            tailAt = time
            tailRunning = true
        }

        fun advanceTail(time: Long) {
            if (!tailRunning) return
            // Playback time freezes on pause/buffering; an output correction cannot rewind the edge.
            tailProgress = maxOf(tailProgress, LyricMotion.fraction(time - tailAt, LyricMotion.tailSweepMs))
            if (tailProgress >= 1f) tailRunning = false
        }

        fun stopTail(finish: Boolean = false) {
            // Turning the effect off preserves the painted distance until normal timing catches up.
            if (finish && tailRunning) tailProgress = 1f
            tailRunning = false
        }

        private fun clearTail() {
            tailAt = Long.MIN_VALUE
            tailProgress = 0f
            tailRunning = false
        }

        // Match addTimedVoice/sealSweepRows before any holder exists. Paired readings
        // share their base time, while each visible ruby segment has its own clock.
        private fun collectVoiceTiming(voice: LyricVoice, pronunciation: Boolean): Long {
            var begin = Long.MAX_VALUE
            var bodyEnd = Long.MIN_VALUE
            var rubyEnd = Long.MIN_VALUE
            for (token in voice.tokens) {
                if (token.text.isBlank()) continue
                if (token.isTimed) {
                    begin = minOf(begin, token.begin)
                    bodyEnd = maxOf(bodyEnd, token.begin, token.end)
                }
                if (pronunciation) for (ruby in token.ruby) {
                    if ((ruby.begin != 0L || ruby.end != 0L) && ruby.text.isNotBlank()) {
                        begin = minOf(begin, ruby.begin)
                        rubyEnd = maxOf(rubyEnd, ruby.begin, ruby.end)
                    }
                }
            }
            // A voice without a timed body never creates animated cells, even with ruby.
            if (bodyEnd == Long.MIN_VALUE) return bodyEnd
            naturalBegin = minOf(naturalBegin, begin)
            return maxOf(bodyEnd, rubyEnd)
        }

        fun updateTiming(line: LyricLine, pronunciation: Boolean) {
            naturalBegin = Long.MAX_VALUE
            val mainEnd = line.main.tokens.lastOrNull { it.isTimed && it.text.isNotBlank() }?.end
            val backingEnd = line.backingWordEnd
            lastWordEnd = when {
                mainEnd == null -> backingEnd ?: Long.MAX_VALUE
                backingEnd == null -> mainEnd
                else -> maxOf(mainEnd, backingEnd)
            }
            naturalEnd = maxOf(collectVoiceTiming(line.main, pronunciation), collectVoiceTiming(line.background, pronunciation))
        }

        fun canLead(position: Long): Boolean = settledThrough == Long.MIN_VALUE &&
            position + LyricMotion.wordLeadMs >= naturalBegin

        fun observe(time: Long) {
            if (active) {
                startedThrough = maxOf(startedThrough, time)
            }
        }

        fun retire(time: Long): Boolean {
            if (!active) return false
            observe(time)
            active = false
            // This is real playback time: future words become lit, but gain no new glyph motion.
            settledThrough = startedThrough
            return true
        }

        fun reset() {
            active = false
            startedThrough = Long.MIN_VALUE
            settledThrough = Long.MIN_VALUE
            clearTail()
            playbackGeneration++
        }
    }

    private class Group(val begin: Long, val duration: Long, val count: Int) {
        val liftSpring = LyricMotion.LiftSpring(duration)
        val peak = .14f * (duration / 1000f - 1f).coerceIn(0f, 1f)
        val glowStrength = (duration / 1500f).coerceIn(0f, 1f)
        val glyphs = ArrayList<Glyph>()
        var rtl = false
    }

    private class Glyph(
        val start: Int, val end: Int, val x: Float, val width: Float, val inkWidth: Int,
        val rtl: Boolean, val token: LyricToken, val delay: Long, val group: Group?, val index: Int,
    ) {
        var envelope = 0f
        var halfGrowth = 0f
        var shift = 0f
        var liftPosition = 0.0
        var liftVelocity = 0.0
        var raster: Bitmap? = null
        var rasterLeft = 0f
        var rasterTop = 0
    }
    private class Sweep(
        val token: LyricToken, val start: Float, val end: Float, val extension: Float,
        val order: Int, val nextBegin: Long, val clearsPreviousRows: Boolean,
        val geometryOffset: Float,
        val part: LyricSpanPart? = null,
    ) {
        var from = start
        var target = end

        fun frontierAt(time: Long): Float {
            if (time >= nextBegin || time >= token.end) return target + geometryOffset
            var fraction = LyricMotion.fraction(time - token.begin, token.end - token.begin)
            // A later fragment must not light this row until the original sweep reaches it.
            if (part != null) {
                if (fraction < part.from) return Float.NaN
                if (fraction >= part.to) return target + geometryOffset
                fraction = (fraction - part.from) / (part.to - part.from)
            }
            return geometryOffset + from + (target - from) * fraction
        }
    }
    private class SweepRow(
        val x: Float, val width: Float, val rtl: Boolean, val readingLine: Int = -1,
        val ruby: Boolean = false,
        val backing: Boolean = false,
    ) {
        val pronunciation get() = readingLine >= 0
        val sweeps = ArrayList<Sweep>()
        var frontier = if (rtl) width else 0f
        var tailSample = Long.MIN_VALUE
        var tailFrom = 0f
        var tailOrigin = if (rtl) 0f else width
        var tailTarget = if (rtl) width else 0f
        var completedAt = Long.MAX_VALUE
    }
    private class Band(val top: Float, val bottom: Float, val baseline: Float, val sweepRow: SweepRow) {
        val glyphs = ArrayList<Glyph>()
    }

    private class RubyMotion(val glyph: Glyph, val pivotX: Float, val pivotY: Float)

    private class Block(
        val text: String, val paint: TextPaint, val layout: StaticLayout, val x: Float, val y: Float,
        val scaleX: Float = 1f, rightAligned: Boolean? = null,
    ) {
        val bands = ArrayList<Band>()
        var backing = false
        var translation = false
        var pronunciation = false
        var ruby = false
        var rubyMotion: RubyMotion? = null
        var writerCredit = false
        var attribution = false
        var agentName = false
        // Non-lyric blocks keep their center; lyrics pin the aligned bottom corner.
        val pivotX = x + when (rightAligned) {
            true -> layout.width * scaleX
            false -> 0f
            null -> layout.width * scaleX / 2f
        }
        val pivotY = y + if (rightAligned == null) layout.height / 2f else layout.height.toFloat()
    }

    private class SpanColumn(
        val token: LyricToken, val main: StaticLayout, val reading: StaticLayout?,
        val readingGap: Float,
        val ruby: List<RubyCell>, val baseCenter: Float, val mainOffset: Float,
        var width: Float, var gap: Float, var scale: Float, val offset: Int, val tokenIndex: Int,
        val grouped: Boolean, val total: Int, val sourceEnd: Int,
        val part: LyricSpanPart?, val hanOrKana: Boolean,
    )

    private class RubyCell(val token: LyricToken, val layout: StaticLayout, val gapAfter: Float) {
        val width = layout.width + gapAfter
    }

    private val density get() = resources.displayMetrics.density
    private fun dp(value: Float) = value * density
    private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val rasterCanvas = Canvas()

    private val mask = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bounds = Rect()
    private val glyphPath = Path()
    private val glyphRowClip = Path()
    private val glyphBounds = RectF()
    private val groups = ArrayList<Group>()
    private val sweepRows = ArrayList<SweepRow>()
    private var sweepState: SweepState? = null
    private var sweepPlaybackGeneration = -1
    private val blocks = ArrayList<Block>(6)
    private val attributionBadge = context.getDrawable(R.drawable.fantastic_lyrics_sparkles)!!.mutate().apply {
        setTint(Color.argb(LyricMotion.secondaryTextAlpha, 255, 255, 255))
    }
    private var builtWidth = -1
    private var fallbackLanguage = ""
    private var hasBackground = false
    private var backingAbove = false
    private var upperExtent = 0f
    private var previousRowBottom = Float.NEGATIVE_INFINITY
    private var backgroundVisible = false
    private var backingTargetVisible = false
    private var backingAt = 0L
    private var backingPlaybackElapsed = -1L
    private var backingHeightDuration = 0L
    private var backingHeightFrom = 0f
    private var backingAlphaFrom = 0f
    private var backingOpennessFrom = 0f
    private var paintedBackingAlpha = 0f
    private var backingScaleFrom = LyricMotion.backingScale
    private var backingEnterTravel = -1f
    private var backingExitTravel = 0f
    private var backingExitFadeTravel = 0f
    private var backingExitFollowsMove = false
    private var fixedBackingSlot = false
    private var foregroundPivotX = 0f
    private var foregroundPivotY = 0f
    private var backingPivotX = 0f
    private var backingPivotY = 0f
    private val backingGapPx = dp(22f)
    private val rowBottomPaddingPx = dp(10f)
    private var nextRowDistance = Float.POSITIVE_INFINITY
    private val rowPressInsetPx = dp(KARAOKE_ROW_MARGIN_DP).roundToInt()
    private var rowPressLeft = 0
    private var rowPressRight = 0
    private var rowPressBackground: DrawableWrapper? = null
    private var touchActivationAllowed = true
    internal val rowActivationAllowed: Boolean get() = touchActivationAllowed

    // Compare baselines, not block count: a single timed line can contain many word cells.
    internal fun hasMultipleTextRows(): Boolean {
        var baseline = Float.NaN
        for (block in blocks) {
            if (block.layout.lineCount > 1) return true
            val current = block.y + block.layout.getLineBaseline(0)
            if (baseline.isNaN()) baseline = current else if (baseline != current) return true
        }
        return false
    }

    private var collapsedContentHeight = 0
    private var expandedContentHeight = 0
    private var line: LyricLine? = null
    private var credits = ""
    private var creditsAttribution = ""
    private var interlude = false
    private var isWord = false
    private var isStatic = false
    private var showTranslation = true
    private var showAgentNames = false
    private var showPronunciation = false
    private var lyricFontWeight = 0
    private var fontSnapshot = FontSnapshot.System
    private var minimumFill = LyricLayoutOptions.DEFAULT.minimumFillFraction
    private var phraseMatches: LyricPhraseMatcher.Matches? = null
    private var scaleInitialized = false
    private var followingEnter = false
    private var scaleFrom = LyricMotion.normalScale
    private var scaleTarget = LyricMotion.normalScale
    private var scaleAt = 0L
    private var scaleDuration = 0L
    private var alphaFrom = 0f
    private var alphaTarget = 0f
    private var alphaAt = 0L
    private var alphaDuration = 0L
    private var exitPosition = Long.MIN_VALUE
    private var lastPaintedMaskTime = Long.MIN_VALUE
    private val wordSpring = LyricMotion.LiftSpring()
    private var wordLiftTime = Long.MIN_VALUE
    private var wordLiftReturnAt = Long.MIN_VALUE

    private var appliedBlurRadius = -1

    internal fun setBlurRadius(radius: Int, effects: LyricBlurEffects) {
        if (Build.VERSION.SDK_INT < 31 || appliedBlurRadius == radius) return
        setRenderEffect(effects.effect(radius))
        appliedBlurRadius = radius
    }

    internal fun clearBlur() {
        if (Build.VERSION.SDK_INT >= 31) {
            setRenderEffect(null)
        }
        appliedBlurRadius = -1
    }

    override fun onDetachedFromWindow() {
        clearBlur()
        super.onDetachedFromWindow()
    }

    var position = 0L
    private var emphasized = false
    private var sweepActive = false
    private var leadingSweep = false

    var reduceMotion = false
    internal val canAnimateBacking: Boolean get() = hasBackground && !isStatic && !reduceMotion
    var interludeStart = 0L
    var interludeEnd = 0L

    private var scrubPreview = false
    private var scrubPreviewMaskTime = 0L

    internal fun setScrubPreview(maskTime: Long, active: Boolean) {
        if (scrubPreview == active && (!active || scrubPreviewMaskTime == maskTime)) return
        if (scrubPreview != active) resetWordLift()
        scrubPreview = active
        scrubPreviewMaskTime = if (active) maskTime else 0L
        invalidate()
    }

    // Apply before RecyclerView measures the destination, including holders reused without a bind.
    internal fun setScrubBacking(visible: Boolean, now: Long) {
        if (hasBackground) setBackingVisibility(visible, snap = true, now = now)
    }

    private fun resetWordLift() {
        wordLiftTime = Long.MIN_VALUE
        wordLiftReturnAt = Long.MIN_VALUE
    }

    private fun sampleWordLift(glyph: Glyph) {
        val elapsed = wordLiftTime - (glyph.group?.begin ?: glyph.token.begin) - glyph.delay
        if (elapsed <= 0L) {
            glyph.liftPosition = 0.0
            glyph.liftVelocity = 0.0
            return
        }
        val spring = glyph.group?.liftSpring ?: wordSpring
        spring.sample(elapsed.toDouble())
        glyph.liftPosition = spring.rise
        glyph.liftVelocity = spring.riseVelocity
    }

    fun bind(
        line: LyricLine?,
        song: LyricSong?,
        credits: String,
        attribution: String,
        interlude: Boolean,
        translation: Boolean,
        agentNamesVisible: Boolean,
        pronunciation: Boolean,
        fontWeight: Int,
        minimumFill: Float,
        phraseMatches: LyricPhraseMatcher.Matches?,
        fontSnapshot: FontSnapshot,
        sweepState: SweepState,
    ) {
        val timing = song?.timing ?: "None"
        // Older cache entries have song-level language only. Never infer it from the UI locale.
        val language = song?.primaryLanguages?.singleOrNull() ?: song?.declaredLanguage.orEmpty()
        val sameLine = this.line === line && this.credits == credits &&
            this.creditsAttribution == attribution && this.interlude == interlude && this.sweepState === sweepState
        val wordModeChanged = isWord != (timing == "Word")
        val layoutChanged = !sameLine || wordModeChanged || fallbackLanguage != language || isStatic != (timing == "None") ||
            showTranslation != translation || showAgentNames != agentNamesVisible ||
            showPronunciation != pronunciation || lyricFontWeight != fontWeight || this.minimumFill != minimumFill ||
            this.phraseMatches !== phraseMatches || this.fontSnapshot.generation != fontSnapshot.generation
        if (!sameLine || wordModeChanged) {
            clearBlur()
            resetWordLift()
        }
        if (layoutChanged) builtWidth = -1
        this.line = line
        fallbackLanguage = language
        this.credits = credits
        this.creditsAttribution = attribution
        this.interlude = interlude
        isWord = timing == "Word"
        isStatic = timing == "None"
        showTranslation = translation
        showAgentNames = agentNamesVisible
        showPronunciation = pronunciation
        lyricFontWeight = fontWeight
        this.phraseMatches = phraseMatches
        this.minimumFill = minimumFill
        this.fontSnapshot = fontSnapshot
        this.sweepState = sweepState
        hasBackground = line?.background?.hasLyricText() == true
        backingAbove = !isStatic && line?.upperBackingBegin != null
        if (!sameLine) {
            emphasized = false
            sweepActive = false
            leadingSweep = false

            exitPosition = Long.MIN_VALUE
            scaleInitialized = false
            followingEnter = false
            lastPaintedMaskTime = Long.MIN_VALUE
            backgroundVisible = hasBackground && isStatic
            backingTargetVisible = backgroundVisible
            backingHeightDuration = 0L
            backingPlaybackElapsed = -1L
            paintedBackingAlpha = 0f
            backingEnterTravel = -1f
            backingExitTravel = 0f
            backingExitFadeTravel = 0f
            previousRowBottom = Float.NEGATIVE_INFINITY
            upperExtent = 0f
            fixedBackingSlot = false
            nextRowDistance = Float.POSITIVE_INFINITY
            alphaDuration = 0L
        }
        if (layoutChanged) {
            val nextBackground = if (line != null && !isStatic && !interlude) pressBackground() else null
            if (background !== nextBackground) background = nextBackground
            requestLayout()
        }
        invalidate()
    }


    private fun updateContentDescription() {
        val value = line
        val sharedAgentName = value?.let {
            it.main.hasLyricText() && it.background.hasLyricText() &&
                it.main.agentName.isNotBlank() && it.main.agentName == it.background.agentName
        } == true
        val mainAgentName = value?.takeIf {
            showAgentNames && it.main.hasLyricText() && (backingAbove || !sharedAgentName || !backgroundVisible)
        }?.main?.agentName
        val backgroundAgentName = value?.takeIf {
            showAgentNames && backgroundVisible && it.background.hasLyricText() && !(backingAbove && sharedAgentName)
        }?.background?.agentName
        contentDescription = when {
            interlude -> AppText.get(R.string.player_interlude)
            value != null -> buildList<String?> {
                fun voice(voice: LyricVoice, name: String?) {
                    add(voice.text)
                    add(visiblePronunciation(voice))
                    if (showTranslation) add(voice.translation)
                    add(name)
                }
                if (backgroundVisible && backingAbove) voice(value.background, backgroundAgentName)
                voice(value.main, mainAgentName)
                if (backgroundVisible && !backingAbove) voice(value.background, backgroundAgentName)
            }.filterNot { it.isNullOrBlank() }.joinToString(AppText.get(R.string.player_a11y_separator))
            else -> listOf(credits, creditsAttribution).filter(String::isNotBlank).joinToString(AppText.get(R.string.player_a11y_separator))
        }
    }

    private fun visiblePronunciation(voice: LyricVoice): String? = if (showPronunciation) {
        voice.pronunciation.ifBlank {
            voice.tokens.map { token ->
                token.pronunciation.trim().ifEmpty { token.ruby.joinToString("") { it.text } }
            }.filter(String::isNotEmpty).joinToString(" ")
        }
    } else null

    private fun DrawableWrapper.updatePressBounds() {
        val rect = bounds
        drawable?.setBounds(rect.left + rowPressLeft, rect.top, rect.left + rowPressRight, rect.bottom)
    }

    private fun pressBackground(): Drawable {
        rowPressBackground?.let { return it }
        return object : DrawableWrapper(checkNotNull(context.getDrawable(R.drawable.bg_lyrics_row_press))) {
            override fun onBoundsChange(bounds: Rect) {
                updatePressBounds()
            }
        }.also { rowPressBackground = it }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touchActivationAllowed = event.x >= rowPressLeft && event.x < rowPressRight &&
                (!fixedBackingSlot || withinBackingBounds(event.y, SystemClock.uptimeMillis()))
        }
        if (event.actionMasked == MotionEvent.ACTION_UP &&
            event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
        ) {
            // Cancel the deferred click when the user held the row.
            event.action = MotionEvent.ACTION_CANCEL
            return try {
                super.dispatchTouchEvent(event)
            } finally {
                event.action = MotionEvent.ACTION_UP
                touchActivationAllowed = true
            }
        }
        val handled = super.dispatchTouchEvent(event)
        if (!touchActivationAllowed) {
            // Cancel the scrolling container's deferred tap before restoring non-touch activation.
            cancelLongPress()
            isPressed = false
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touchActivationAllowed = true
        }
        return handled
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (width > 0 && builtWidth != width) build(width)
        val contentHeight = if (fixedBackingSlot) expandedContentHeight else currentBackingHeight(SystemClock.uptimeMillis())
        setMeasuredDimension(width, resolveSize(contentHeight, heightMeasureSpec))
    }

    private fun sweepBrightEdge(row: SweepRow, feather: Float): Float =
        if (row.rtl) minOf(row.width, row.frontier + feather) else maxOf(0f, row.frontier - feather)

    private fun sweepGradient(block: Block, row: SweepRow, feather: Float, fading: Boolean): LinearGradient {
        val active = if (block.backing) LyricMotion.background else LyricMotion.foreground
        val waiting = LyricMotion.waiting
        val high = if (fading) ((active - waiting) * 255f / (255 - waiting)).roundToInt() else active
        // Preserve the entry edge, but let the entire gradient travel beyond the line on exit.
        val bright = sweepBrightEdge(row, feather)
        val offset = block.x - row.x
        return LinearGradient((bright - offset) / block.scaleX, 0f, (row.frontier - offset) / block.scaleX, 0f,
            Color.argb(high, 255, 255, 255), if (fading) Color.TRANSPARENT else Color.argb(waiting, 255, 255, 255),
            Shader.TileMode.CLAMP)
    }

    fun setLinePresentation(
        emphasized: Boolean,
        sourceEmphasized: Boolean,
        leadingSweep: Boolean,
        snap: Boolean,
        now: Long,
        focus: LyricMotion.FocusMotion,
        progress: Float,
        focusTop: Int,
        drawing: Boolean,
        backingPreview: Float,
        scrubPreview: Boolean = false,
    ): Boolean {
        val state = sweepState
        if (!scrubPreview && state != null && sweepPlaybackGeneration != state.playbackGeneration) {
            resetWordLift()
            if (emphasized || leadingSweep || snap) lastPaintedMaskTime = Long.MIN_VALUE
            sweepPlaybackGeneration = state.playbackGeneration
        }
        if (!scrubPreview && isWord) state?.observe(position + LyricMotion.wordLeadMs)
        val retirementStarted = !scrubPreview && this.emphasized && !emphasized
        val sourceRetired = !scrubPreview && this.sweepActive && !sourceEmphasized

        // Sweep retirement follows source membership independently of row translation.
        val sweepRetired = !scrubPreview && isWord && !sourceEmphasized &&
            state?.retire(position + LyricMotion.wordLeadMs) == true
        val entering = focus == LyricMotion.FocusMotion.ENTER
        val fadingOut = alphaTarget == 0f && alphaDuration > 0L && now < alphaAt + alphaDuration
        val exiting = focus == LyricMotion.FocusMotion.EXIT &&
            (exitPosition != Long.MIN_VALUE || (progress > 0f && (this.emphasized || emphasized || fadingOut)))
        val oldScale = scaleTarget
        val oldAlpha = alphaTarget
        val presentationChanged = !scaleInitialized || emphasized != this.emphasized || leadingSweep != this.leadingSweep ||
            ((snap || reduceMotion) && (scaleDuration != 0L || alphaDuration != 0L))
        if (!scaleInitialized) {
            scaleFrom = LyricMotion.normalScale
            scaleTarget = scaleFrom
            scaleDuration = 0L
            alphaFrom = 0f
            alphaTarget = 0f
            alphaDuration = 0L
        }
        val lit = emphasized && !exiting
        // Independent backing previews change scale, not lyric brightness.
        val preview = when {
            scrubPreview || !canAnimateBacking || entering || snap -> 0f
            // Onset can skip the last preview frame. Finish both scales together.
            lit && backingEnterTravel > 0f -> 1f
            else -> backingPreview
        }
        val target = if (lit || entering) 1f else LyricMotion.normalScale
        val ink = if (lit) 1f else 0f
        if (!exiting || snap || reduceMotion) exitPosition = Long.MIN_VALUE
        if ((!entering && preview == 0f) || snap || reduceMotion) followingEnter = false
        if (!scrubPreview && interlude && !reduceMotion && interludeEnd - position <= LyricMotion.dotRowExitMs) {
            exitDots(now, snap || !scaleInitialized)
        } else if (snap || reduceMotion) {
            resetWordLift()
            scaleFrom = target
            scaleTarget = target
            scaleDuration = 0L
            alphaFrom = ink
            alphaTarget = alphaFrom
            alphaDuration = 0L
        } else {
            val startsExit = exiting && exitPosition == Long.MIN_VALUE
            if (!scrubPreview && (leadingSweep || emphasized) && !this.leadingSweep && !this.emphasized) resetWordLift()
            else if ((startsExit || retirementStarted || sourceRetired) && wordLiftTime != Long.MIN_VALUE &&
                wordLiftReturnAt == Long.MIN_VALUE) {
                wordLiftReturnAt = now
            }
            // A completed or absent move has no intermediate frames. Fade in place instead of snapping.
            if (exiting && (progress < 1f || exitPosition != Long.MIN_VALUE)) followExit(progress, now)
            else updateEmphasis(entering, progress, preview, lit, now, scrubPreview)
        }
        scaleInitialized = true
        this.emphasized = emphasized
        this.sweepActive = sourceEmphasized
        this.leadingSweep = leadingSweep

        if (hasBackground) {
            val visualTop = top + translationY
            val follow = entering && !isStatic && !snap && !reduceMotion && focusTop >= 0
            if (follow) {
                // The row spring is sampled once before drawing, including its stagger.
                if (drawing && visualTop >= focusTop && (progress < 1f || visualTop == focusTop.toFloat())) {
                    followBackingEnter(progress, now)
                }
            } else if (preview > 0f) {
                followBackingEnter(preview, now, reserveSlot = false)
            } else {
                val show = isStatic || lit
                setBackingVisibility(show, scrubPreview || isStatic || snap || reduceMotion || (show && backingEnterTravel >= 0f), now)
                if (!show && backingHeightDuration > 0L) {
                    if (exitPosition != Long.MIN_VALUE) {
                        if (backingPlaybackElapsed < 0L) backingAt += position - now
                        backingPlaybackElapsed = maxOf(backingPlaybackElapsed, position - backingAt)
                    } else if (backingPlaybackElapsed >= 0L) {
                        // A seek can change position discontinuously. Resume from the last displayed sample.
                        backingAt = now - backingPlaybackElapsed
                        backingPlaybackElapsed = -1L
                    }
                }
                if (exiting && backingHeightDuration > 0L) fixedBackingSlot = true
                if (exiting) backingExitFollowsMove = true
            }
            if (drawing && !backingTargetVisible && backingHeightDuration > 0L && focusTop >= 0) {
                // Only an upper voice leaves the viewport with the group's top edge.
                // A lower voice can still be fully visible there. Neither fade changes the lead's path.
                val collapse = if (exitPosition != Long.MIN_VALUE) progress else 0f
                val fade = when {
                    !backingAbove || visualTop >= focusTop -> collapse
                    visualTop <= 0f -> 1f
                    else -> maxOf(collapse, 1f - visualTop / focusTop)
                }
                if (fade > backingExitFadeTravel || collapse > backingExitTravel) {
                    backingExitFadeTravel = maxOf(backingExitFadeTravel, fade)
                    backingExitTravel = maxOf(backingExitTravel, collapse)
                    invalidate()
                }
            }
        }
        if (presentationChanged || oldScale != scaleTarget || oldAlpha != alphaTarget) invalidate()
        return retirementStarted || (sweepRetired && !emphasized)
    }

    private fun exitDots(now: Long, snap: Boolean) {
        // Backdate a late frame to the natural boundary. Let a running fade finish during pause.
        val end = now + (interludeEnd - position)
        if (snap || emphasized) {
            scaleFrom = if (snap) 1f else currentScale(now)
            alphaFrom = if (snap) 1f else currentAlpha(now)
            scaleTarget = LyricMotion.normalScale
            alphaTarget = 0f
            scaleDuration = LyricMotion.scaleExitMs
            alphaDuration = LyricMotion.lineAlphaEnterMs
            scaleAt = end - scaleDuration
            alphaAt = end - alphaDuration
        } else {
            scaleAt = minOf(scaleAt, end - scaleDuration)
            alphaAt = minOf(alphaAt, end - alphaDuration)
        }
    }

    private fun updateEmphasis(entering: Boolean, progress: Float, preview: Float, singing: Boolean, now: Long, scrubbing: Boolean) {
        if (scrubbing) {
            updateScrubEmphasis(singing, now)
            return
        }
        val scale = if (singing || entering) 1f else LyricMotion.normalScale
        if (preview > 0f || (entering && (followingEnter || (progress > 0f && progress < 1f)))) {
            if (!followingEnter) {
                scaleFrom = currentScale(now)
                scaleTarget = scaleFrom
                scaleDuration = 0L
                followingEnter = true
            }
            val travel = if (preview > 0f) preview else progress
            scaleTarget = maxOf(scaleTarget, scaleFrom + (1f - scaleFrom) * travel)
            // Only actual playback travel lights a line early. A stationary intro also has ENTER focus.
            if (entering && !isWord && !isStatic) {
                alphaTarget = maxOf(currentAlpha(now), progress)
                alphaDuration = 0L
                return
            }
        } else if ((!entering || progress > 0f) && scaleTarget != scale) {
            scaleFrom = currentScale(now)
            scaleTarget = scale
            scaleAt = now + when {
                !interlude -> 0L
                singing -> LyricMotion.scaleEnterDelayMs
                else -> LyricMotion.scaleExitDelayMs
            }
            scaleDuration = if (singing || entering) LyricMotion.scaleEnterMs else LyricMotion.scaleExitMs
        }
        val ink = if (singing) 1f else 0f
        if (alphaTarget == ink) return
        // The word mask already controls how much of the line is lit on the first frame.
        if (singing && isWord && !interlude) {
            alphaTarget = ink
            alphaDuration = 0L
            return
        }
        alphaFrom = currentAlpha(now)
        alphaTarget = ink
        alphaAt = if (interlude && singing) now + LyricMotion.lineAlphaEnterDelayMs else now
        alphaDuration = if (singing || interlude) LyricMotion.lineAlphaEnterMs else LyricMotion.lineAlphaExitMs
    }

    private fun updateScrubEmphasis(singing: Boolean, now: Long) {
        val scale = if (singing) 1f else LyricMotion.normalScale
        if (scaleTarget != scale) {
            scaleFrom = currentScale(now)
            scaleTarget = scale
            scaleAt = now
            scaleDuration = LyricMotion.scrubFollowMs
        }
        if (isWord && singing) {
            // The shared clock already gates the bright edge; don't hide it behind a second fade.
            alphaTarget = 1f
            alphaDuration = 0L
            return
        }
        val ink = if (singing) 1f else 0f
        if (alphaTarget != ink) {
            alphaFrom = currentAlpha(now)
            alphaTarget = ink
            alphaAt = now
            alphaDuration = LyricMotion.scrubFollowMs
        }
    }

    /** Sample the actual ink once, even if a quick phrase has not finished fading in. */
    private fun followExit(progress: Float, now: Long) {
        if (exitPosition == Long.MIN_VALUE) {
            scaleFrom = currentScale(now)
            alphaFrom = currentAlpha(now)
            // A timed fade may already be running when the first movement frame arrives.
            scaleTarget = scaleFrom
            alphaTarget = alphaFrom
            exitPosition = position
            scaleDuration = 0L
            alphaDuration = 0L
        }
        // Only playback time advances this fade. A shortened move must finish it by arrival.
        if (alphaTarget > 0f) {
            val fade = maxOf(progress, LyricMotion.fraction(position - exitPosition, LyricMotion.lineAlphaExitMs))
            alphaTarget = minOf(alphaTarget, alphaFrom * (1f - LyricMotion.retirement.getInterpolation(fade)))
        }
        scaleTarget = minOf(scaleTarget, scaleFrom + (LyricMotion.normalScale - scaleFrom) * progress)
    }

    // Layout travel is independent of the backing's painted bounds.
    // Upper rows aim at the collapsed position from the first frame of a handoff.
    val backingSpaceToRelease: Int
        get() = if (hasBackground && backgroundVisible) (height - collapsedContentHeight).coerceAtLeast(0) else 0

    fun visibleContentHeight(now: Long): Int =
        if (fixedBackingSlot) currentBackingHeight(now).coerceAtMost(height) else height

    fun updateBackingRoom(previous: LyricInkView?, next: View?, now: Long) {
        if (!backgroundVisible || isStatic) return
        val distance = if (next == null) Float.POSITIVE_INFINITY else next.y - y
        val distanceChanged = distance != nextRowDistance
        val needsRedraw = backingAbove || minOf(distance, nextRowDistance) < backingPivotY + rowBottomPaddingPx
        nextRowDistance = distance
        val above = if (backingAbove) {
            val bottom = when {
                previous == null -> Float.NEGATIVE_INFINITY
                backingTargetVisible && previous.isClosingLowerVoice() -> handoffBottom(previous, now)
                else -> previous.y + previous.occupiedBottom(now)
            }
            // A tall first voice also needs room above it while unfolding at the playback slot.
            (if (backingTargetVisible && backingHeightDuration > 0L) maxOf(0f, bottom) else bottom) - y
        } else Float.NEGATIVE_INFINITY
        if (!distanceChanged && above == previousRowBottom) return
        previousRowBottom = above
        if (needsRedraw) invalidate()
    }

    private fun isClosingLowerVoice() = backgroundVisible && !backingAbove && !backingTargetVisible

    private fun handoffBottom(previous: LyricInkView, now: Long): Float {
        // Reserve only the shrinking slot. Hit testing still uses the actual painted bounds.
        val bottom = previous.y + previous.currentBackingHeight(now)
        if (previous.paintedBackingAlpha <= 0f || currentBackingExpansion(now) <= 0f) return bottom

        // Rows are sampled top to bottom before drawing. If our ink extends above our slot,
        // apply the tighter clearance to the departing lower voice, not the incoming one.
        val offset = backingOffsetY(currentBackingOpenness(now), upperInset(now))
        val inkTop = y + upperInkTop(offset, currentBackingScale(now))
        if (inkTop < y && inkTop > bottom && inkTop < previous.y + previous.occupiedBottom(now)) {
            previous.nextRowDistance = minOf(previous.nextRowDistance, inkTop - previous.y)
            previous.invalidate()
        }
        return bottom
    }

    private fun occupiedBottom(now: Long): Float = when {
        backingAbove -> collapsedContentHeight + upperInset(now)
        !backgroundVisible || paintedBackingAlpha <= 0f -> collapsedContentHeight.toFloat()
        else -> expandedContentHeight + backingOffsetY(currentBackingOpenness(now), 0f)
    }

    private fun withinBackingBounds(localY: Float, now: Long): Boolean {
        if (backingAbove && paintedBackingAlpha <= 0f && localY < upperInset(now)) return false
        return localY < occupiedBottom(now)
    }

    // A staggered follower may still occupy part of the reserved space below the lead.
    private fun upperInset(now: Long): Float = if (!backgroundVisible || !backingAbove) 0f else
        minOf(upperExtent * currentBackingExpansion(now), (nextRowDistance - collapsedContentHeight).coerceAtLeast(0f))

    fun prepareBackingEnter(now: Long, overlap: Boolean) {
        if (!hasBackground || isStatic || fixedBackingSlot) return
        if (!backingTargetVisible) {
            if (overlap) return
            setBackingVisibility(true, false, now)
            backingEnterTravel = 0f
        } else if (backingHeightDuration == 0L) return
        fixedBackingSlot = true
        if (!isLayoutRequested) requestLayout()
    }

    private fun followBackingEnter(progress: Float, now: Long, reserveSlot: Boolean = true) {
        if (!canAnimateBacking || progress <= 0f || progress <= backingEnterTravel) return
        if (backingTargetVisible && backingHeightDuration == 0L) return
        if (progress == 1f) {
            setBackingVisibility(true, true, now)
            return
        }
        if (backingEnterTravel < 0f) {
            // Keep the visible fraction if an already singing voice starts moving.
            if (backingTargetVisible) {
                backingHeightFrom = currentBackingExpansion(now)
                backingOpennessFrom = currentBackingOpenness(now)
                backingAlphaFrom = paintedBackingAlpha
                backingScaleFrom = currentBackingScale(now)
            } else setBackingVisibility(true, false, now)
        }
        backingEnterTravel = progress
        fixedBackingSlot = reserveSlot
        if (!reserveSlot && currentBackingHeight(now) != height) requestLayout()
        invalidate()
    }

    private fun setBackingVisibility(show: Boolean, snap: Boolean, now: Long) {
        if (show == backingTargetVisible && (!snap || (backingHeightDuration == 0L && !fixedBackingSlot))) return
        // A reversal starts at the displayed height, opacity and scale of the previous transition.
        if (!snap) {
            backingHeightFrom = currentBackingExpansion(now)
            backingOpennessFrom = currentBackingOpenness(now)
            backingAlphaFrom = paintedBackingAlpha
            backingScaleFrom = currentBackingScale(now)
        }
        backingTargetVisible = show
        backingAt = now
        backingPlaybackElapsed = -1L
        backingEnterTravel = -1f
        backingExitTravel = 0f
        backingExitFollowsMove = false
        backingExitFadeTravel = 0f
        fixedBackingSlot = false
        backingHeightDuration = when {
            snap -> 0L
            show -> LyricMotion.backingEnterMs
            else -> LyricMotion.backingExitScaleMs
        }
        if (show || snap) {
            val rebuild = show != backgroundVisible
            setBackgroundVisible(show)
            if (rebuild || currentBackingHeight(now) != height) requestLayout()
        }
        invalidate()
    }

    private fun setBackgroundVisible(visible: Boolean) {
        if (backgroundVisible == visible) return
        backgroundVisible = visible
        builtWidth = -1
        updateContentDescription()
    }

    private fun backingElapsed(now: Long) = if (backingPlaybackElapsed >= 0L) backingPlaybackElapsed else now - backingAt

    private fun backingProgress(now: Long, duration: Long): Float {
        if (backingEnterTravel >= 0f) return backingEnterTravel
        if (backingExitFollowsMove) return backingExitTravel
        return maxOf(backingExitTravel, LyricMotion.line.getInterpolation(LyricMotion.fraction(backingElapsed(now), duration)))
    }

    private fun backingFadeProgress(now: Long): Float {
        if (backingHeightDuration == 0L) return 1f
        if (backingTargetVisible) return backingProgress(now, LyricMotion.backingEnterMs)
        if (backingExitFollowsMove) return backingExitFadeTravel
        val fade = LyricMotion.retirement.getInterpolation(
            LyricMotion.fraction(backingElapsed(now), LyricMotion.backingExitAlphaMs))
        return maxOf(fade, backingExitFadeTravel)
    }

    private fun backingValue(from: Float, progress: Float): Float =
        if (backingTargetVisible) from + (1f - from) * progress else from * (1f - progress)

    private fun currentBackingOpenness(now: Long) = backingValue(backingOpennessFrom, backingFadeProgress(now))

    // The backing's near edge moves away from the lead; neither voice is revealed by clipping.
    private fun backingOffsetY(openness: Float, inset: Float): Float {
        val remaining = 1f - openness
        val closedGap = backingGapPx * remaining * remaining * (1f + 2f * openness)
        return if (backingAbove) inset - upperExtent + closedGap else -closedGap
    }

    private fun upperInkTop(offset: Float, scale: Float): Float =
        backingPivotY + offset - (upperExtent - backingGapPx) * scale

    private fun backingPaintAlpha(alpha: Float, offset: Float, scale: Float): Float {
        if (isStatic || alpha <= 0f) return alpha
        val clearance = if (backingAbove) {
            upperInkTop(offset, scale) - previousRowBottom
        } else nextRowDistance - (backingPivotY + offset)
        val limit = if (backingTargetVisible) alpha else minOf(alpha, paintedBackingAlpha)
        return minOf(limit, (clearance / rowBottomPaddingPx).coerceAtLeast(0f))
    }

    private fun currentBackingScale(now: Long): Float {
        val target = if (backingTargetVisible) 1f else LyricMotion.backingScale
        if (backingHeightDuration == 0L) return target
        return backingScaleFrom + (target - backingScaleFrom) * backingProgress(now, backingHeightDuration)
    }

    private fun currentBackingExpansion(now: Long): Float = backingValue(backingHeightFrom,
        if (backingHeightDuration == 0L) 1f else backingProgress(now, backingHeightDuration))

    private fun currentBackingHeight(now: Long): Int = collapsedContentHeight +
        ((expandedContentHeight - collapsedContentHeight) * currentBackingExpansion(now)).roundToInt()

    private fun updateBackingMotion(now: Long) {
        if (backingHeightDuration == 0L || backingEnterTravel >= 0f) return
        val finished = if (backingExitFollowsMove) backingExitTravel >= 1f
            else backingElapsed(now) >= maxOf(backingHeightDuration, LyricMotion.backingExitAlphaMs)
        if (finished) {
            backingHeightDuration = 0L
            backingExitFollowsMove = false
            fixedBackingSlot = false
            setBackgroundVisible(backingTargetVisible)
            requestLayout()
        } else if (!fixedBackingSlot && currentBackingHeight(now) != height) requestLayout()
    }

    private fun currentScale(now: Long): Float {
        if (scaleDuration == 0L) return scaleTarget
        return scaleFrom + (scaleTarget - scaleFrom) * LyricMotion.line.getInterpolation(
            LyricMotion.fraction(now - scaleAt, scaleDuration))
    }
    internal val currentLineScale: Float get() = currentScale(SystemClock.uptimeMillis())

    private fun currentAlpha(now: Long): Float = if (alphaDuration == 0L) alphaTarget else
        alphaFrom + (alphaTarget - alphaFrom) * LyricMotion.retirement.getInterpolation(
            LyricMotion.fraction(now - alphaAt, alphaDuration))

    // The word clock can reach a short first token before the paragraph owns any line ink.
    private fun currentSweepAlpha(now: Long): Float = if (leadingSweep) 1f else currentAlpha(now)

    // Translation and blur move a cached display list. Only live ink needs the playback clock in onDraw.
    internal fun paintsPlaybackTime(now: Long): Boolean = interlude || backingHeightDuration > 0L ||
        (isWord && (sweepActive || currentSweepAlpha(now) > 0f || wordLiftReturnAt != Long.MIN_VALUE))

    internal fun hasActiveTextSweep(now: Long): Boolean {
        val model = line ?: return false
        val state = sweepState
        if (state != null && !state.tailRunning && state.settledThrough != Long.MIN_VALUE) return false
        if (!isWord || interlude || visibility != VISIBLE || alpha <= 0f || currentSweepAlpha(now) <= 0f) return false
        val time = position + LyricMotion.wordLeadMs
        val backingVisible = backgroundVisible && backingValue(backingAlphaFrom, backingFadeProgress(now)) > 0f
        if (builtWidth <= 0) {
            if (state?.tailRunning == true) return true
            // A rebind/layout invalidation must not inspect the previous line's geometry.
            return hasUnbuiltTextSweep(model.main, time) ||
                (backingVisible && hasUnbuiltTextSweep(model.background, time))
        }
        for (index in sweepRows.indices) {
            val row = sweepRows[index]
            if (row.backing && !backingVisible) continue
            if (row.pronunciation && !showPronunciation) continue
            if (state != null && state.tailAt != Long.MIN_VALUE && row.sweeps.isNotEmpty()) {
                if (state.tailRunning) {
                    row.prepareTail(state.tailAt)
                    if (row.tailFrom != row.tailTarget) return true
                    continue
                }
                if (state.tailProgress >= 1f) continue
            }
            if (hasActiveTextSweep(row, time)) return true
        }
        return false
    }

    private fun hasActiveTextSweep(row: SweepRow, time: Long): Boolean {
        if (time >= row.completedAt || row.width <= 0f) return false
        val feather = dp(LyricMotion.featherDp)
        var frontier = if (row.rtl) row.width else 0f
        var active = false
        for (index in row.sweeps.indices) {
            val sweep = row.sweeps[index]
            if (time < sweep.token.begin) continue
            val next = sweep.frontierAt(time)
            if (next.isNaN()) continue
            val moving = next != sweep.target + sweep.geometryOffset && sweep.target != sweep.from
            val ahead = if (row.rtl) next < frontier else next > frontier
            if (ahead) {
                frontier = next
                active = moving
            } else if (next == frontier && moving) active = true
        }
        return active && if (row.rtl) frontier < row.width && frontier > -feather else
            frontier > 0f && frontier < row.width + feather
    }


    private fun hasUnbuiltTextSweep(voice: LyricVoice, time: Long): Boolean {
        val tokens = voice.tokens
        if (tokens.none { it.isTimed && it.text.isNotBlank() }) return false
        var nextBegin = Long.MAX_VALUE
        for (index in tokens.lastIndex downTo 0) {
            val token = tokens[index]
            if (token.text.isBlank()) continue
            if (showPronunciation) for (rubyIndex in token.ruby.indices) {
                val ruby = token.ruby[rubyIndex]
                if (ruby.text.isNotBlank() && time >= ruby.begin && time < ruby.end) return true
            }
            if (!token.isTimed) continue
            if (time >= token.begin && time < token.end && time < nextBegin) return true
            nextBegin = token.begin
        }
        return false
    }

    private fun lyricPaint(size: Float, weight: Int, customize: Boolean = true): TextPaint {
        val custom = if (customize) lyricFontWeight else 0
        val actualWeight = if (custom == 0) weight else custom
        return TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.WHITE
            textSize = sp(size)
            typeface = LocalAmFonts.typeface(context, size, actualWeight, fontSnapshot, exactWeight = custom != 0)
                ?: if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, actualWeight, false)
            else Typeface.create(if (actualWeight in 500..699) "sans-serif-medium" else "sans-serif",
                if (actualWeight >= 700) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun textLayout(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        rightAligned: Boolean? = null,
        staticLineHeight: Boolean = false,
    ): StaticLayout {
        val direction = TextDirectionHeuristics.ANYRTL_LTR
        val opposite = rightAligned != null && direction.isRtl(text, 0, text.length) != rightAligned
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(if (opposite) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(direction)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setIncludePad(false)
        if (staticLineHeight && Build.VERSION.SDK_INT >= 28) {
            val metrics = paint.fontMetricsInt
            val naturalHeight = metrics.descent - metrics.ascent
            builder.setLineSpacing((sp(LEGACY_STATIC_LINE_HEIGHT_SP) - naturalHeight).coerceAtLeast(0f), 1f)
        }
        return builder.build()
    }

    private fun isSpace(char: Char) = Character.isWhitespace(char) || Character.isSpaceChar(char)

    private fun annotationGapAfter(text: String, next: String?, textSize: Float): Float =
        if (text.lastOrNull()?.let(::isSpace) == false && next?.firstOrNull()?.let(::isSpace) == false)
            textSize * LyricTextAutospace.GAP_EM else 0f

    private fun nextWordBegins(tokens: List<LyricToken>): LongArray {
        val result = LongArray(tokens.size)
        var next = Long.MAX_VALUE
        for (i in tokens.indices.reversed()) {
            result[i] = next
            if (tokens[i].isTimed && tokens[i].text.isNotBlank()) next = tokens[i].begin
        }
        return result
    }

    private fun wordEnd(tokens: List<LyricToken>, first: Int): Int {
        var last = first
        while (last + 1 < tokens.size && !tokens[last].spaceAfter &&
            tokens[last].ruby.isEmpty() && tokens[last + 1].ruby.isEmpty() &&
            tokens[last].text.lastOrNull()?.let(::isSpace) == false &&
            tokens[last + 1].text.firstOrNull()?.let(::isSpace) == false &&
            !containsCjk(tokens[last].text, includeThai = true)) last++
        return last
    }

    private fun containsCjk(text: String, includeThai: Boolean = false): Boolean = text.any {
        when (Character.UnicodeBlock.of(it)) {
            Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS,
            Character.UnicodeBlock.HIRAGANA,
            Character.UnicodeBlock.KATAKANA -> true
            Character.UnicodeBlock.THAI -> includeThai
            else -> false
        }
    }

    private fun wordGroups(tokens: List<LyricToken>, backing: Boolean): Array<Group?> {
        val result = arrayOfNulls<Group>(tokens.size)
        var index = 0
        while (index < tokens.size) {
            val first = index
            val last = wordEnd(tokens, first)
            index = last + 1
            val text = buildString { for (i in first..last) append(tokens[i].text.trim()) }
            val duration = (first..last).sumOf { (tokens[it].end - tokens[it].begin).coerceAtLeast(0) }
            val count = text.codePointCount(0, text.length)
            if (!backing && duration >= 1000 && count in 1..7 &&
                !SplitCharacters.containsMatchIn(text) && !JoinedScripts.containsMatchIn(text)) {
                val group = Group(tokens[first].begin, duration, count).apply {
                    rtl = Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).baseLevel == 1
                }
                groups += group
                for (i in first..last) result[i] = group
            }
        }
        return result
    }

    /** Columns are in physical order. A single mask works only if every reading advances in that order. */
    private fun sharedReadingSweep(
        row: Array<SpanColumn>, x: Float, width: Float, backing: Boolean, line: Int,
    ): SweepRow? {
        var previous = -1
        var rtl = false
        for (column in row) {
            val layout = column.reading ?: continue
            val direction = layout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT
            if (previous >= 0 && (direction != rtl || (column.sourceEnd < previous) != rtl)) return null
            previous = column.sourceEnd
            rtl = direction
        }
        if (previous < 0) return null
        return SweepRow(x, width, rtl, readingLine = line, backing = backing).also { sweepRows += it }
    }

    private fun addTimedVoice(
        tokens: List<LyricToken>, mainPaint: TextPaint, backing: Boolean, duetRightAligned: Boolean?,
        x: Float, top: Float, available: Int, paired: Boolean, animated: Boolean,
    ): Float {
        val readingPaint = lyricPaint(if (backing) LyricMotion.backgroundPronunciationSp else LyricMotion.karaokePronunciationSp, 700).apply {
            letterSpacing = if (backing) LyricMotion.backgroundAnnotationTrackingEm else LyricMotion.mainAnnotationTrackingEm
        }
        val rubyPaint = if (showPronunciation && tokens.any { token -> token.ruby.any { it.text.isNotBlank() } }) {
            TextPaint(mainPaint).apply {
                textSize = mainPaint.textSize * .5f
            }
        } else null
        // One ruby em for every word in this voice, including words with an empty reading band.
        val rubyHeight = rubyPaint?.textSize ?: 0f
        val rubyBaseline = rubyPaint?.fontMetrics?.let { metrics ->
            (rubyHeight - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
        } ?: 0f
        val rawSource = tokens.asText()
        val analysis = LyricTextWrapEngine.boundaries(rawSource)
        val spacedSource = LyricTextAutospace.apply(rawSource)
        val source = spacedSource.text
        val rawReading = if (paired) buildString { for (token in tokens) append(token.pronunciation) } else ""
        val columns = ArrayList<SpanColumn>(tokens.size)
        val emphasis = if (animated) wordGroups(tokens, backing) else arrayOfNulls<Group>(tokens.size)
        val nextBegins = nextWordBegins(tokens)
        val groupIndices = IntArray(tokens.size)
        for (i in 1 until tokens.size) if (emphasis[i] != null && emphasis[i] === emphasis[i - 1]) {
            groupIndices[i] = groupIndices[i - 1] + tokens[i - 1].text.codePointCount(0, tokens[i - 1].text.length)
        }
        var sourceOffset = 0
        var readingOffset = 0
        var wordFirst = 0
        var wordLast = -1
        var wordTotal = 0
        for ((tokenIndex, token) in tokens.withIndex()) {
            if (tokenIndex > wordLast) {
                wordFirst = tokenIndex
                wordLast = wordEnd(tokens, wordFirst)
                wordTotal = (wordFirst..wordLast).sumOf { tokens[it].text.trim().length }
            }
            if (token.text.isBlank()) {
                sourceOffset += token.text.length + if (token.spaceAfter) 1 else 0
                readingOffset += token.pronunciation.length
                continue
            }
            val leading = token.text.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            val offset = spacedSource.displayOffset(sourceOffset + leading)
            var nextIndex = tokenIndex + 1
            var nextSourceOffset = sourceOffset + token.text.length + if (token.spaceAfter) 1 else 0
            var nextReadingOffset = readingOffset + token.pronunciation.length
            while (nextIndex < tokens.size && tokens[nextIndex].text.isBlank()) {
                nextSourceOffset += tokens[nextIndex].text.length + if (tokens[nextIndex].spaceAfter) 1 else 0
                nextReadingOffset += tokens[nextIndex].pronunciation.length
                nextIndex++
            }
            val next = tokens.getOrNull(nextIndex)
            val nextLeading = next?.text?.indexOfFirst { !it.isWhitespace() }?.coerceAtLeast(0) ?: 0
            val nextReadingLeading = next?.pronunciation?.indexOfFirst { !it.isWhitespace() }?.coerceAtLeast(0) ?: 0
            val gapEnd = nextSourceOffset + if (duetRightAligned == true) 0 else nextLeading
            val readingGapEnd = nextReadingOffset + if (duetRightAligned == true) 0 else nextReadingLeading
            // Preserve real whitespace on its aligned side, including at a wrap boundary.
            val mainStart = when {
                columns.isEmpty() -> 0
                duetRightAligned == true -> sourceOffset
                else -> sourceOffset + leading
            }
            val mainText = rawSource.substring(mainStart, gapEnd)
            val mainSpaced = LyricTextAutospace.apply(mainText)
            val mainLayoutText = mainSpaced.layoutText()
            val naturalMainWidth = ceil(Layout.getDesiredWidth(mainLayoutText, mainPaint)).toInt().coerceAtLeast(1)
            val hasRuby = rubyPaint != null && token.ruby.any { it.text.isNotBlank() }
            val readingLeading = token.pronunciation.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            val readingStart = when {
                columns.isEmpty() -> 0
                duetRightAligned == true -> readingOffset
                else -> readingOffset + readingLeading
            }
            val readingText = if (paired) rawReading.substring(readingStart, readingGapEnd) else ""
            val readingSpaced = LyricTextAutospace.apply(readingText)
            val readingLayoutText = readingSpaced.layoutText()
            val naturalReadingWidth = if (readingText.isBlank()) 1 else
                ceil(Layout.getDesiredWidth(readingLayoutText, readingPaint)).toInt().coerceAtLeast(1)
            val ruby = if (hasRuby) {
                val segments = token.ruby.filter { it.text.isNotBlank() }
                val nextReading = next?.ruby?.firstOrNull { it.text.isNotBlank() }?.text
                segments.mapIndexed { index, segment ->
                    val paint = checkNotNull(rubyPaint)
                    val text = LyricTextAutospace.apply(segment.text).layoutText()
                    val width = ceil(Layout.getDesiredWidth(text, paint)).toInt().coerceAtLeast(1)
                    val nextText = segments.getOrNull(index + 1)?.text ?: nextReading
                    val gap = (annotationGapAfter(segment.text, nextText, paint.textSize) -
                        if (index == segments.lastIndex && spacedSource.hasGapBefore(gapEnd))
                            mainPaint.textSize * LyricTextAutospace.GAP_EM else 0f).coerceAtLeast(0f)
                    RubyCell(LyricToken(segment.begin, segment.end, segment.text), textLayout(text, paint, width), gap)
                }
            } else emptyList()
            val overwide = naturalMainWidth > available || naturalReadingWidth > available ||
                (hasRuby && ruby.sumOf { it.width.toDouble() } > available)
            val language = LyricSpanFragments.mergedLanguage(mainText, token.language.ifEmpty { fallbackLanguage })
            val chinese = language == LyricSpanFragments.SpanLanguage.ZH
            val parts = if (language != null && (chinese || overwide || analysis.hints.hasInteriorSeam(mainStart, gapEnd))) {
                LyricSpanFragments.split(mainText, readingText, ruby.size, language,
                    duetRightAligned == true, available.toFloat(), minimumFill,
                    if (chinese) LyricPhraseMatcher.EMPTY_SPANS else
                        phraseMatches?.spans(rawSource, mainStart, gapEnd) ?: LyricPhraseMatcher.EMPTY_SPANS,
                    overwide, analysis, mainStart, LyricTextWrapEngine::boundaries,
                ) { start, end, rs, re, rubyStart, rubyEnd ->
                    val body = Layout.getDesiredWidth(mainLayoutText, mainSpaced.displayOffset(start),
                        mainSpaced.displayEndOffset(end), mainPaint)
                    val reading = if (rs == re) 0f else Layout.getDesiredWidth(readingLayoutText,
                        readingSpaced.displayOffset(rs), readingSpaced.displayEndOffset(re), readingPaint)
                    var rubyWidth = 0f
                    for (i in rubyStart until rubyEnd) rubyWidth += ruby[i].width
                    maxOf(body, reading, rubyWidth)
                }
            } else emptyList()
            val firstColumn = columns.size
            var bodyStart = 0
            var soundStart = 0
            var rubyStart = 0
            val hanOrKana = animated && token.text.length > 1 && HanOrKana.containsMatchIn(token.text)
            for (piece in 0 until maxOf(1, parts.size)) {
                val part = parts.getOrNull(piece)
                val end = part?.end ?: mainText.length
                val soundEnd = part?.readingEnd ?: readingText.length
                val rubyEnd = part?.rubyEnd ?: ruby.size
                val body = if (part == null) mainText else mainText.substring(bodyStart, end)
                val spaced = if (part == null) mainSpaced else LyricTextAutospace.apply(body)
                val styled = if (part == null) mainLayoutText else spaced.layoutText()
                val bodyWidth = if (part == null) naturalMainWidth else
                    ceil(Layout.getDesiredWidth(styled, mainPaint)).toInt().coerceAtLeast(1)
                val mainLayout = textLayout(styled, mainPaint, bodyWidth)
                val sound = if (part == null) readingText else readingText.substring(soundStart, soundEnd)
                val readingLayout = if (sound.isBlank()) null else {
                    val soundSpaced = if (part == null) readingSpaced else LyricTextAutospace.apply(sound)
                    val text = if (part == null) readingLayoutText else soundSpaced.layoutText()
                    val width = if (part == null) naturalReadingWidth else
                        ceil(Layout.getDesiredWidth(text, readingPaint)).toInt().coerceAtLeast(1)
                    if (width <= available) textLayout(text, readingPaint, width) else {
                        val spans = phraseMatches?.spans(rawReading, readingStart + soundStart, readingStart + soundEnd)
                            ?: LyricPhraseMatcher.EMPTY_SPANS
                        textLayout(LyricTextWrapEngine.wrap(text, readingPaint, available, minimumFill, soundSpaced, spans),
                            readingPaint, available)
                    }
                }
                val cells = if (part == null || ruby.isEmpty()) ruby else ruby.subList(rubyStart, rubyEnd)
                val sourceEnd = mainStart + end
                val gap = if (spacedSource.hasGapBefore(sourceEnd)) mainPaint.textSize * LyricTextAutospace.GAP_EM else 0f
                val readingGap = if (readingLayout != null && end == mainText.length) {
                    (annotationGapAfter(sound, next?.pronunciation, readingPaint.textSize) - gap).coerceAtLeast(0f)
                } else 0f
                val readingWidth = if (readingLayout != null) readingLayout.width + readingGap else 0f
                var baseCenter = 0f
                var mainOffset = 0f
                val width = if (cells.isEmpty()) maxOf(mainLayout.width.toFloat(), readingWidth) else {
                    // Ruby follows the visible base, not the whitespace attached to it.
                    val first = body.indexOfFirst { !isSpace(it) }.coerceAtLeast(0)
                    val last = body.indexOfLast { !isSpace(it) } + 1
                    mainLayout.getSelectionPath(spaced.displayOffset(first), spaced.displayEndOffset(last), glyphPath)
                    glyphPath.computeBounds(glyphBounds, true)
                    baseCenter = glyphBounds.centerX()
                    val annotationWidth = maxOf(cells.fold(0f) { total, cell -> total + cell.width }, readingWidth)
                    mainOffset = (annotationWidth / 2f - baseCenter).coerceAtLeast(0f)
                    maxOf(mainLayout.width + mainOffset, mainOffset + baseCenter + annotationWidth / 2f)
                }
                val displayStart = if (piece == 0) offset else spacedSource.displayOffset(mainStart + bodyStart +
                    body.indexOfFirst { !isSpace(it) }.coerceAtLeast(0))
                columns += SpanColumn(token, mainLayout, readingLayout, readingGap, cells, baseCenter, mainOffset,
                    minOf(width, available.toFloat()), gap, (available / width).coerceAtMost(1f), displayStart,
                    tokenIndex, tokenIndex != wordLast, wordTotal, sourceEnd, part, hanOrKana)
                bodyStart = end
                soundStart = soundEnd
                rubyStart = rubyEnd
            }
            if (parts.isNotEmpty()) {
                // Use the original token clock for both bands. No rounded or fabricated word times.
                var total = 0f
                for (i in firstColumn until columns.size) total += columns[i].main.width
                var consumed = 0f
                for (i in parts.indices) {
                    parts[i].from = consumed / total
                    consumed += columns[firstColumn + i].main.width
                    parts[i].to = consumed / total
                }
            }
            sourceOffset += token.text.length + if (token.spaceAfter) 1 else 0
            readingOffset += token.pronunciation.length
        }
        if (columns.isEmpty()) return top
        val bidi = Bidi(source, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
        // Motion groups do not define breakability. ICU, custom phrases and visible hyphens
        // decide which column seams are legal, using the actual body/annotation widths.
        val wrapColumns = columns.map { column ->
            LyricLineBreakPlanner.Column(column.width, column.gap, column.sourceEnd, column.main.lineCount)
        }
        val rowPlan = LyricLineBreakPlanner.planRows(
            wrapColumns, available.toFloat(), rawSource, minimumFill, analysis,
            phraseMatches?.spans(rawSource) ?: LyricPhraseMatcher.EMPTY_SPANS,
        )
        var y = top
        var start = 0
        var rowIndex = 0
        while (start < columns.size) {
            val end = rowPlan[rowIndex++].endExclusive
            var rowWidth = 0f
            for (index in start until end) {
                if (index > start) rowWidth += columns[index - 1].gap
                rowWidth += columns[index].width
            }
            // A grapheme crossing source-token boundaries is still indivisible when it is over-wide.
            if (rowWidth > available) {
                val scale = available / rowWidth
                for (index in start until end) {
                    columns[index].width *= scale
                    columns[index].scale *= scale
                    if (index + 1 < end) columns[index].gap *= scale
                }
                rowWidth = available.toFloat()
            }
            val row = Array(end - start) { columns[start + it] }
            val levels = ByteArray(row.size) { bidi.getLevelAt(row[it].offset).toByte() }
            Bidi.reorderVisually(levels, 0, row, 0, row.size)
            val rightAligned = duetRightAligned ?: (bidi.baseLevel == 1)
            var left = x + if (rightAligned) available - rowWidth else 0f
            val mainBaseline = row.maxOf { it.main.getLineBaseline(0) }
            val mainDescent = row.maxOf { it.main.height - it.main.getLineBaseline(0) }
            val readingBaseline = row.maxOf { it.reading?.getLineBaseline(0) ?: 0 }
            val mainSweep = SweepRow(x, available.toFloat(), bidi.baseLevel == 1, backing = backing)
            if (animated) sweepRows += mainSweep
            val readingSweep = if (paired) sharedReadingSweep(row, x, available.toFloat(), backing, rowIndex) else null
            val readingDescent = row.maxOf { it.reading?.let { layout -> layout.height - layout.getLineBaseline(0) } ?: 0 }
            val lastOffset = columns[end - 1].offset
            for (column in row) {
                val rightToLeft = bidi.getLevelAt(column.offset) % 2 != 0
                val gap = if (column.offset == lastOffset) 0f else column.gap
                if (rightToLeft) left += gap
                fun addCell(layout: StaticLayout, baseline: Float, shared: SweepRow?): Block {
                    val reading = layout === column.reading
                    val readingInset = if (reading) (if (rightToLeft) column.readingGap else -column.readingGap) / 2f else 0f
                    val cellLeft = left + if (column.ruby.isNotEmpty()) {
                        (column.mainOffset + if (reading) column.baseCenter - layout.width / 2f + readingInset else 0f) * column.scale
                    } else if (rightToLeft) column.width - layout.width * column.scale else 0f
                    // Conflicting reading directions keep their paired column and an independent feather.
                    val sweep = shared ?: SweepRow(cellLeft, layout.width * column.scale,
                        layout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT,
                        readingLine = rowIndex, backing = backing).also { sweepRows += it }
                    val block = Block(layout.text.toString(), layout.paint, layout, cellLeft,
                        baseline - layout.getLineBaseline(0), scaleX = column.scale, rightAligned = rightAligned).apply {
                        this.backing = backing
                        pronunciation = reading
                    }
                    val token = column.token
                    if (animated) buildTimedCell(block, token, sweep, if (reading) null else emphasis[column.tokenIndex],
                        groupIndices[column.tokenIndex] + (column.part?.glyphStart ?: 0), column.part, column.hanOrKana)
                    if (animated && token.isTimed) {
                        val word = block.text.trim()
                        val cjk = containsCjk(word)
                        val extension = LyricMotion.featherExtension(cjk, !reading && column.grouped,
                            word.length, if (reading) word.length else column.total,
                            pairedExpansion = column.reading != null && column.width > layout.width) * dp(LyricMotion.featherDp)
                        val advances = if (layout.lineCount == 1) null else
                            FloatArray(layout.lineCount) { layout.getLineWidth(it) * column.scale }
                        val totalAdvance = advances?.sum() ?: (layout.width * column.scale)
                        val sign = if (sweep.rtl) -1f else 1f
                        val origin = cellLeft - sweep.x + if (sweep.rtl) layout.width * column.scale else 0f
                        var consumed = 0f
                        for (i in block.bands.indices) {
                            val bandRow = block.bands[i].sweepRow
                            // One source word/fraction; wrapping changes only the measured coordinate offset.
                            bandRow.sweeps += Sweep(token, origin, origin + sign * totalAdvance, extension,
                                column.sourceEnd, nextBegins[column.tokenIndex],
                                i == 0 && (column.part == null || column.part.from == 0f) && (!cjk || reading),
                                geometryOffset = -sign * consumed, part = column.part)
                            if (advances != null) consumed += advances[i]
                        }
                    }
                    return block
                }
                val mainBlock = addCell(column.main, y + rubyHeight + mainBaseline, mainSweep)
                if (column.ruby.isNotEmpty()) {
                    addRubyCells(column, mainBlock, left, y + rubyBaseline, backing, rightAligned, animated)
                }
                blocks += mainBlock
                column.reading?.let {
                    blocks += addCell(it, y + rubyHeight + mainBaseline + mainDescent + readingBaseline, readingSweep)
                }
                left += column.width + if (rightToLeft) 0f else gap
            }
            y += rubyHeight + mainBaseline + mainDescent + readingBaseline + readingDescent +
                (if (paired) dp(LyricMotion.pronunciationRowPaddingDp) else 0f)
            start = end
        }
        return y
    }

    private fun addRubyCells(
        column: SpanColumn, main: Block, left: Float, baseline: Float,
        backing: Boolean, rightAligned: Boolean, animated: Boolean,
    ) {
        val ruby = column.ruby
        val text = ruby.joinToString("") { it.token.text }
        val bidi = Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
        val cells = ruby.toTypedArray()
        var offset = 0
        val levels = ByteArray(cells.size) { index ->
            bidi.getLevelAt(offset).toByte().also { offset += cells[index].token.text.length }
        }
        Bidi.reorderVisually(levels, 0, cells, 0, cells.size)
        val width = ruby.fold(0f) { total, cell -> total + cell.width }
        var cellLeft = left + (column.mainOffset + column.baseCenter - width / 2f) * column.scale
        for (cell in cells) {
            val layout = cell.layout
            val token = cell.token
            val rtl = layout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT
            val cellWidth = layout.width * column.scale
            val gap = cell.gapAfter * column.scale
            val sign = if (rtl) -1f else 1f
            if (rtl) cellLeft += gap
            val sweep = SweepRow(cellLeft, cellWidth, rtl, ruby = true, backing = backing)
            if (animated) sweepRows += sweep
            val block = Block(layout.text.toString(), layout.paint, layout, cellLeft,
                baseline - layout.getLineBaseline(0), scaleX = column.scale, rightAligned = rightAligned).apply {
                this.backing = backing
                this.ruby = true
            }
            if (animated) {
                buildTimedCell(block, token, sweep, null, 0)
                // Follow the base glyph under this segment's center without adding ruby to its motion group.
                main.bands.firstOrNull()?.let { band ->
                    band.glyphs.minByOrNull { glyph ->
                        abs(main.x + (glyph.x + glyph.width / 2f) * main.scaleX - (cellLeft + cellWidth / 2f))
                    }?.let { glyph ->
                        block.rubyMotion = RubyMotion(glyph,
                            (main.x - cellLeft) / block.scaleX + glyph.x + glyph.width / 2f,
                            main.y + band.baseline - block.y)
                    }
                }
            }
            if (animated && token.isTimed) {
                val origin = if (rtl) cellWidth else 0f
                // Each segment retains its own time interval, including pauses between readings.
                // It uses the same feather, lead time and playback position as the main word mask.
                sweep.sweeps += Sweep(token, origin, origin + sign * cellWidth,
                    dp(LyricMotion.featherDp), order = 0, nextBegin = Long.MAX_VALUE,
                    clearsPreviousRows = false, geometryOffset = 0f)
            }
            blocks += block
            cellLeft += cellWidth + if (rtl) 0f else gap
        }
    }

    private fun build(width: Int) {
        builtWidth = width
        blocks.clear()
        groups.clear()
        sweepRows.clear()
        foregroundPivotX = 0f
        foregroundPivotY = 0f
        val model = line
        val edge = dp(32f)
        val duetRightAligned = model?.duetRightAligned
        val wordRightAligned = if (isWord && model != null) duetRightAligned ?: startsRtl(model.main.text) else false
        val available = if (duetRightAligned != null) {
            // The width fraction applies inside the row margins, before text padding.
            val margin = dp(KARAOKE_ROW_MARGIN_DP)
            ((width - 2 * margin) * .85f - 2 * (edge - margin)).roundToInt().coerceAtLeast(1)
        } else (width - 2 * edge).toInt().coerceAtLeast(1)
        val x = if (duetRightAligned == true) width - edge - available else edge
        val padding = edge - dp(KARAOKE_ROW_MARGIN_DP)
        val frameLeft = x - padding
        val frameRight = x + available + padding
        val inset = if (width > 2 * rowPressInsetPx) rowPressInsetPx else 0
        rowPressLeft = if (duetRightAligned == true) maxOf(inset, frameLeft.roundToInt()) else inset
        rowPressRight = if (duetRightAligned == false) minOf(width - inset, frameRight.roundToInt()) else width - inset
        // Rebinding to the opposite side can leave the View's outer bounds unchanged.
        rowPressBackground?.updatePressBounds()
        val topPadding = if (isStatic && model != null) 0f else dp(2f)
        var y = topPadding
        var collapsedNameHeight = 0f

        fun addText(
            text: String, size: Float, backing: Boolean,
            weight: Int = 700, translation: Boolean = false, pronunciation: Boolean = false,
            writerCredit: Boolean = false, attribution: Boolean = false, agentName: Boolean = false,
            rightAligned: Boolean? = null, measureOnly: Boolean = false,
        ) {
            if (text.isBlank()) return
            val spaced = LyricTextAutospace.apply(text)
            val paint = lyricPaint(size, weight, customize = !writerCredit && !attribution).apply {
                if (translation || pronunciation || agentName) letterSpacing = when {
                    (translation || agentName) && isStatic -> LyricMotion.legacyTranslationTrackingEm
                    backing -> LyricMotion.backgroundAnnotationTrackingEm
                    else -> LyricMotion.mainAnnotationTrackingEm
                }
                if ((translation || agentName) && isStatic) color = LyricMotion.legacyTranslationColor
            }
            val isLegacyMain = isStatic && line != null && !translation && !pronunciation && !backing && !agentName
            val badgeWidth = if (attribution) dp(18f).roundToInt() else 0
            val layoutWidth = (available - badgeWidth).coerceAtLeast(1)
            val wrappedText = LyricTextWrapEngine.wrap(spaced.layoutText(), paint, layoutWidth, minimumFill, spaced,
                phraseMatches?.spans(text) ?: LyricPhraseMatcher.EMPTY_SPANS)
            val layout = textLayout(wrappedText, paint, layoutWidth,
                rightAligned = duetRightAligned, staticLineHeight = isLegacyMain)
            if (measureOnly) {
                y += layout.height
                return
            }
            val textX = x + if (attribution && layoutDirection != LAYOUT_DIRECTION_RTL) badgeWidth else 0
            val block = Block(layout.text.toString(), paint, layout, textX, y, rightAligned = rightAligned).apply {
                this.backing = backing
                this.translation = translation
                this.pronunciation = pronunciation
                this.writerCredit = writerCredit
                this.attribution = attribution
                this.agentName = agentName
            }
            blocks += block
            y += layout.height
        }

        val backgroundHasText = model?.background?.hasLyricText() == true
        val sharedAgentName = model != null && backgroundHasText && model.main.agentName.isNotBlank() &&
            model.main.agentName == model.background.agentName

        fun addVoice(voice: LyricVoice, backing: Boolean, displayAgentName: Boolean) {
            val firstSweepRow = sweepRows.size
            val tokens = voice.tokens
            val hasTimed = tokens.any { it.isTimed && it.text.isNotBlank() }
            val plain = voice.text
            val rightAligned = when {
                isWord -> wordRightAligned
                duetRightAligned != null -> duetRightAligned
                !isStatic -> startsRtl(plain)
                else -> Bidi(plain, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).baseLevel == 1
            }
            val mainSize = if (isStatic) LyricMotion.legacyMainSp else if (backing) LyricMotion.backgroundSp else LyricMotion.karaokeMainSp
            val timed = isWord && hasTimed
            var paired = false
            val ruby = showPronunciation && tokens.any { token -> token.ruby.any { it.text.isNotBlank() } }
            if (timed || ruby) {
                val paint = lyricPaint(mainSize, 700)
                val canPair = timed && showPronunciation
                val hasPairs = canPair && tokens.any { it.pronunciation.isNotBlank() }
                val linePairs = if (canPair && !hasPairs && voice.pronunciation.isNotBlank()) {
                    LyricSpanFragments.pairLine(tokens, voice.pronunciation, fallbackLanguage, duetRightAligned == true)
                } else null
                paired = hasPairs || linePairs != null
                y = addTimedVoice(linePairs ?: tokens, paint, backing, duetRightAligned, x, y, available, paired, animated = timed)
            } else {
                addText(tokens.asText().ifBlank { plain }, mainSize, backing, rightAligned = rightAligned)
            }
            if (!paired && showPronunciation && voice.pronunciation.isNotBlank()) {
                val size = if (backing) LyricMotion.backgroundPronunciationSp else LyricMotion.karaokePronunciationSp
                addText(voice.pronunciation, size, backing, pronunciation = true, rightAligned = rightAligned)
                if (isWord) y += dp(LyricMotion.pronunciationRowPaddingDp)
            }
            if (showTranslation && voice.translation.isNotBlank() && !voice.translation.equals(plain, true)) {
                val size = when {
                    isStatic -> LyricMotion.legacyTranslationSp
                    backing -> LyricMotion.backgroundTranslationSp
                    else -> LyricMotion.karaokeTranslationSp
                }
                val margin = when {
                    isStatic -> LyricMotion.legacyTranslationMarginDp
                    backing -> LyricMotion.backgroundTranslationMarginDp
                    else -> LyricMotion.karaokeTranslationMarginDp
                }
                y += dp(margin)
                addText(voice.translation, size, backing,
                    if (isStatic) 500 else 700, translation = true, rightAligned = rightAligned)
            }
            if (showAgentNames && (displayAgentName || (!backing && !isStatic)) &&
                voice.hasLyricText() && voice.agentName.isNotBlank()) {
                val size = when {
                    isStatic -> LyricMotion.legacyTranslationSp
                    backing -> LyricMotion.backgroundTranslationSp
                    else -> LyricMotion.karaokeTranslationSp
                }
                val margin = when {
                    isStatic -> LyricMotion.legacyTranslationMarginDp
                    backing -> LyricMotion.backgroundTranslationMarginDp
                    else -> LyricMotion.karaokeTranslationMarginDp
                }
                val nameTop = y
                y += dp(margin)
                addText(voice.agentName, size, backing, agentName = true, rightAligned = rightAligned,
                    measureOnly = !displayAgentName)
                if (!displayAgentName) {
                    // A shared name moves back under the lead when the backing disappears.
                    collapsedNameHeight = y - nameTop
                    y = nameTop
                }
            }
            sealSweepRows(firstSweepRow)
            if (backing) {
                backingPivotY = y
                backingPivotX = if (isWord) {
                    if (wordRightAligned) frameRight else frameLeft
                } else x + if (rightAligned) available else 0
            }
        }

        when {
            interlude -> y += dp(36f)
            model != null -> addVoice(model.main, backing = false,
                displayAgentName = backingAbove || !sharedAgentName || !backgroundVisible)
            else -> {
                y += addWriterCredits(credits, 22f, available, x, y)
                if (!isStatic && creditsAttribution.isNotBlank()) {
                    if (credits.isNotBlank()) y += sp(22f)
                    addText(creditsAttribution, 15f, backing = false,
                        weight = 400, attribution = true)
                }
            }
        }
        if (isWord && model != null) {
            foregroundPivotX = if (wordRightAligned) frameRight else frameLeft
            foregroundPivotY = y
        }
        val bottomPadding = if (isStatic && model != null) dp(11f) else rowBottomPaddingPx
        collapsedContentHeight = (y + collapsedNameHeight + bottomPadding).roundToInt()
        upperExtent = 0f
        expandedContentHeight = if (!interlude && model != null && hasBackground && backgroundVisible) {
            // Keep block and sweep order stable. Each upper voice has its own local origin.
            val mainBottom = y
            y = if (backingAbove) topPadding else mainBottom + backingGapPx
            addVoice(model.background, backing = true, displayAgentName = !backingAbove || !sharedAgentName)
            if (backingAbove) {
                upperExtent = y - topPadding + backingGapPx
                y = mainBottom + upperExtent
            }
            (y + bottomPadding).roundToInt()
        } else collapsedContentHeight
        for (group in groups) group.glyphs.sortBy { it.index }
        updateContentDescription()

    }

    private fun addWriterCredits(text: String, size: Float, available: Int, x: Float, y: Float): Int {
        if (text.isBlank()) return 0
        val styled = android.text.SpannableString(text)
        val prefixEnd = text.indexOf('：').takeIf { it >= 0 }?.plus(1) ?: 0
        if (prefixEnd > 0) styled.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, prefixEnd,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val paint = lyricPaint(size, 400, customize = false)
        val wrapped = LyricTextWrapEngine.wrap(styled, paint, available, minimumFill)
        val layout = textLayout(wrapped, paint, available)
        blocks += Block(layout.text.toString(), paint, layout, x, y).apply { writerCredit = true }
        return layout.height
    }

    private fun List<LyricToken>.asText() = buildString {
        for (token in this@asText) {
            append(token.text)
            if (token.spaceAfter) append(' ')
        }
    }

    @Suppress("DEPRECATION")
    private fun buildTimedCell(
        block: Block, token: LyricToken, sweep: SweepRow, emphasis: Group?, groupIndex: Int,
        part: LyricSpanPart? = null, hanOrKana: Boolean = false,
    ) {
        val layout = block.layout
        val text = block.text
        val word = if (part != null) text else if (block.pronunciation) token.pronunciation else token.text
        val split = SplitCharacters.containsMatchIn(word)
        val lift = token.isTimed && !block.pronunciation && !block.ruby && !JoinedScripts.containsMatchIn(word)
        val individual = emphasis != null || split || LyricTextAutospace.GAP_CHAR in text
        val iterator = if (individual) BreakIterator.getCharacterInstance().apply { setText(text) } else null
        val tokenSize = part?.glyphCount ?: word.codePointCount(0, word.length).coerceAtLeast(1)
        val staggerHan = hanOrKana && tokenSize > 1
        var index = 0
        for (row in 0 until layout.lineCount) {
            val bandRow = if (row == 0) sweep else SweepRow(
                sweep.x, sweep.width, sweep.rtl, sweep.readingLine, ruby = sweep.ruby, backing = sweep.backing,
            )
                .also { sweepRows += it }
            // A wrapped word shares source timing, but each band travels only across its own text.
            val offset = block.x - bandRow.x
            val left = offset + if (layout.lineCount == 1) 0f else layout.getLineLeft(row) * block.scaleX
            val right = offset + (if (layout.lineCount == 1) layout.width.toFloat() else layout.getLineRight(row)) * block.scaleX
            if (bandRow.rtl) {
                bandRow.tailOrigin = maxOf(bandRow.tailOrigin, right)
                bandRow.tailTarget = minOf(bandRow.tailTarget, left)
            } else {
                bandRow.tailOrigin = minOf(bandRow.tailOrigin, left)
                bandRow.tailTarget = maxOf(bandRow.tailTarget, right)
            }
            val band = Band(layout.getLineTop(row).toFloat(), layout.getLineBottom(row).toFloat(),
                layout.getLineBaseline(row).toFloat(), bandRow)
            block.bands += band
            var at = layout.getLineStart(row)
            val limit = layout.getLineVisibleEnd(row)
            var runEnd = at
            while (at < limit) {
                val codePoint = text.codePointAt(at)
                if (codePoint == LyricTextAutospace.GAP_CHAR.code || Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
                    at += Character.charCount(codePoint)
                    continue
                }
                val rtl = layout.isRtlCharAt(at)
                if (at >= runEnd) runEnd = textRunEnd(layout, text, at, limit, rtl)
                val end = if (iterator == null) runEnd else {
                    val boundary = iterator.following(at)
                    if (boundary > at) minOf(boundary, runEnd) else runEnd
                }
                layout.getSelectionPath(at, end, glyphPath)
                if (row < layout.lineCount - 1 && end == layout.getLineEnd(row)) {
                    // An exclusive end at the next row also selects that row's edge contour.
                    glyphRowClip.rewind()
                    glyphRowClip.addRect(layout.getLineLeft(row), band.top,
                        layout.getLineRight(row), band.bottom, Path.Direction.CW)
                    glyphPath.op(glyphRowClip, Path.Op.INTERSECT)
                }
                glyphPath.computeBounds(glyphBounds, true)
                if (emphasis != null) block.paint.getTextBounds(text, at, end, bounds)
                val delay = when {
                    !lift -> Long.MAX_VALUE
                    emphasis != null -> LyricMotion.liftDelay(emphasis.duration, groupIndex + index, emphasis.count, false)
                    staggerHan -> LyricMotion.liftDelay(token.end - token.begin, groupIndex + index, tokenSize, true)
                    split -> (groupIndex + index) * ((token.end - token.begin).toFloat() / tokenSize).roundToInt().toLong()
                    else -> 0L
                }
                val glyph = Glyph(at, end, glyphBounds.left, glyphBounds.width(),
                    if (emphasis != null) bounds.width() else 0, rtl, token, delay, emphasis, groupIndex + index)
                if (lift && wordLiftTime != Long.MIN_VALUE) sampleWordLift(glyph)
                band.glyphs += glyph
                emphasis?.glyphs?.add(glyph)
                index++
                at = end
            }
        }
    }

    private fun textRunEnd(layout: StaticLayout, text: String, start: Int, limit: Int, rtl: Boolean): Int {
        var end = start + Character.charCount(text.codePointAt(start))
        while (end < limit && text[end] != LyricTextAutospace.GAP_CHAR && layout.isRtlCharAt(end) == rtl) {
            end += Character.charCount(text.codePointAt(end))
        }
        return end
    }

    private fun sealSweepRows(firstRow: Int) {
        var voiceEnd = Long.MIN_VALUE
        if (firstRow == sweepRows.size) return
        val feather = dp(LyricMotion.featherDp)
        for (index in firstRow until sweepRows.size) {
            val row = sweepRows[index]
            row.sweeps.sortBy { it.order }
            var frontier = if (row.rtl) row.width else 0f
            val sign = if (row.rtl) -1f else 1f
            val last = row.sweeps.lastOrNull() ?: continue
            row.tailTarget += sign * feather
            var edge = frontier
            for (sweep in row.sweeps) {
                // The final timed word carries the feather past all text, even in a mixed-direction row.
                edge = if (row.rtl) minOf(edge, sweep.end) else maxOf(edge, sweep.end)
                sweep.from = if (row.rtl) minOf(frontier, sweep.start) else maxOf(frontier, sweep.start)
                val target = if (sweep === last) edge + sign * feather else sweep.end + sign * sweep.extension
                sweep.target = if (row.rtl) minOf(sweep.from, target) else maxOf(sweep.from, target)
                frontier = sweep.target
                voiceEnd = maxOf(voiceEnd, sweep.token.begin, sweep.token.end)
            }
        }
        if (voiceEnd == Long.MIN_VALUE) return
        var mainHandoff = Long.MAX_VALUE
        var readingHandoff = Long.MAX_VALUE
        var readingLine = -1
        var nextReadingHandoff = Long.MAX_VALUE
        for (index in sweepRows.lastIndex downTo firstRow) {
            val row = sweepRows[index]
            if (row.ruby) {
                row.completedAt = row.sweeps.maxOfOrNull { maxOf(it.token.begin, it.token.end) } ?: Long.MAX_VALUE
                continue
            }
            // Independent columns on one physical line cannot clear each other in visual order.
            if (row.pronunciation && row.readingLine != readingLine) {
                readingLine = row.readingLine
                readingHandoff = nextReadingHandoff
            }
            val handoff = if (row.pronunciation) readingHandoff else mainHandoff
            var nextHandoff = if (row.pronunciation) nextReadingHandoff else mainHandoff
            for (sweep in row.sweeps) {
                if (sweep.clearsPreviousRows) nextHandoff = minOf(nextHandoff, sweep.token.begin)
            }
            row.completedAt = minOf(handoff, voiceEnd)
            if (row.pronunciation) nextReadingHandoff = nextHandoff else mainHandoff = nextHandoff
        }
    }


    private fun SweepRow.prepareTail(sample: Long) {
        if (tailSample == sample) return
        tailSample = sample
        val edge = sweepFrontier(this, sample)
        tailFrom = if (rtl) edge.coerceIn(tailTarget, tailOrigin) else edge.coerceIn(tailOrigin, tailTarget)
    }

    private fun tailFrontier(row: SweepRow, state: SweepState, time: Long): Float {
        row.prepareTail(state.tailAt)
        if (state.tailProgress >= 1f) return row.tailTarget
        val edge = row.tailFrom + (row.tailTarget - row.tailFrom) * state.tailProgress
        if (state.tailRunning) return edge
        val natural = sweepFrontier(row, time)
        return if (row.rtl) minOf(edge, natural) else maxOf(edge, natural)
    }

    private fun sweepFrontier(row: SweepRow, time: Long): Float {
        if (time >= row.completedAt) {
            val feather = dp(LyricMotion.featherDp)
            return if (row.rtl) -feather else row.width + feather
        }
        var frontier = if (row.rtl) row.width else 0f
        for (i in row.sweeps.indices) {
            val sweep = row.sweeps[i]
            if (time < sweep.token.begin) continue
            val next = sweep.frontierAt(time)
            if (next.isNaN()) continue
            frontier = if (row.rtl) minOf(frontier, next) else maxOf(frontier, next)
        }
        return frontier
    }

    private fun prepareWordMotion(ink: Float): Long {
        val time = position + LyricMotion.wordLeadMs
        val state = sweepState
        val settledThrough = state?.settledThrough ?: Long.MIN_VALUE
        val settled = !scrubPreview && settledThrough != Long.MIN_VALUE
        val releasing = !scrubPreview && !sweepActive && !leadingSweep && ink > 0f && lastPaintedMaskTime != Long.MIN_VALUE
        val maskTime = when {
            scrubPreview -> scrubPreviewMaskTime
            releasing -> lastPaintedMaskTime
            else -> time
        }
        if (emphasized && !scrubPreview) lastPaintedMaskTime = maskTime
        for (groupIndex in groups.indices) {
            val group = groups[groupIndex]
            val glyphs = group.glyphs
            val moving = !reduceMotion && ink > 0f && (sweepActive || leadingSweep || scrubPreview)
            for (glyphIndex in glyphs.indices) {
                val glyph = glyphs[glyphIndex]
                val started = !settled || glyph.token.begin <= settledThrough
                glyph.envelope = if (moving && started) LyricMotion.envelope(maskTime - group.begin, group.duration, glyph.index, group.count) else 0f
                glyph.halfGrowth = glyph.inkWidth * group.peak * glyph.envelope * .5f
                glyph.shift = 0f
            }
            val sign = if (group.rtl) -1f else 1f
            val middle = (glyphs.size - 1) / 2f
            for (i in (ceil(middle).toInt() - 1) downTo 0) {
                val glyph = glyphs[i]
                val next = glyphs[i + 1]
                glyph.shift = -sign * (glyph.halfGrowth + (if (i + 1 <= middle) next.halfGrowth else 0f) +
                    (if (i + 1 < middle) abs(next.shift) else 0f)) * .5f
            }
            for (i in (kotlin.math.floor(middle).toInt() + 1) until glyphs.size) {
                val glyph = glyphs[i]
                val previous = glyphs[i - 1]
                glyph.shift = sign * (glyph.halfGrowth + (if (i - 1 >= middle) previous.halfGrowth else 0f) +
                    (if (i - 1 > middle) abs(previous.shift) else 0f)) * .5f
            }
        }
        for (rowIndex in sweepRows.indices) {
            val row = sweepRows[rowIndex]
            row.frontier = when {
                !scrubPreview && state != null && state.tailAt != Long.MIN_VALUE && row.sweeps.isNotEmpty() ->
                    tailFrontier(row, state, maskTime)
                settled && !releasing -> {
                    val feather = dp(LyricMotion.featherDp)
                    if (row.rtl) -feather else row.width + feather
                }
                else -> sweepFrontier(row, maskTime)
            }
        }
        return maskTime
    }

    override fun onDraw(canvas: Canvas) {
        if (interlude) { drawDots(canvas, SystemClock.uptimeMillis()); return }
        val now = SystemClock.uptimeMillis()
        updateBackingMotion(now)
        val animatingBackingHeight = backingHeightDuration > 0L
        val fade = backingFadeProgress(now)
        val inset = upperInset(now)
        val backingOffset = backingOffsetY(backingValue(backingOpennessFrom, fade), inset)
        val backingScale = currentBackingScale(now)
        val backingAlpha = backingPaintAlpha(backingValue(backingAlphaFrom, fade), backingOffset, backingScale)
        paintedBackingAlpha = backingAlpha
        val ink = currentSweepAlpha(now)
        val maskTime = prepareWordMotion(ink)
        val returnMs = if (!reduceMotion && wordLiftReturnAt != Long.MIN_VALUE) {
            (now - wordLiftReturnAt).coerceAtLeast(0L).toDouble()
        } else {
            wordLiftTime = if (isWord && (sweepActive || leadingSweep) && !reduceMotion && ink > 0f) maskTime else Long.MIN_VALUE
            -1.0
        }
        val liftPx = if (wordLiftTime == Long.MIN_VALUE) 0f else {
            val window = rootView
            LyricMotion.liftDistancePx(window.width, window.height, resources.configuration.smallestScreenWidthDp)
        }
        val scale = if (isStatic) 1f else currentScale(now)
        val hasReturningLift = drawBlocks(canvas, scale, ink, inset, backingAlpha, backingScale, backingOffset,
            liftPx, returnMs)
        if (returnMs >= 0.0 && !hasReturningLift) resetWordLift()
        if (!reduceMotion && (hasReturningLift || (animatingBackingHeight && backingEnterTravel < 0f && backingPlaybackElapsed < 0L) ||
                (scaleDuration > 0L && now < scaleAt + scaleDuration) ||
                (alphaDuration > 0L && now < alphaAt + alphaDuration))) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawBlocks(
        canvas: Canvas, scale: Float, ink: Float, inset: Float, backingAlpha: Float, backingScale: Float,
        backingOffset: Float, liftPx: Float, returnMs: Double,
    ): Boolean {
        val saved = canvas.save()
        val wordContainerMode = isWord && line != null
        // Untimed voices have no mask to keep future text gray during the lead-in.
        val lineInk = if (leadingSweep) 0f else ink
        val transformLead = wordContainerMode || inset != 0f
        val foregroundSaved = if (transformLead) canvas.save() else saved
        if (inset != 0f) canvas.translate(0f, inset)
        if (wordContainerMode) canvas.scale(scale, scale, foregroundPivotX, foregroundPivotY)
        var drawingBacking = false
        var hasReturningLift = false
        for (blockIndex in blocks.indices) {
            val block = blocks[blockIndex]
            if (block.backing) {
                if (!backgroundVisible || backingAlpha <= 0f) continue
                if (!drawingBacking) {
                    // Return to row coordinates before moving the whole backing voice, including annotations.
                    if (transformLead) canvas.restoreToCount(foregroundSaved)
                    drawingBacking = true
                    if (backingAlpha < 1f) {
                        val layerTop = if (backingAbove) minOf(0f, backingOffset) else 0f
                        canvas.saveLayerAlpha(0f, layerTop, width.toFloat(), expandedContentHeight.toFloat(),
                            (255 * backingAlpha).roundToInt())
                    }
                    if (wordContainerMode) {
                        canvas.scale(scale, scale, foregroundPivotX, foregroundPivotY)
                        if (backingOffset != 0f) canvas.translate(0f, backingOffset)
                        canvas.scale(backingScale, backingScale, backingPivotX, backingPivotY)
                    } else {
                        if (backingOffset != 0f) canvas.translate(0f, backingOffset)
                        canvas.scale(backingScale, backingScale, backingPivotX, backingPivotY)
                    }
                }
            }
            val shifted = canvas.save()
            if (!wordContainerMode) {
                canvas.scale(scale, scale, block.pivotX, block.pivotY)
                if (block.backing) canvas.scale(backingScale, backingScale, backingPivotX, backingPivotY)
            }
            canvas.translate(block.x, block.y)
            if (block.scaleX != 1f) canvas.scale(block.scaleX, 1f)
            if (block.bands.isEmpty()) {
                val alpha = when {
                    block.writerCredit -> LyricMotion.secondaryTextAlpha
                    block.attribution -> LyricMotion.secondaryTextAlpha
                    block.pronunciation -> when {
                        isStatic -> 204
                        isWord -> LyricMotion.waiting
                        emphasized || (followingEnter && lineInk == 1f) -> 255
                        else -> LyricMotion.waiting
                    }
                    block.translation -> if (isStatic) LyricMotion.legacyTranslationAlpha else LyricMotion.waiting
                    block.agentName -> when {
                        isStatic -> LyricMotion.legacyTranslationAlpha
                        isWord -> LyricMotion.waiting
                        else -> 255
                    }
                    isStatic -> 204
                    block.backing -> (LyricMotion.waiting + (LyricMotion.background - LyricMotion.waiting) * lineInk).roundToInt()
                    else -> (LyricMotion.waiting + (LyricMotion.foreground - LyricMotion.waiting) * lineInk).roundToInt()
                }
                block.paint.alpha = alpha
                if (block.attribution) {
                    val badgeWidth = dp(18f).roundToInt()
                    val badgeLeft = if (layoutDirection == LAYOUT_DIRECTION_RTL) block.layout.width else -badgeWidth
                    attributionBadge.setBounds(badgeLeft, 0, badgeLeft + badgeWidth, dp(20f).roundToInt())
                    attributionBadge.draw(canvas)
                }
                block.layout.draw(canvas)
                block.paint.alpha = 255
            } else {
                for (bandIndex in block.bands.indices) {
                    hasReturningLift = paintBand(canvas, block, block.bands[bandIndex], ink,
                        liftPx, returnMs) || hasReturningLift
                }
            }
            canvas.restoreToCount(shifted)
        }
        canvas.restoreToCount(saved)
        return hasReturningLift
    }

    // Android can snap a text baseline even with SUBPIXEL_TEXT_FLAG. Move the filtered ink instead.
    // Cache only glyphs that actually lift; the band's mask, glow and all transforms stay live.
    private fun drawLiftedGlyph(canvas: Canvas, block: Block, band: Band, glyph: Glyph) {
        var raster = glyph.raster
        if (raster == null) {
            block.paint.getTextBounds(block.text, glyph.start, glyph.end, bounds)
            // Keep a transparent texel around the ink for bilinear sampling, including overhangs.
            bounds.inset(-1, -1)
            // Keep the fractional X in text shaping rather than filtering the ink sideways at rest.
            val origin = block.x + glyph.x
            val left = bounds.left + (kotlin.math.floor(origin) - block.x)
            bounds.right++
            if (bounds.width() > canvas.maximumBitmapWidth || bounds.height() > canvas.maximumBitmapHeight) {
                canvas.drawTextRun(block.text, glyph.start, glyph.end, glyph.start, glyph.end,
                    glyph.x, band.baseline, glyph.rtl, textPaint)
                return
            }
            raster = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
            raster.density = Bitmap.DENSITY_NONE
            rasterCanvas.setBitmap(raster)
            rasterCanvas.drawTextRun(block.text, glyph.start, glyph.end, glyph.start, glyph.end,
                glyph.x - left, -bounds.top.toFloat(), glyph.rtl, block.paint)
            rasterCanvas.setBitmap(null)
            glyph.rasterLeft = left
            glyph.rasterTop = bounds.top
            glyph.raster = raster
        }
        canvas.drawBitmap(raster, glyph.rasterLeft, band.baseline + glyph.rasterTop, textPaint)
    }

    private fun paintBand(
        canvas: Canvas,
        block: Block,
        band: Band,
        ink: Float,
        liftPx: Float,
        returnMs: Double,
    ): Boolean {
        val extent = block.layout.width.toFloat()
        val row = band.sweepRow
        val rtl = row.rtl
        val feather = dp(LyricMotion.featherDp)
        val frontier = row.frontier
        val unlit = row.width <= 0f || ink <= 0f || if (rtl) frontier >= row.width else frontier <= 0f
        val lit = if (rtl) frontier <= -feather else frontier >= row.width + feather
        val glow = dp(LyricMotion.glowDp)
        val pad = dp(12f)
        val left = -pad
        val top = band.top - pad
        val right = extent + pad
        val bottom = band.bottom + pad
        val layer = canvas.saveLayer(left, top, right, bottom, null)
        textPaint.set(block.paint)
        textPaint.isFilterBitmap = true
        var hasReturningLift = false
        for (glyphIndex in band.glyphs.indices) {
            val glyph = band.glyphs[glyphIndex]
            val rubyMotion = block.rubyMotion
            val motion = rubyMotion?.glyph ?: glyph
            val group = motion.group
            val lift = if (liftPx == 0f || motion.delay == Long.MAX_VALUE) 0f else if (returnMs >= 0.0) {
                if (motion.liftPosition == 0.0 && motion.liftVelocity == 0.0) 0f else {
                    val spring = group?.liftSpring ?: wordSpring
                    spring.sample(returnMs)
                    val position = spring.returning(motion.liftPosition, motion.liftVelocity)
                    if (position != 0.0) hasReturningLift = true
                    liftPx * position.toFloat()
                }
            } else {
                sampleWordLift(motion)
                liftPx * motion.liftPosition.toFloat()
            }
            val scale = 1f + (group?.peak ?: 0f) * motion.envelope
            val saved = canvas.save()
            canvas.translate(motion.shift, lift)
            canvas.scale(scale, scale, rubyMotion?.pivotX ?: (glyph.x + glyph.width / 2),
                rubyMotion?.pivotY ?: band.baseline)
            if (motion.envelope > 0f && (group?.glowStrength ?: 0f) > 0f) {
                val opacity = (128 * motion.envelope * (group?.glowStrength ?: 0f)).roundToInt()
                textPaint.setShadowLayer(glow, 0f, 0f, Color.argb(opacity, 255, 255, 255))
            }
            if (lift != 0f) {
                drawLiftedGlyph(canvas, block, band, glyph)
            } else {
                glyph.raster = null
                canvas.drawTextRun(block.text, glyph.start, glyph.end, glyph.start, glyph.end,
                    glyph.x, band.baseline, glyph.rtl, textPaint)
            }
            textPaint.clearShadowLayer()
            canvas.restoreToCount(saved)
        }
        mask.shader = null
        mask.color = Color.WHITE
        mask.alpha = 255
        when {
            unlit -> {
                mask.alpha = LyricMotion.waiting
                canvas.drawRect(left, top, right, bottom, mask)
            }
            lit -> {
                val high = if (block.backing) LyricMotion.background else LyricMotion.foreground
                mask.alpha = (LyricMotion.waiting + (high - LyricMotion.waiting) * ink).roundToInt()
                canvas.drawRect(left, top, right, bottom, mask)
            }
            ink < 1f -> {
                // Keep the unsung mask at waiting alpha while fading only the sung portion.
                val retiring = canvas.saveLayer(left, top, right, bottom, mask)
                solid.shader = null
                solid.color = Color.WHITE
                solid.alpha = LyricMotion.waiting
                canvas.drawRect(left, top, right, bottom, solid)
                solid.shader = sweepGradient(block, row, feather, fading = true)
                solid.alpha = (255 * ink).roundToInt()
                canvas.drawRect(left, top, right, bottom, solid)
                solid.shader = null
                canvas.restoreToCount(retiring)
            }
            else -> {
                mask.shader = sweepGradient(block, row, feather, fading = false)
                canvas.drawRect(left, top, right, bottom, mask)
                mask.shader = null
            }
        }
        mask.shader = null
        canvas.restoreToCount(layer)
        return hasReturningLift
    }

    private fun drawDots(canvas: Canvas, now: Long) {
        val available = (interludeEnd - interludeStart - LyricMotion.dotExitMs).coerceAtLeast(1L)
        val time = position - interludeStart
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val pivot = if (rtl) width - dp(32f) else dp(32f)
        val sign = if (rtl) -1f else 1f
        var scale = if (reduceMotion) 1f else LyricMotion.dotScale(minOf(time, available), available)
        var opacity = 1f
        if (!reduceMotion && time >= available) {
            val elapsed = time - available
            val p = LyricMotion.emphasis.getInterpolation(LyricMotion.fraction(elapsed, LyricMotion.dotGrowMs))
            scale += (1.2f - scale) * p
            if (elapsed >= LyricMotion.dotGrowMs) {
                val exit = LyricMotion.dotExit.getInterpolation(
                    LyricMotion.fraction(elapsed - LyricMotion.dotGrowMs, LyricMotion.dotFadeMs))
                scale = 1.2f - .7f * exit
                opacity = 1f - exit
            }
        }
        val y = minOf(height, collapsedContentHeight) / 2f
        val save = canvas.save()
        val rowScale = currentScale(now)
        canvas.scale(scale * rowScale, scale * rowScale, pivot, y)
        val interval = (available / 3L).coerceAtLeast(1L)
        val rowAlpha = currentAlpha(now)
        for (i in 0..2) {
            val p = LyricMotion.dotProgress.getInterpolation(LyricMotion.fraction(time - i * interval, interval))
            val enter = if (reduceMotion) 1f else LyricMotion.fraction(time - i * 50L, 750L)
            solid.color = Color.WHITE
            solid.alpha = ((LyricMotion.waiting + (LyricMotion.foreground - LyricMotion.waiting) * p) *
                opacity * enter * enter * rowAlpha).roundToInt()
            canvas.drawCircle(pivot + sign * dp(5f + 22f * i), y, dp(5f), solid)
        }
        canvas.restoreToCount(save)
        if (!reduceMotion && ((scaleDuration > 0L && now < scaleAt + scaleDuration) ||
                (alphaDuration > 0L && now < alphaAt + alphaDuration))) postInvalidateOnAnimation()
    }

    private companion object {
        const val KARAOKE_ROW_MARGIN_DP = 20f
        const val LEGACY_STATIC_LINE_HEIGHT_SP = 26f
        val HanOrKana = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}]")
        val SplitCharacters = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}\\p{IsThai}]")
        val JoinedScripts = Regex("[\\p{IsArabic}\\p{IsDevanagari}]")
    }
}
