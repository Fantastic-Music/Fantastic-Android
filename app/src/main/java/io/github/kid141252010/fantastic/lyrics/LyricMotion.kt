package io.github.kid141252010.fantastic.lyrics

import android.view.animation.PathInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Shared lyric timing, typography, and animation curves. */
internal object LyricMotion {
    val line = PathInterpolator(.4f, .1f, 0f, 1f)
    val emphasis = PathInterpolator(.25f, .1f, .25f, 1f)
    val retirement = PathInterpolator(.39f, .575f, .565f, 1f)
    val dotProgress = PathInterpolator(0f, .25f, 1f, .58f)
    val dotExit = PathInterpolator(.25f, 0f, 1f, .2f)
    const val wordLeadMs = 100L
    const val tailSweepMs = 250L
    const val tailEndWindowMs = 500L
    const val featherDp = 30f
    const val glowDp = 5f
    const val foreground = 240
    const val background = 89
    const val waiting = 46
    const val legacyMainSp = 20f
    const val legacyStaticLineHeightSp = 26f
    const val karaokeMainSp = 34f
    const val backgroundSp = 22f
    const val karaokePronunciationSp = 20f
    const val backgroundPronunciationSp = 14f
    const val pronunciationRowPaddingDp = 8f
    const val secondaryTextAlpha = 115 // Player credits and attribution, not karaoke translation masks.
    const val legacyTranslationColor = 0x99ebebf5.toInt()
    const val legacyTranslationAlpha = legacyTranslationColor ushr 24
    const val mainAnnotationTrackingEm = -46f / 2048f
    const val backgroundAnnotationTrackingEm = -22f / 2048f // 14sp
    const val legacyTranslationTrackingEm = -32f / 2048f // 15sp
    const val karaokeTranslationSp = 20f
    const val backgroundTranslationSp = 14f
    const val legacyTranslationSp = 15f
    const val karaokeTranslationMarginDp = 10f
    const val backgroundTranslationMarginDp = 2f
    const val legacyTranslationMarginDp = 4f
    const val scaleEnterDelayMs = 150L
    const val scaleEnterMs = 500L
    const val scaleExitDelayMs = 50L
    const val scaleExitMs = 350L
    const val lineAlphaEnterDelayMs = 250L
    const val lineAlphaEnterMs = 250L
    const val lineAlphaExitMs = 150L
    const val backingEnterMs = 500L // Independent backing height, scale and alpha.
    const val backingExitScaleMs = 500L
    const val backingExitAlphaMs = 250L
    const val backingScale = .9f
    const val interludeMinimum = 7000L
    const val scrubFollowMs = 250L
    const val scrubMaskTauMs = 83L
    const val dotGrowMs = 550L
    const val dotFadeMs = 250L
    const val dotExitMs = dotGrowMs + dotFadeMs
    val dotRowExitMs = maxOf(scaleExitDelayMs + scaleExitMs, lineAlphaEnterMs)
    const val normalScale = .98f
    const val blurTransitionMs = 300L
    const val followRestoreMs = 2_000L
    /** Rows returning after the reader let go travel slower than a playback-driven line change. */
    const val followReturnMs = 650L
    /** Window-relative design units, independent of the lyric font size and the row's own scale. */
    fun liftDistancePx(width: Int, height: Int, smallestWidthDp: Int): Float {
        val aspect = width.toFloat() / height
        val scale = when {
            aspect >= 1.3f && smallestWidthDp >= 600 -> minOf(width / 1376f, height / 1030f)
            aspect > 1.37f -> minOf(width / 1382f, height / 626f)
            else -> minOf(width / 626f, height / 1382f)
        }
        return -3f * scale
    }

    fun fraction(elapsed: Long, duration: Long): Float =
        if (duration <= 0) { if (elapsed >= 0) 1f else 0f } else (elapsed.toFloat() / duration).coerceIn(0f, 1f)

    fun lineDuration(gap: Long): Long = (520 + (gap.coerceIn(200, 750) - 200) * (80f / 550)).roundToInt().toLong()

    /** Dimensionless frequency: shorten the whole response together when a fast line cuts the window. */
    fun playbackResponse(gap: Long): Double {
        val spacing = fraction(gap.coerceIn(200L, 750L) - 200L, 550L)
        return 2.0 * PI * lineDuration(gap) / (480.0 + 270.0 * spacing)
    }

    /** Keep the original response for scrubbing and non-playback moves. */
    fun lineSpringTension(durationMs: Long): Double =
        (1.15 - fraction(durationMs - 520L, 80L) * .30).coerceIn(.85, 1.15).toDouble()
    /** Normalized damping stays in the critical-damping band while gap length changes. */
    fun lineSpringDamping(durationMs: Long): Double =
        (0.88 + fraction(durationMs - 520L, 80L).toDouble() * .12).coerceIn(.88, 1.0)

    /** Signed row offset from the move's timing anchor. */
    fun stagger(distance: Int): Long = 50L * distance

    fun playbackStagger(position: Int, pivot: Int, first: Int, start: Long, earliest: Long): Long =
        maxOf(stagger(maxOf(position, first) - pivot), earliest - start)

    private const val lineSettle = 9.23 // (1 + u) * e^-u leaves 1e-3 of the distance

    enum class FocusMotion { NONE, ENTER, EXIT }

    /** One trajectory per row, including the velocity carried into its next target. */
    class LineMove {
        var position = 0f
            private set
        private var velocity = 0.0
        private var target = 0f
        private var offset = 0.0
        private var backingShare = 0.0
        private var progressFrom = 0f
        private var initialVelocity = 0.0
        private var stiffness = 0.0
        private var response = 0.0
        private var endDistance = 0.0
        private var endTangent = 0.0
        private var startAt = Long.MIN_VALUE
        private var endAt = Long.MIN_VALUE
        private var nextTarget = 0f
        private var nextStart = Long.MAX_VALUE
        private var nextEnd = 0L
        private var nextBackingShare = 0.0
        private var nextResponse = 0.0

        fun reset(visualTop: Float) {
            target = visualTop
            position = visualTop
            velocity = 0.0
            offset = 0.0
            backingShare = 0.0
            response = 0.0
            progressFrom = 0f
            startAt = Long.MIN_VALUE
            endAt = Long.MIN_VALUE
            nextStart = Long.MAX_VALUE
        }

        fun rebase(top: Float, now: Long) {
            if (nextStart != Long.MAX_VALUE) {
                nextTarget = top
                return
            }
            if (target == top) return
            if (now < endAt) refit(top, now, endAt) else target = top
        }

        // A height change must not apply the new destination retroactively to elapsed frames.
        private fun refit(top: Float, now: Long, end: Long) {
            sampleSpring(now)
            progressFrom = progress(position)
            startSpring(top, now, end)
        }

        fun shiftTime(delta: Long) {
            if (startAt != Long.MIN_VALUE) {
                startAt += delta
                endAt += delta
            }
            if (nextStart != Long.MAX_VALUE) {
                nextStart += delta
                nextEnd += delta
            }
        }

        /** Revise the deadline for the existing target without replaying its start. */
        fun reschedule(start: Long, end: Long, now: Long) {
            if (nextStart != Long.MAX_VALUE) {
                nextStart = maxOf(start, now)
                nextEnd = end
            } else if (now < endAt && end != endAt && offset != 0.0) {
                refit(target, now, end)
            }
        }

        /** Rebase the shared translation without losing the elapsed frame on successive layouts. */
        fun followScrub(visualOffset: Float, now: Long, continuing: Boolean) {
            val shift = visualOffset - position
            if (!continuing || visualOffset == 0f || visualOffset * position <= 0f || shift * position < 0f) {
                // A reversal can happen before the previous destination reaches the viewport.
                reset(visualOffset)
            } else {
                if (shift == 0f) return
                sampleSpring(now)
                position += shift
            }
            startSpring(0f, now, now + scrubFollowMs)
        }

        fun retarget(
            top: Float, visualTop: Float, start: Long, end: Long, now: Long, backingShare: Double,
            response: Double,
            keepEarlierStart: Boolean, replacePendingTiming: Boolean,
        ) {
            if (nextStart != Long.MAX_VALUE && nextTarget == top) {
                if (replacePendingTiming) reschedule(start, end, now)
                return
            }
            val canAdvance = position == visualTop
            if (nextStart <= now) beginNext()
            // A newer playback target can supersede an unstarted trailing row, but cannot keep delaying it.
            val handoff = if (keepEarlierStart) minOf(nextStart, start) else start
            nextStart = Long.MAX_VALUE
            if (target == top && (now < endAt || visualTop == top)) return
            if (handoff <= now) {
                // Consume the elapsed frame unless layout or the crossing guard displaced this row.
                if (canAdvance) sampleSpring(now) else position = visualTop
                this.response = response
                this.backingShare = backingShare
                startSpring(top, now, end)
                progressFrom = 0f
            } else {
                nextTarget = top
                nextStart = handoff
                nextEnd = end
                nextBackingShare = backingShare
                nextResponse = response
            }
        }

        fun sample(now: Long): Boolean {
            if (now >= nextStart) beginNext()
            sampleSpring(now)
            return nextStart != Long.MAX_VALUE || (now < endAt && offset != 0.0)
        }

        // A collapsing backing can still occupy layout space above the playback slot.
        fun progress(visualTop: Float): Float = when {
            nextStart != Long.MAX_VALUE -> 0f
            offset == 0.0 -> 1f
            else -> progressFrom + (1f - progressFrom) * (1f - (visualTop - target) / offset.toFloat()).coerceIn(0f, 1f)
        }

        private fun beginNext() {
            val start = maxOf(nextStart, startAt)
            sampleSpring(start)
            backingShare = nextBackingShare
            response = nextResponse
            startSpring(nextTarget, start, nextEnd)
            progressFrom = 0f
            nextStart = Long.MAX_VALUE
        }

        private fun startSpring(top: Float, start: Long, end: Long) {
            offset = (position - top).toDouble()
            initialVelocity = velocity
            startAt = start
            endAt = maxOf(start, end)
            stiffness = springStiffness()
            if (response > 0.0) {
                // Cancel the residual position and velocity at the deadline without changing either at t=0.
                val duration = (endAt - startAt).toDouble()
                val decay = exp(-stiffness * duration)
                val slope = initialVelocity + stiffness * springOffset
                endDistance = (springOffset + slope * duration) * decay
                endTangent = (slope * decay - stiffness * endDistance) * duration
            }
            target = top
        }

        // Only the spring carries the inherited velocity. Bound it against its own distance.
        private val springOffset: Double get() = offset * (1.0 - backingShare)

        private fun springStiffness(): Double = if (offset == 0.0 || endAt == startAt) 0.0 else {
            val duration = endAt - startAt
            maxOf(
                if (response > 0.0) response / duration
                else lineSettle * lineSpringTension(duration) / (duration * lineSpringDamping(duration)),
                -initialVelocity / springOffset,
            )
        }

        private fun sampleSpring(now: Long) {
            if (now >= endAt || offset == 0.0) {
                position = target
                velocity = 0.0
                return
            }
            val elapsed = (now - startAt).coerceAtLeast(0L).toDouble()
            val remaining = (endAt - now).toDouble()
            val tail = if (response > 0.0) 0.0 else ((1.0 / stiffness) - remaining).coerceAtLeast(0.0) / remaining
            val time = elapsed + tail * tail * remaining
            val decay = exp(-stiffness * time)
            val spring = springOffset
            val slope = initialVelocity + stiffness * spring
            val displacement = spring + slope * time
            var distance = displacement * decay
            velocity = (slope - stiffness * displacement) * decay * (1.0 + tail * (2.0 + tail))
            val duration = (endAt - startAt).toDouble()
            val u = elapsed / duration
            if (response > 0.0) {
                // Cubic Hermite endpoint correction, including its derivative for mid-flight retargets.
                distance -= u * u * ((3.0 - 2.0 * u) * endDistance + (u - 1.0) * endTangent)
                velocity -= u * (6.0 * (1.0 - u) * endDistance + (3.0 * u - 2.0) * endTangent) / duration
            }
            if (backingShare > 0.0) {
                // Move a little more backing distance earlier while preserving a zero-speed arrival.
                val rest = (1.0 - u).coerceIn(0.0, 1.0)
                val backing = offset - spring
                val smoothStep = u * u * u * (10.0 + u * (-15.0 + 6.0 * u))
                val fastTail = 1.0 - rest * rest * rest * rest * (1.0 + 4.0 * u)
                val smooth = 0.25 * smoothStep + 0.75 * fastTail
                val smoothVelocity =
                    (7.5 * u * u * rest * rest + 15.0 * u * rest * rest * rest) / duration
                distance += backing * (1.0 - smooth)
                velocity -= backing * smoothVelocity
            }
            position = (target + distance).toFloat()
        }
    }

    /** Sample the two initial conditions once for all glyphs sharing a return clock. */
    class LiftSpring(longNoteMs: Long = 0L) {
        // Ordinary words: unit mass, stiffness 14, damping 7. Long-note letters are critically damped.
        private val decay = if (longNoteMs > 0L) 2.0 * PI * 1000 / minOf(longNoteMs, 3000L) else 3.5
        private val stiffness = if (longNoteMs > 0L) decay * decay else 14.0
        private val frequency = if (longNoteMs > 0L) 0.0 else sqrt(stiffness - decay * decay)
        private var sampledMs = Double.NaN
        private var remaining = 1.0
        private var carry = 0.0

        fun sample(elapsedMs: Double) {
            if (sampledMs == elapsedMs) return
            sampledMs = elapsedMs
            val t = elapsedMs / 1000.0
            val envelope = exp(-decay * t)
            if (frequency == 0.0) {
                carry = envelope * t
                remaining = envelope * (1.0 + decay * t)
            } else {
                carry = envelope * sin(frequency * t) / frequency
                remaining = envelope * cos(frequency * t) + decay * carry
            }
        }

        val rise get() = 1.0 - remaining
        val riseVelocity get() = stiffness * carry

        fun returning(position: Double, velocity: Double): Double {
            val y = position * remaining + velocity * carry
            val v = velocity * (remaining - 2.0 * decay * carry) - position * riseVelocity
            return if (abs(y) < .01 && abs(v) < .01) 0.0 else y
        }
    }

    fun liftDelay(duration: Long, index: Int, count: Int, hanOrKana: Boolean): Long {
        val step = if (hanOrKana) .8 else .4
        return (minOf(duration.toDouble() / count, 1000.0) * step * (index + 1)).roundToInt().toLong()
    }

    fun attackDelay(duration: Long, index: Int, count: Int): Long =
        (minOf(.4f * duration / count, 400f) * index).roundToInt().toLong()

    /** Release starts before a long attack necessarily completes. Its source is the value at release, not the peak. */
    fun envelope(elapsed: Long, duration: Long, index: Int, count: Int): Float {
        val attack = minOf(duration, 3000)
        val offset = attackDelay(duration, index, count)
        val t = elapsed - offset
        if (t <= 0 || attack <= 0) return 0f
        val release = (index * minOf(.4f * duration / count, 400f) + 2f * duration / count).roundToInt() - offset
        val start = emphasis.getInterpolation(fraction(minOf(t, release), attack))
        return start * (1f - emphasis.getInterpolation(fraction(t - release, attack)))
    }

    /** Fraction of the feather carried into the next word on the same row. */
    fun featherExtension(cjk: Boolean, grouped: Boolean, length: Int, total: Int,
        pairedExpansion: Boolean): Float = when {
        cjk && !pairedExpansion -> 0f
        grouped -> if (length <= 2) .25f else .12f
        total <= 2 -> .5f
        else -> .25f
    }

    // Full sample table for the interlude pulse curve.
    private val pulse = floatArrayOf(
        0f, .0005f, .002f, .004f, .007f, .01f, .0138f, .02f, .026f, .032f, .039f,
        .048f, .058f, .071f, .086f, .102f, .119f, .135f, .153f, .172f, .194f,
        .215f, .234f, .257f, .279f, .299f, .32f, .34f, .358f, .373f, .389f,
        .404f, .418f, .43f, .44f, .45f, .458f, .466f, .473f, .479f, .483f,
        .4875f, .491f, .494f, .496f, .498f, .499f, .4995f, .5f, .5005f, .502f,
        .504f, .507f, .51f, .5138f, .52f, .526f, .532f, .539f, .548f, .558f,
        .571f, .586f, .602f, .619f, .635f, .653f, .672f, .694f, .715f, .734f,
        .757f, .779f, .799f, .82f, .84f, .858f, .873f, .889f, .904f, .918f,
        .93f, .94f, .95f, .958f, .966f, .973f, .979f, .983f, .9875f, .991f,
        .994f, .996f, .998f, .999f, .9995f, 1f,
    )
    fun dotScale(elapsed: Long, availableMs: Long): Float {
        val cycles = ((availableMs + 3999L) / 4000L).coerceAtLeast(1L)
        val cycleMs = (availableMs / cycles).coerceAtLeast(1L)
        val index = (elapsed.coerceAtLeast(0L) % cycleMs).toFloat() / cycleMs * pulse.lastIndex
        val lower = index.toInt().coerceAtMost(pulse.lastIndex - 1)
        val sample = pulse[lower] + (pulse[lower + 1] - pulse[lower]) * (index - lower)
        return 1f + .4f * minOf(sample, 1f - sample)
    }

}
