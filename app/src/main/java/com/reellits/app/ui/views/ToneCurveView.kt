package com.reellits.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.reellits.app.core.CinemaLookParams
import com.reellits.app.core.CurveChannel
import com.reellits.app.core.CurvePoint
import kotlin.math.hypot

/**
 * Interactive monotone cubic spline tone curve view (zero third-party libraries).
 * Supports tap-to-add, drag-to-sculpt, and double-tap-to-remove control points.
 */
class ToneCurveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onCurveChanged: ((CurveChannel, List<CurvePoint>) -> Unit)? = null

    private var channel: CurveChannel = CurveChannel.LUMA
    private var points: MutableList<CurvePoint> = CinemaLookParams.DEFAULT_CURVE.toMutableList()
    private var draggingIndex: Int = -1
    private val lutScratch = FloatArray(256)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1C1C1E.toInt()
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x26FFFFFF
        strokeWidth = 1.5f
    }
    private val diagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        strokeWidth = 2f
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 4f
        style = Paint.Style.STROKE
    }
    private val pointFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF9F0A.toInt()
        style = Paint.Style.FILL
    }
    private val pointStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val curvePath = Path()

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val idx = findNearestPoint(e.x, e.y, thresholdPx = 42f)
            if (idx > 0 && idx < points.size - 1) {
                points.removeAt(idx)
                onCurveChanged?.invoke(channel, points.toList())
                invalidate()
                return true
            }
            return false
        }
    })

    fun setCurve(channel: CurveChannel, newPoints: List<CurvePoint>) {
        this.channel = channel
        this.points = newPoints.sortedBy { it.x }.toMutableList().ifEmpty {
            CinemaLookParams.DEFAULT_CURVE.toMutableList()
        }
        curvePaint.color = when (channel) {
            CurveChannel.LUMA -> Color.WHITE
            CurveChannel.RED -> 0xFFFF453A.toInt()
            CurveChannel.GREEN -> 0xFF30D158.toInt()
            CurveChannel.BLUE -> 0xFF0A84FF.toInt()
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val pad = 20f
        val w = (width - pad * 2).coerceAtLeast(1f)
        val h = (height - pad * 2).coerceAtLeast(1f)

        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 24f, 24f, bgPaint)

        // 4x4 grid
        for (i in 1..3) {
            val gx = pad + w * i / 4f
            val gy = pad + h * i / 4f
            canvas.drawLine(gx, pad, gx, pad + h, gridPaint)
            canvas.drawLine(pad, gy, pad + w, gy, gridPaint)
        }
        // Diagonal baseline
        canvas.drawLine(pad, pad + h, pad + w, pad, diagPaint)

        // Evaluate spline
        CinemaLookParams().withCurve(channel, points).sampleCurveLut256(channel, lutScratch)
        curvePath.reset()
        for (i in 0 until 256) {
            val x = pad + (i / 255f) * w
            val y = pad + (1f - lutScratch[i]) * h
            if (i == 0) curvePath.moveTo(x, y) else curvePath.lineTo(x, y)
        }
        canvas.drawPath(curvePath, curvePaint)

        // Control points
        for (pt in points) {
            val px = pad + pt.x * w
            val py = pad + (1f - pt.y) * h
            canvas.drawCircle(px, py, 12f, pointFillPaint)
            canvas.drawCircle(px, py, 12f, pointStrokePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        gestureDetector.onTouchEvent(event)

        val pad = 20f
        val w = (width - pad * 2).coerceAtLeast(1f)
        val h = (height - pad * 2).coerceAtLeast(1f)
        val nx = ((event.x - pad) / w).coerceIn(0f, 1f)
        val ny = (1f - ((event.y - pad) / h)).coerceIn(0f, 1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = findNearestPoint(event.x, event.y, thresholdPx = 48f)
                draggingIndex = if (hit >= 0) {
                    hit
                } else {
                    val np = CurvePoint(nx, ny)
                    points.add(np)
                    points.sortBy { it.x }
                    val idx = points.indexOf(np)
                    onCurveChanged?.invoke(channel, points.toList())
                    invalidate()
                    idx
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (draggingIndex in points.indices) {
                    val minX = if (draggingIndex == 0) 0f else points[draggingIndex - 1].x + 0.02f
                    val maxX = if (draggingIndex == points.lastIndex) 1f else points[draggingIndex + 1].x - 0.02f
                    points[draggingIndex] = CurvePoint(nx.coerceIn(minX, maxX), ny)
                    onCurveChanged?.invoke(channel, points.toList())
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                draggingIndex = -1
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun findNearestPoint(ex: Float, ey: Float, thresholdPx: Float): Int {
        val pad = 20f
        val w = (width - pad * 2).coerceAtLeast(1f)
        val h = (height - pad * 2).coerceAtLeast(1f)
        var bestIdx = -1
        var bestDist = thresholdPx
        for (i in points.indices) {
            val px = pad + points[i].x * w
            val py = pad + (1f - points[i].y) * h
            val d = hypot(ex - px, ey - py)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }
}
