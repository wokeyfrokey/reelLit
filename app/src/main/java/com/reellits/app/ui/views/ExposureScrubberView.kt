package com.reellits.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Minimalist horizontal exposure / shutter speed scrubber ruler (zero third-party libraries).
 *
 * - Idle opacity: 45% so it never obstructs framing.
 * - Dragging opacity: 100% with CLOCK_TICK haptic on every discrete detent.
 * - Double-tap snaps back to defaultIndex.
 */
class ExposureScrubberView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onIndexChanged: ((index: Int, fromUser: Boolean) -> Unit)? = null

    private var tickCount: Int = 13
    private var majorEvery: Int = 3
    private var selectedIndex: Int = 6
    private var defaultIndex: Int = 6
    private var tickSpacingPx: Float = 0f

    private var dragStartX: Float = 0f
    private var dragStartIndex: Float = 0f
    private var isDragging: Boolean = false
    private var floatIndex: Float = 6f

    private val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x4DFFFFFF
        strokeWidth = 2f
    }
    private val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 2.5f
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
            setSelectedIndex(defaultIndex, notify = true, haptic = true)
            return true
        }
    })

    init {
        val density = resources.displayMetrics.density
        tickSpacingPx = 18f * density
        alpha = IDLE_ALPHA
    }

    fun configure(count: Int, selected: Int, defaultIdx: Int, majorStep: Int = 3) {
        tickCount = count.coerceAtLeast(2)
        majorEvery = majorStep.coerceAtLeast(1)
        defaultIndex = defaultIdx.coerceIn(0, tickCount - 1)
        selectedIndex = selected.coerceIn(0, tickCount - 1)
        floatIndex = selectedIndex.toFloat()
        invalidate()
    }

    fun setSelectedIndex(index: Int, notify: Boolean = false, haptic: Boolean = false) {
        val clamped = index.coerceIn(0, tickCount - 1)
        val changed = clamped != selectedIndex
        selectedIndex = clamped
        floatIndex = clamped.toFloat()
        if (changed && haptic) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        if (changed && notify) {
            onIndexChanged?.invoke(clamped, true)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width * 0.5f
        val midY = height * 0.58f
        val minorH = height * 0.24f
        val majorH = height * 0.42f

        // Subtle baseline
        canvas.drawLine(0f, midY, width.toFloat(), midY, baselinePaint)

        // Draw scrolling vertical ticks centered around floatIndex
        for (i in 0 until tickCount) {
            val x = cx + (i - floatIndex) * tickSpacingPx
            if (x < -tickSpacingPx || x > width + tickSpacingPx) continue
            val isMajor = (i - defaultIndex) % majorEvery == 0
            val halfH = if (isMajor) majorH * 0.5f else minorH * 0.5f
            canvas.drawLine(x, midY - halfH, x, midY + halfH, if (isMajor) majorTickPaint else minorTickPaint)
        }

        // Fixed amber center needle + triangle
        val triHalf = 6f * resources.displayMetrics.density
        val triTop = 2f * resources.displayMetrics.density
        val triBot = triTop + 7f * resources.displayMetrics.density
        trianglePath.reset()
        trianglePath.moveTo(cx - triHalf, triTop)
        trianglePath.lineTo(cx + triHalf, triTop)
        trianglePath.lineTo(cx, triBot)
        trianglePath.close()
        canvas.drawPath(trianglePath, needlePaint)
        canvas.drawRect(cx - 1.5f, triBot, cx + 1.5f, height - 4f, needlePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isDragging = true
                dragStartX = event.x
                dragStartIndex = floatIndex
                animate().alpha(1f).setDuration(90L).start()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging) {
                    val deltaPx = dragStartX - event.x
                    val nextFloat = (dragStartIndex + deltaPx / tickSpacingPx)
                        .coerceIn(0f, (tickCount - 1).toFloat())
                    floatIndex = nextFloat
                    val snapped = nextFloat.roundToInt().coerceIn(0, tickCount - 1)
                    if (snapped != selectedIndex) {
                        selectedIndex = snapped
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onIndexChanged?.invoke(snapped, true)
                    }
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                floatIndex = selectedIndex.toFloat()
                invalidate()
                animate().alpha(IDLE_ALPHA).setDuration(260L).start()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        private const val IDLE_ALPHA = 0.45f
    }
}
