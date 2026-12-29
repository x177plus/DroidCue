package dev.droidcue.app.service

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * Collapsed edge bar: a 3dp progress line drawn flush against the physical top edge of the screen.
 * Keeps the same state color and orbiting segment as the expanded pill, but blocks almost no screen.
 * When [progress] is None (idle live), only the dim track is drawn so the user knows live is still on.
 */
internal class OverlayEdgeProgressView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val strokeWidth = 3f * density
    private val haloWidth = 5f * density
    // Center the stroke at half its width so it touches y=0 instead of floating a few dp below.
    private val lineY = strokeWidth / 2f
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55000000
        style = Paint.Style.STROKE
        strokeWidth = this@OverlayEdgeProgressView.haloWidth
        strokeCap = Paint.Cap.ROUND
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = this@OverlayEdgeProgressView.strokeWidth
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = OverlayTone.Idle.color
        style = Paint.Style.STROKE
        strokeWidth = this@OverlayEdgeProgressView.strokeWidth
        strokeCap = Paint.Cap.ROUND
    }
    private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = this@OverlayEdgeProgressView.strokeWidth
        strokeCap = Paint.Cap.ROUND
    }
    private var phase = 0f
    private var animator: ValueAnimator? = null

    var progress: OverlayProgress = OverlayProgress.None
        set(value) {
            if (field == value) return
            field = value
            syncAnimator()
            invalidate()
        }

    var tone: OverlayTone = OverlayTone.Idle
        set(value) {
            if (field == value) return
            field = value
            fillPaint.color = value.color
            invalidate()
        }

    init {
        isClickable = true
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "DroidCue 状态条，点击展开"
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimator()
    }

    override fun onDetachedFromWindow() {
        stopAnimator()
        super.onDetachedFromWindow()
    }

    private fun syncAnimator() {
        // Keep the orbiting light running for determinate plan progress too: a static partial
        // line between steps looked like the animation had frozen.
        val needsMotion = progress is OverlayProgress.Indeterminate || progress is OverlayProgress.Determinate
        if (needsMotion && isAttachedToWindow) {
            if (animator == null) {
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1800L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        phase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            stopAnimator()
        }
    }

    private fun stopAnimator() {
        animator?.cancel()
        animator = null
        phase = 0f
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val inset = haloWidth / 2f
        val startX = inset
        val endX = w - inset
        if (endX <= startX) return
        val length = endX - startX
        canvas.drawLine(startX, lineY, endX, lineY, haloPaint)
        canvas.drawLine(startX, lineY, endX, lineY, trackPaint)
        when (val p = progress) {
            OverlayProgress.None -> Unit
            OverlayProgress.Indeterminate -> {
                val segment = length * 0.28f
                val start = startX + (phase * length) % length
                val end = start + segment
                if (end <= endX) {
                    canvas.drawLine(start, lineY, end, lineY, fillPaint)
                } else {
                    canvas.drawLine(start, lineY, endX, lineY, fillPaint)
                    canvas.drawLine(startX, lineY, startX + (end - endX), lineY, fillPaint)
                }
            }
            is OverlayProgress.Determinate -> {
                val fraction = if (p.total > 0) {
                    (p.current.toFloat() / p.total.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                if (fraction > 0f) {
                    canvas.drawLine(startX, lineY, startX + length * fraction, lineY, fillPaint)
                }
                // Moving glint keeps the marquee alive while the filled line shows step progress.
                val glint = length * 0.18f
                val start = startX + (phase * length) % length
                val end = start + glint
                if (end <= endX) {
                    canvas.drawLine(start, lineY, end, lineY, glintPaint)
                } else {
                    canvas.drawLine(start, lineY, endX, lineY, glintPaint)
                    canvas.drawLine(startX, lineY, startX + (end - endX), lineY, glintPaint)
                }
            }
        }
    }
}
