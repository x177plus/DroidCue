package dev.droidcue.app.service

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * Progress stroke that runs around the full contour of the overlay pill, including all rounded
 * corners. The path starts at the left-middle, goes down the bottom-left arc, along the bottom
 * edge, up the right side, across the top, and back to the left-middle.
 *
 * - None: hidden
 * - Indeterminate: a short comet segment orbits the whole outline while work is happening
 * - Determinate: fills from the left-middle along the bottom first, per the known plan step count
 *
 * Animates only while indeterminate and attached, so an idle live overlay costs no frames.
 */
internal class OverlayProgressView(context: Context) : View(context) {
    private val strokeWidth = 3f * resources.displayMetrics.density
    private val haloWidth = 5f * resources.displayMetrics.density
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55000000
        style = Paint.Style.STROKE
        strokeWidth = this@OverlayProgressView.haloWidth
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x40FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = this@OverlayProgressView.strokeWidth
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = OverlayTone.Executing.color
        style = Paint.Style.STROKE
        strokeWidth = this@OverlayProgressView.strokeWidth
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = this@OverlayProgressView.strokeWidth
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val trackPath = Path()
    private val segmentPath = Path()
    private val arcRect = RectF()
    private val pathMeasure = PathMeasure()
    private var phase = 0f
    private var animator: ValueAnimator? = null

    var progress: OverlayProgress = OverlayProgress.None
        set(value) {
            if (field == value) return
            field = value
            visibility = if (value is OverlayProgress.None) GONE else VISIBLE
            syncAnimator()
            invalidate()
        }

    var tone: OverlayTone = OverlayTone.Executing
        set(value) {
            if (field == value) return
            field = value
            fillPaint.color = value.color
            invalidate()
        }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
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
        // arc between steps looked like the animation had frozen.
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
        buildTrackPath(w, h)
        canvas.drawPath(trackPath, haloPaint)
        canvas.drawPath(trackPath, trackPaint)
        pathMeasure.setPath(trackPath, false)
        val length = pathMeasure.length
        if (length <= 0f) return
        when (val p = progress) {
            OverlayProgress.None -> Unit
            OverlayProgress.Indeterminate -> {
                val segment = length * 0.24f
                val start = (phase * length) % length
                val end = start + segment
                if (end <= length) {
                    drawSegment(canvas, start, end)
                } else {
                    drawSegment(canvas, start, length)
                    drawSegment(canvas, 0f, end - length)
                }
            }
            is OverlayProgress.Determinate -> {
                val fraction = if (p.total > 0) {
                    (p.current.toFloat() / p.total.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                if (fraction > 0f) drawSegment(canvas, 0f, length * fraction)
                // Moving glint along the full contour keeps the "marquee" alive while the
                // static filled segment shows determinate step progress.
                val glint = length * 0.16f
                val start = (phase * length) % length
                val end = start + glint
                if (end <= length) {
                    drawSegment(canvas, start, end, glintPaint)
                } else {
                    drawSegment(canvas, start, length, glintPaint)
                    drawSegment(canvas, 0f, end - length, glintPaint)
                }
            }
        }
    }

    private fun drawSegment(
        canvas: Canvas,
        start: Float,
        end: Float,
        paint: Paint = fillPaint,
    ) {
        segmentPath.reset()
        pathMeasure.getSegment(start, end, segmentPath, true)
        canvas.drawPath(segmentPath, paint)
    }

    /**
     * Inset the full pill by half the stroke width so the stroke sits fully inside the rounded
     * background. Corner centers stay at (h/2, h/2) and (w - h/2, h/2).
     */
    private fun buildTrackPath(w: Float, h: Float) {
        val inset = haloWidth / 2f
        val radius = (h / 2f - inset).coerceAtLeast(0f)
        val centerY = h / 2f
        val leftCenterX = h / 2f
        val rightCenterX = w - h / 2f
        val topY = inset
        val bottomY = h - inset
        val leftX = inset
        trackPath.reset()
        trackPath.moveTo(leftX, centerY)
        arcRect.set(leftCenterX - radius, centerY - radius, leftCenterX + radius, centerY + radius)
        trackPath.arcTo(arcRect, 180f, -90f, false)
        trackPath.lineTo(rightCenterX, bottomY)
        arcRect.set(rightCenterX - radius, centerY - radius, rightCenterX + radius, centerY + radius)
        trackPath.arcTo(arcRect, 90f, -90f, false)
        trackPath.arcTo(arcRect, 0f, -90f, false)
        trackPath.lineTo(leftCenterX, topY)
        arcRect.set(leftCenterX - radius, centerY - radius, leftCenterX + radius, centerY + radius)
        trackPath.arcTo(arcRect, 270f, -90f, false)
        trackPath.close()
    }
}
