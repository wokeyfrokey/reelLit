package com.reellits.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Draggable Hue/Saturation color wheel for Split Toning / Color Grading.
 */
class ColorWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onColorChanged: ((hueDeg: Float, sat: Float) -> Unit)? = null

    private var hueDeg: Float = 0f
    private var sat: Float = 0f

    private var wheelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var satPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val dotStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC000000.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    fun setHueSat(hueDeg: Float, sat: Float) {
        this.hueDeg = ((hueDeg % 360f) + 360f) % 360f
        this.sat = sat.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val cx = w / 2f
        val cy = h / 2f
        val r = (min(w, h) / 2f - 10f).coerceAtLeast(10f)
        val colors = intArrayOf(
            Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN,
            Color.BLUE, Color.MAGENTA, Color.RED
        )
        wheelPaint.shader = SweepGradient(cx, cy, colors, null)
        satPaint.shader = RadialGradient(
            cx, cy, r,
            Color.rgb(140, 140, 140),
            Color.argb(0, 140, 140, 140),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = (min(width, height) / 2f - 10f).coerceAtLeast(10f)

        canvas.drawCircle(cx, cy, r, wheelPaint)
        canvas.drawCircle(cx, cy, r, satPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)

        val rad = (hueDeg * PI / 180.0)
        val dx = cx + (cos(rad) * sat * r).toFloat()
        val dy = cy + (sin(rad) * sat * r).toFloat()
        canvas.drawCircle(dx, dy, 12f, dotFillPaint)
        canvas.drawCircle(dx, dy, 12f, dotStrokePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val cx = width / 2f
                val cy = height / 2f
                val r = (min(width, height) / 2f - 10f).coerceAtLeast(10f)
                val vx = event.x - cx
                val vy = event.y - cy
                val d = hypot(vx, vy)
                val s = (d / r).coerceIn(0f, 1f)
                var deg = Math.toDegrees(atan2(vy.toDouble(), vx.toDouble())).toFloat()
                if (deg < 0f) deg += 360f
                hueDeg = deg
                sat = s
                onColorChanged?.invoke(hueDeg, sat)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
