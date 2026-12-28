package com.reellits.app.ui.views

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.Shader
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.roundToInt

/**
 * Shared tap-to-focus reticle view for both :phosLit and :reelLit.
 *
 * Renders a 56dp #FF9F0A amber square outline (with subtle inward midpoint
 * ticks) centered inside an 88dp × 88dp bounds so the ~7dp GPU RenderEffect
 * blur halo has 16dp padding on every side and never clips at view edges.
 *
 * Driven by real Camera2 CaptureResult.CONTROL_AF_STATE transitions:
 * - SEEKING: blurred via GPU RenderEffect.createBlurEffect, scale 1.12f, alpha 1.0f.
 * - FOCUSED: smoothly animates blur 7dp -> 0dp and scale 1.12f -> 1.0f over 140ms,
 *   calls setRenderEffect(null) at 0f, fires CLOCK_TICK haptic, then dims to 0.30f after 1500ms.
 * - LOCKED: snaps crisp on focus lock, double-pulses, and stays visible at 0.45f alpha.
 *
 * Strictly viewfinder-only overlay (clickable = false, focusable = false).
 */
class FocusReticleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class FocusReticleState {
        IDLE,
        SEEKING,
        FOCUSED,
        LOCKED
    }

    private val density = resources.displayMetrics.density
    private val viewSizePx = (VIEW_SIZE_DP * density).roundToInt()
    private val boxSizePx = BOX_SIZE_DP * density
    private val tickLenPx = TICK_LEN_DP * density
    private val maxBlurPx = MAX_BLUR_DP * density
    private val amberColor = Color.parseColor("#FF9F0A")

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.75f * density
        color = amberColor
    }

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.75f * density
        color = amberColor
    }

    private var state: FocusReticleState = FocusReticleState.IDLE
    private var pendingLock: Boolean = false
    private var waitingForAfLock: Boolean = false
    private var currentBlurPx: Float = 0f
    private var blurAnimator: ValueAnimator? = null

    private val safetyTimeoutRunnable = Runnable {
        if (!waitingForAfLock) return@Runnable
        waitingForAfLock = false
        val targetLock = pendingLock
        animateSnapToSharp(
            playHaptic = false,
            onSettled = {
                if (targetLock) {
                    state = FocusReticleState.LOCKED
                    animate().alpha(LOCKED_ALPHA).setDuration(250L).start()
                } else {
                    state = FocusReticleState.IDLE
                    animate()
                        .alpha(0f)
                        .setDuration(250L)
                        .withEndAction { visibility = GONE }
                        .start()
                }
            }
        )
    }

    private val dimRunnable = Runnable {
        if (state == FocusReticleState.FOCUSED) {
            animate().alpha(DIM_ALPHA).setDuration(250L).start()
        }
    }

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(viewSizePx, widthMeasureSpec),
            resolveSize(viewSizePx, heightMeasureSpec)
        )
    }

    /** Convenience alias for standard unlocked tap-to-focus. */
    fun showAt(x: Float, y: Float) {
        showSeekingAt(x, y, locked = false)
    }

    /**
     * Positions the reticle centered at (x, y) in parent coordinates in the
     * blurred SEEKING state and arms the 1500ms safety timeout fallback.
     */
    fun showSeekingAt(x: Float, y: Float, locked: Boolean = false) {
        cancelPendingAnimations()
        state = FocusReticleState.SEEKING
        pendingLock = locked
        waitingForAfLock = true

        val halfView = viewSizePx / 2f
        this.x = x - halfView
        this.y = y - halfView
        pivotX = halfView
        pivotY = halfView
        scaleX = SEEK_SCALE
        scaleY = SEEK_SCALE
        alpha = 1f
        visibility = VISIBLE

        currentBlurPx = maxBlurPx
        applyBlur(currentBlurPx)
        invalidate()

        postDelayed(safetyTimeoutRunnable, SAFETY_TIMEOUT_MS)
    }

    /**
     * Consumes deduplicated Camera2 AF state transitions on the UI thread.
     */
    fun onAfStateChanged(isFocused: Boolean, isScanning: Boolean) {
        if (visibility != VISIBLE || state == FocusReticleState.IDLE) return
        if (isFocused && waitingForAfLock) {
            waitingForAfLock = false
            removeCallbacks(safetyTimeoutRunnable)
            val lock = pendingLock
            state = if (lock) FocusReticleState.LOCKED else FocusReticleState.FOCUSED
            animateSnapToSharp(
                playHaptic = true,
                onSettled = {
                    if (lock) {
                        playLockedDoublePulse()
                    } else {
                        postDelayed(dimRunnable, HOLD_BEFORE_DIM_MS)
                    }
                }
            )
        }
    }

    fun dismiss() {
        cancelPendingAnimations()
        currentBlurPx = 0f
        setRenderEffect(null)
        waitingForAfLock = false
        pendingLock = false
        state = FocusReticleState.IDLE
        visibility = GONE
    }

    override fun onDetachedFromWindow() {
        dismiss()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (alpha <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val half = boxSizePx / 2f
        val left = cx - half
        val top = cy - half
        val right = cx + half
        val bottom = cy + half
        canvas.drawRect(left, top, right, bottom, strokePaint)
        canvas.drawLine(cx, top, cx, top + tickLenPx, tickPaint)
        canvas.drawLine(cx, bottom, cx, bottom - tickLenPx, tickPaint)
        canvas.drawLine(left, cy, left + tickLenPx, cy, tickPaint)
        canvas.drawLine(right, cy, right - tickLenPx, cy, tickPaint)
    }

    private fun animateSnapToSharp(playHaptic: Boolean, onSettled: () -> Unit) {
        blurAnimator?.cancel()
        val startBlur = currentBlurPx
        val startScale = scaleX
        var cancelled = false
        blurAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = SNAP_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val frac = anim.animatedValue as Float
                val radius = startBlur * frac
                currentBlurPx = radius
                applyBlur(radius)
                val s = 1f + (startScale - 1f) * frac
                scaleX = s
                scaleY = s
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    currentBlurPx = 0f
                    setRenderEffect(null)
                    scaleX = 1f
                    scaleY = 1f
                    if (playHaptic) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    onSettled()
                }
            })
            start()
        }
    }

    private fun playLockedDoublePulse() {
        animate().scaleX(SEEK_SCALE).scaleY(SEEK_SCALE).setDuration(90L)
            .withEndAction {
                animate().scaleX(1f).scaleY(1f).setDuration(90L)
                    .withEndAction {
                        animate().scaleX(SEEK_SCALE).scaleY(SEEK_SCALE).setDuration(90L)
                            .withEndAction {
                                animate().scaleX(1f).scaleY(1f).setDuration(90L)
                                    .withEndAction {
                                        animate()
                                            .alpha(LOCKED_ALPHA)
                                            .setStartDelay(1200L)
                                            .setDuration(250L)
                                            .start()
                                    }
                                    .start()
                            }
                            .start()
                    }
                    .start()
            }
            .start()
    }

    private fun applyBlur(radiusPx: Float) {
        if (radiusPx > 0.5f) {
            setRenderEffect(
                RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
            )
        } else {
            setRenderEffect(null)
        }
    }

    private fun cancelPendingAnimations() {
        blurAnimator?.cancel()
        blurAnimator = null
        animate().cancel()
        removeCallbacks(safetyTimeoutRunnable)
        removeCallbacks(dimRunnable)
    }

    companion object {
        const val VIEW_SIZE_DP = 88f
        const val PADDING_DP = 16f
        const val BOX_SIZE_DP = 56f
        const val TICK_LEN_DP = 5f
        const val MAX_BLUR_DP = 7f
        const val SEEK_SCALE = 1.12f
        const val SNAP_DURATION_MS = 140L
        const val SAFETY_TIMEOUT_MS = 1500L
        const val HOLD_BEFORE_DIM_MS = 1500L
        const val DIM_ALPHA = 0.30f
        const val LOCKED_ALPHA = 0.45f
    }
}
