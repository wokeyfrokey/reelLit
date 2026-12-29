package com.reellits.app.ui.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.roundToLong

/**
 * Smooth log-spaced ruler with two-stage magnetic snapping to absolute stops.
 *
 * Pixels map linearly to log2(value) (ISO / shutter) so every full stop spans
 * one identical physical distance; EV-style third-detent tables scroll linearly.
 * While dragging, the value glides continuously through intermediate stops
 * (exposure animates without stepping); within ~12% of a stop's local tick
 * spacing the needle magnetically latches onto the exact absolute value and
 * fires a CLOCK_TICK haptic. On finger-up a short 120 ms decelerate animation
 * settles the ruler onto the nearest stop.
 *
 * The view is a dumb scrub surface: it owns the stop table + labels and emits
 * (value, snappedStopIndex) — applying the value to the camera is the caller's
 * job so AUTO/MANUAL handoff policy stays in MainActivity.
 */
class ExposureScrubberView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** value = continuous candidate (exact stop when snapped), stopIdx = -1 while between stops. */
    var onValueScrub: ((value: Long, stopIdx: Int) -> Unit)? = null
    var onScrubSettled: ((value: Long, stopIdx: Int) -> Unit)? = null

    private var stops = LongArray(0)
    private var positions = FloatArray(0)      // cumulative px, same length as stops
    private var useLog = true
    private var hasAutoDetent = false
    private var autoHandoffValue: Long = 0L
    private var startedInAuto = false
    private var amberIdx = -1
    private var defaultIdx = 0
    private var shortFor: (Long) -> String = { it.toString() }

    private var scrollPos = 0f                 // px position currently under the needle
    private var dragStartX = 0f
    private var dragStartScroll = 0f
    private var isDragging = false
    private var lastHapticIdx = -1
    private var settleAnim: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private val perStopPx = 64f * density      // px span of one full stop (log mode)
    private val linearDetentPx = 24f * density // detent pitch for linear (EV thirds) tables
    private val minTickPx = 22f * density      // keeps near-equal stops (1/48 vs 1/50) usable
    private val autoGapPx = 40f * density      // extra visual gap separating far-left A detent

    private val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x4DFFFFFF
        strokeWidth = 2f
    }
    private val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 2.5f
    }
    private val amberTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF9F0A.toInt()
        strokeWidth = 3f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt()
        textSize = 9f * density
    }
    private val autoInactiveLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8E8E93.toInt()
        textSize = 10f * density
        isFakeBoldText = true
    }
    private val amberLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF9F0A.toInt()
        textSize = 9f * density
        isFakeBoldText = true
    }
    private val autoAmberLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF9F0A.toInt()
        textSize = 10f * density
        isFakeBoldText = true
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF9F0A.toInt()
        style = Paint.Style.FILL
    }
    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        strokeWidth = 1.5f
    }
    private val trianglePath = Path()

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            animateTo(defaultIdx, notify = true)
            return true
        }
    })

    init {
        alpha = IDLE_ALPHA
    }

    /**
     * Installs a stop table. [values] must be ascending. [amber] is the stop
     * highlighted in #FF9F0A (e.g. the live 180° shutter stop); [current]
     * centers the needle on the nearest stop.
     */
    fun setStops(
        values: LongArray,
        logSpaced: Boolean,
        current: Long,
        default: Long,
        amber: Long?,
        autoDetent: Boolean = false,
        tickLabelFor: (Long) -> String = { it.toString() }
    ) {
        require(values.isNotEmpty()) { "stop table must not be empty" }
        hasAutoDetent = autoDetent
        stops = if (autoDetent) {
            LongArray(values.size + 1) { i -> if (i == 0) AUTO_STOP_VALUE else values[i - 1] }
        } else {
            values
        }
        useLog = logSpaced
        this.shortFor = tickLabelFor
        rebuildPositions() // must precede any position lookups (empty-array guard)
        amberIdx = amber?.let { a -> stops.indexOfFirst { it == a } } ?: -1
        defaultIdx = nearestIndex(default)
        scrollPos = positions[nearestIndex(current)]
        lastHapticIdx = -1
        invalidate()
    }

    /** Re-highlight the amber stop (e.g. after an FPS change moves 180°) without recentering. */
    fun setAmber(amber: Long?) {
        amberIdx = amber?.let { a -> stops.indexOfFirst { it == a } } ?: -1
        rebuildPositions()
        invalidate()
    }

    /** Live metered value to jump to when scrubbing right off the far-left A detent. */
    fun setAutoHandoffValue(value: Long) {
        autoHandoffValue = value
    }

    /** Move the needle to the nearest stop of [value] without notifying. */
    fun syncTo(value: Long, animate: Boolean = false) {
        if (stops.isEmpty()) return
        val target = positions[nearestIndex(value)]
        if (!animate) {
            scrollPos = target
            invalidate()
            return
        }
        animateToPos(target, notify = false)
    }

    val currentStopValue: Long
        get() = if (stops.isEmpty()) 0L else stops[nearestIndexFromPos(scrollPos)]

    private fun rebuildPositions() {
        if (positions.size != stops.size) positions = FloatArray(stops.size)
        if (stops.isEmpty()) return
        positions[0] = 0f
        for (i in 1 until stops.size) {
            if (hasAutoDetent && i == 1) {
                positions[i] = positions[0] + autoGapPx
                continue
            }
            val prev = stops[i - 1].coerceAtLeast(1L).toDouble()
            val cur = stops[i].coerceAtLeast(1L).toDouble()
            val stopDist = if (useLog && prev > 0.0) ln(cur / prev) / LN2 else 1.0
            val px = (stopDist * perStopPx.toDouble()).toFloat()
                .coerceAtLeast(if (useLog) minTickPx else linearDetentPx)
            positions[i] = positions[i - 1] + px
        }
    }

    private fun nearestIndex(value: Long): Int {
        if (hasAutoDetent && value == AUTO_STOP_VALUE) return 0
        return nearestIndexFromPos(posForValue(value))
    }

    /** Maps a continuous value back into cumulative-px space under the active spacing model. */
    private fun posForValue(value: Long): Float {
        if (stops.isEmpty()) return 0f
        if (hasAutoDetent && value == AUTO_STOP_VALUE) return positions[0]
        val startIdx = if (hasAutoDetent && stops.size > 1) 1 else 0
        if (value <= stops[startIdx]) return positions[startIdx]
        if (value >= stops.last()) return positions.last()
        var i = startIdx
        while (i < stops.size - 1 && stops[i + 1] < value) i++
        return if (useLog) {
            val a = stops[i].coerceAtLeast(1L).toDouble()
            val b = maxOf(stops[i + 1].coerceAtLeast(2L).toDouble(), a + 1.0)
            val v = value.coerceAtLeast(1L).toDouble()
            positions[i] + (ln(v / a) / ln(b / a)).coerceIn(0.0, 1.0).toFloat() * (positions[i + 1] - positions[i])
        } else {
            val a = stops[i].toDouble()
            val b = stops[i + 1].toDouble()
            val f = if (b > a) (value - a) / (b - a) else 0.0
            positions[i] + f.coerceIn(0.0, 1.0).toFloat() * (positions[i + 1] - positions[i])
        }
    }

    private fun nearestIndexFromPos(pos: Float): Int {
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        for (i in positions.indices) {
            val d = kotlin.math.abs(positions[i] - pos)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    /** Continuous (unsnapped) value for [pos] under the current spacing model. */
    private fun valueAtPos(pos: Float): Long {
        if (stops.isEmpty()) return 0L
        if (hasAutoDetent && stops.size > 1) {
            if (pos <= positions[0] + autoGapPx * 0.45f) return AUTO_STOP_VALUE
            if (pos <= positions[1]) return stops[1]
        }
        val startIdx = if (hasAutoDetent && stops.size > 1) 1 else 0
        if (pos <= positions[startIdx]) return stops[startIdx]
        if (pos >= positions.last()) return stops.last()
        var i = startIdx
        while (i < positions.size - 1 && positions[i + 1] < pos) i++
        val span = (positions[i + 1] - positions[i]).coerceAtLeast(1f)
        val f = ((pos - positions[i]) / span).coerceIn(0f, 1f)
        return if (useLog) {
            val a = ln(stops[i].coerceAtLeast(1L).toDouble())
            val b = ln(stops[i + 1].coerceAtLeast(1L).toDouble())
            exp(a + (b - a) * f).roundToLong().coerceIn(stops[i], stops[i + 1])
        } else {
            (stops[i] + ((stops[i + 1] - stops[i]) * f)).roundToLong()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width * 0.5f
        val midY = height * 0.46f

        canvas.drawLine(0f, midY, width.toFloat(), midY, baselinePaint)

        val activeIdx = nearestIndexFromPos(scrollPos)
        var lastLabelRight = -Float.MAX_VALUE
        for (i in stops.indices) {
            val x = cx + (positions[i] - scrollPos)
            if (x < -minTickPx - autoGapPx || x > width + minTickPx + autoGapPx) continue
            val isAuto = hasAutoDetent && i == 0
            val isAmber = (isAuto && activeIdx == 0) || i == amberIdx
            val major = isAuto || isAmber || !useLog || i % 3 == 0 || i == activeIdx
            val halfH = when {
                isAuto -> height * 0.28f
                major -> height * 0.21f
                else -> height * 0.13f
            }
            canvas.drawLine(
                x, midY - height * 0.10f - halfH, x, midY - height * 0.10f,
                when {
                    isAmber -> amberTickPaint
                    major -> majorTickPaint
                    else -> minorTickPaint
                }
            )
            // Tiny absolute-value labels under the baseline; collision-skipping so
            // tight tables (1/48 vs 1/50, 64 vs 80) never overprint each other.
            val label = if (isAuto) "A" else shortFor(stops[i])
            val lp = when {
                isAuto && activeIdx == 0 -> autoAmberLabelPaint
                isAuto -> autoInactiveLabelPaint
                isAmber -> amberLabelPaint
                else -> labelPaint
            }
            val lw = lp.measureText(label)
            if (x - lw / 2f > lastLabelRight + 4f * density) {
                canvas.drawText(label, x - lw / 2f, midY + height * 0.34f, lp)
                lastLabelRight = x + lw / 2f
            }
        }

        // Fixed amber needle triangle + stem
        val triHalf = 6f * density
        val triTop = 2f * density
        val triBot = triTop + 7f * density
        trianglePath.reset()
        trianglePath.moveTo(cx - triHalf, triTop)
        trianglePath.lineTo(cx + triHalf, triTop)
        trianglePath.lineTo(cx, triBot)
        trianglePath.close()
        canvas.drawPath(trianglePath, needlePaint)
        canvas.drawRect(cx - 1.5f, triBot, cx + 1.5f, height - 4f, needlePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (stops.isEmpty() || positions.isEmpty() || !event.x.isFinite()) return false
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                settleAnim?.cancel()
                isDragging = true
                dragStartX = event.x
                dragStartScroll = scrollPos
                startedInAuto = hasAutoDetent && stops.size > 1 && scrollPos <= positions[0] + autoGapPx * 0.45f
                animate().alpha(1f).setDuration(90L).start()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging && stops.isNotEmpty()) {
                    val max = positions.last()
                    val candidate = (dragStartScroll + (dragStartX - event.x)).coerceIn(0f, max)
                    if (startedInAuto && hasAutoDetent && stops.size > 1 && candidate > positions[0] + autoGapPx * 0.45f) {
                        startedInAuto = false
                        val handoffIdx = if (autoHandoffValue > 0L) {
                            nearestIndexFromPos(posForValue(autoHandoffValue)).coerceAtLeast(1)
                        } else {
                            1
                        }
                        scrollPos = positions[handoffIdx]
                        dragStartScroll = scrollPos
                        dragStartX = event.x
                        lastHapticIdx = handoffIdx
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onValueScrub?.invoke(stops[handoffIdx], handoffIdx)
                        invalidate()
                        return true
                    }
                    scrollPos = candidate
                    applyDragValue()
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                val idx = nearestIndexFromPos(scrollPos)
                animateTo(idx, notify = true)
                animate().alpha(IDLE_ALPHA).setDuration(260L).start()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** Two-stage snap stage 1: magnetic pull to exact stops within ~12% local spacing. */
    private fun applyDragValue() {
        val pos = scrollPos
        val idx = nearestIndexFromPos(pos)
        val localSpacing = if (stops.size > 1) {
            val left = if (idx > 0) positions[idx] - positions[idx - 1] else positions[1] - positions[0]
            val right = if (idx < positions.size - 1) positions[idx + 1] - positions[idx] else left
            minOf(left, right)
        } else perStopPx
        val extraStrong = if (idx == defaultIdx) 2f else 1f
        val threshold = (localSpacing * 0.12f * extraStrong).coerceAtMost(18f * density)
        val dist = kotlin.math.abs(positions[idx] - pos)
        if (dist <= threshold) {
            if (idx != lastHapticIdx) {
                lastHapticIdx = idx
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            onValueScrub?.invoke(stops[idx], idx)
        } else {
            lastHapticIdx = -1
            onValueScrub?.invoke(valueAtPos(pos), -1)
        }
    }

    /** Two-stage snap stage 2: 120 ms decelerate settle onto the nearest stop. */
    private fun animateTo(idx: Int, notify: Boolean) {
        val target = positions.getOrElse(idx) { return }
        val value = stops.getOrElse(idx) { return }
        animateToPos(target, notify, value, idx)
    }

    private fun animateToPos(target: Float, notify: Boolean, finalValue: Long = -1L, stopIdx: Int = -1) {
        settleAnim?.cancel()
        val from = scrollPos
        if (kotlin.math.abs(from - target) < 0.5f) {
            scrollPos = target
            invalidate()
            if (notify && stopIdx >= 0) onScrubSettled?.invoke(finalValue, stopIdx)
            return
        }
        settleAnim = ValueAnimator.ofFloat(from, target).apply {
            duration = 120L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                scrollPos = it.animatedValue as Float
                invalidate()
            }
            // A cancelled settle (new drag interrupting) must NOT overwrite the
            // fresh scrollPos nor fire a stale onScrubSettled value.
            var cancelled = false
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled) return
                    scrollPos = target
                    invalidate()
                    if (notify && stopIdx >= 0) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onScrubSettled?.invoke(finalValue, stopIdx)
                    }
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        settleAnim?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        /** Sentinel stop value emitted for the far-left Fujifilm-style Auto (`A`) detent. */
        const val AUTO_STOP_VALUE: Long = Long.MIN_VALUE
        private const val IDLE_ALPHA = 0.45f
        private const val LN2 = 0.6931471805599453
    }
}
