package com.reellits.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Compact 256-bin RGB + Luma live histogram with clickable Shadow (left) and
 * Highlight (right) clipping warning triangles that toggle viewfinder zebras.
 */
class LiveHistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onClippingTriangleTapped: (() -> Unit)? = null

    private val luma = IntArray(256)
    private val rBins = IntArray(256)
    private val gBins = IntArray(256)
    private val bBins = IntArray(256)
    private var shadowClipped = false
    private var highlightClipped = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAA1C1C1E.toInt() }
    private val rPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FF453A; style = Paint.Style.FILL }
    private val gPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x6630D158; style = Paint.Style.FILL }
    private val bPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x660A84FF; style = Paint.Style.FILL }
    private val lPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAAFFFFFF.toInt(); style = Paint.Style.FILL }
    private val clipIdlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFFFFF }
    private val clipShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0A84FF.toInt() }
    private val clipHighPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF3B30.toInt() }
    private val path = Path()

    fun updateBins(l: IntArray, r: IntArray, g: IntArray, b: IntArray) {
        // Called from the GL render thread; bin arrays are read by onDraw on
        // the UI thread, so the copy must hop threads to stay race-free.
        post {
            System.arraycopy(l, 0, luma, 0, 256)
            System.arraycopy(r, 0, rBins, 0, 256)
            System.arraycopy(g, 0, gBins, 0, 256)
            System.arraycopy(b, 0, bBins, 0, 256)
            shadowClipped = (luma[0] + luma[1] + luma[2]) > 8
            highlightClipped = (luma[253] + luma[254] + luma[255]) > 8
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, 14f, 14f, bgPaint)

        var maxVal = 1
        for (i in 0 until 256) {
            if (luma[i] > maxVal) maxVal = luma[i]
            if (rBins[i] > maxVal) maxVal = rBins[i]
            if (gBins[i] > maxVal) maxVal = gBins[i]
            if (bBins[i] > maxVal) maxVal = bBins[i]
        }

        drawChannel(canvas, rBins, maxVal, rPaint)
        drawChannel(canvas, gBins, maxVal, gPaint)
        drawChannel(canvas, bBins, maxVal, bPaint)
        drawChannel(canvas, luma, maxVal, lPaint)

        // Left shadow clipping triangle
        path.reset()
        path.moveTo(8f, 16f); path.lineTo(18f, 16f); path.lineTo(13f, 7f); path.close()
        canvas.drawPath(path, if (shadowClipped) clipShadowPaint else clipIdlePaint)

        // Right highlight clipping triangle
        path.reset()
        path.moveTo(w - 18f, 16f); path.lineTo(w - 8f, 16f); path.lineTo(w - 13f, 7f); path.close()
        canvas.drawPath(path, if (highlightClipped) clipHighPaint else clipIdlePaint)
    }

    private fun drawChannel(canvas: Canvas, bins: IntArray, maxVal: Int, paint: Paint) {
        val pad = 6f
        val w = (width - pad * 2).coerceAtLeast(1f)
        val h = (height - pad * 2).coerceAtLeast(1f)
        path.reset()
        path.moveTo(pad, pad + h)
        for (i in 0 until 256) {
            val x = pad + (i / 255f) * w
            val y = pad + h - (bins[i].toFloat() / maxVal) * h
            path.lineTo(x, y)
        }
        path.lineTo(pad + w, pad + h)
        path.close()
        canvas.drawPath(path, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            if (event.x < width * 0.25f || event.x > width * 0.75f) {
                onClippingTriangleTapped?.invoke()
                return true
            }
        }
        return true
    }
}
