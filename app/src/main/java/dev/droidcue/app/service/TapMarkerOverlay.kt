package dev.droidcue.app.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Magic-wand visual click feedback:
 * - a short dark wand with a white outline and a small rounded wand head glides to the tap target
 *   (and glides from the previous click when clicks happen in quick succession);
 * - the wand head centre is the exact tap point; on arrival it gives a soft cyan radial glow and
 *   scattered starlight particles that spread out from the click point;
 * - all visual elements fade out after one second.
 *
 * The overlay window is sized to the effect's local bounding box instead of covering the full
 * screen. A full-screen transparent hardware layer has to be composited on every frame, which
 * caused the starlight burst to miss frames on 120 Hz panels.
 *
 * The window has FLAG_NOT_TOUCHABLE so it never intercepts the real gesture.
 */
internal class TapMarkerOverlay(private val context: Context) {
    private val density = context.resources.displayMetrics.density
    private val workerLock = Any()
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    // Everything below is owned by the marker worker thread.
    private var windowManager: WindowManager? = null
    private var markerView: TapMarkerView? = null
    private var animator: ValueAnimator? = null
    private var lastTapX: Float? = null
    private var lastTapY: Float? = null
    private var lastTapAt: Long = 0L

    /**
     * Runs the marker window and its animation on a dedicated display-priority thread so
     * accessibility work or Compose recomposition on the main thread cannot stall the starlight
     * burst.
     */
    fun show(x: Float, y: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        workerHandler()?.post { showOnWorker(x, y) }
    }

    private fun workerHandler(): Handler? {
        synchronized(workerLock) {
            workerHandler?.let { return it }
            val thread = HandlerThread("DroidCueTapMarker", Process.THREAD_PRIORITY_DISPLAY)
            thread.start()
            val handler = Handler(thread.looper)
            workerThread = thread
            workerHandler = handler
            return handler
        }
    }

    private fun showOnWorker(x: Float, y: Float) {
        val wm = windowManager ?: runCatching {
            context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        }.getOrNull()?.also { windowManager = it } ?: return
        val now = SystemClock.elapsedRealtime()
        val existing = markerView
        val desiredStart = when {
            existing != null -> existing.currentCursorX to existing.currentCursorY
            lastTapX != null && lastTapY != null && now - lastTapAt <= LAST_TAP_TTL_MS -> lastTapX!! to lastTapY!!
            else -> x to y
        }
        val (screenW, screenH) = screenSize(wm)
        val marginPx = EFFECT_MARGIN_DP * density
        var startX = desiredStart.first
        var startY = desiredStart.second
        var bounds = computeWindowBounds(startX, startY, x, y, marginPx, screenW, screenH)
        // Very long glides would need a large transparent window again; pop in at the target
        // instead so the effect window stays cheap to composite.
        val maxWindowArea = screenW.toLong() * screenH.toLong() * MAX_WINDOW_AREA_PERCENT / 100L
        if (bounds.width().toLong() * bounds.height().toLong() > maxWindowArea) {
            startX = x
            startY = y
            bounds = computeWindowBounds(x, y, x, y, marginPx, screenW, screenH)
        }
        var view = existing
        if (view == null) {
            val created = TapMarkerView(context)
            val lp = WindowManager.LayoutParams(
                bounds.width(),
                bounds.height(),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                this.x = bounds.left
                this.y = bounds.top
            }
            val added = runCatching { wm.addView(created, lp) }.isSuccess
            if (!added) return
            markerView = created
            view = created
        } else {
            val lp = view.layoutParams as? WindowManager.LayoutParams
            if (lp != null && (lp.x != bounds.left || lp.y != bounds.top ||
                    lp.width != bounds.width() || lp.height != bounds.height())) {
                lp.x = bounds.left
                lp.y = bounds.top
                lp.width = bounds.width()
                lp.height = bounds.height()
                runCatching { wm.updateViewLayout(view, lp) }
            }
        }
        view.windowOffsetX = bounds.left.toFloat()
        view.windowOffsetY = bounds.top.toFloat()
        val old = animator
        animator = null
        old?.cancel()
        view.startX = startX
        view.startY = startY
        view.targetX = x
        view.targetY = y
        view.currentCursorX = startX
        view.currentCursorY = startY
        view.progress = 0f
        lastTapX = x
        lastTapY = y
        lastTapAt = now
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                if (animator !== va) return@addUpdateListener
                markerView?.progress = (va.animatedValue as Float)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator !== animation) return
                    animator = null
                    removeView()
                }
            })
        }
        animator = anim
        anim.start()
    }

    fun release() {
        val handler: Handler?
        val thread: HandlerThread?
        synchronized(workerLock) {
            handler = workerHandler
            thread = workerThread
            workerHandler = null
            workerThread = null
        }
        if (handler != null) {
            handler.post {
                releaseOnWorker()
                thread?.quitSafely()
            }
        } else {
            thread?.quitSafely()
        }
    }

    private fun releaseOnWorker() {
        val old = animator
        animator = null
        old?.cancel()
        removeView()
        windowManager = null
        lastTapX = null
        lastTapY = null
        lastTapAt = 0L
    }

    private fun removeView() {
        val view = markerView ?: return
        markerView = null
        runCatching { windowManager?.removeView(view) }
    }

    private fun computeWindowBounds(
        startX: Float,
        startY: Float,
        targetX: Float,
        targetY: Float,
        marginPx: Float,
        screenW: Int,
        screenH: Int,
    ): Rect {
        val left = floor(minOf(startX, targetX) - marginPx).toInt().coerceIn(0, (screenW - 1).coerceAtLeast(0))
        val top = floor(minOf(startY, targetY) - marginPx).toInt().coerceIn(0, (screenH - 1).coerceAtLeast(0))
        val right = ceil(maxOf(startX, targetX) + marginPx).toInt().coerceIn(left + 1, screenW.coerceAtLeast(left + 1))
        val bottom = ceil(maxOf(startY, targetY) + marginPx).toInt().coerceIn(top + 1, screenH.coerceAtLeast(top + 1))
        return Rect(left, top, right, bottom)
    }

    private fun screenSize(wm: WindowManager): Pair<Int, Int> {
        return runCatching {
            val display = (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(Display.DEFAULT_DISPLAY)
            val real = Point()
            if (display != null) {
                @Suppress("DEPRECATION")
                display.getRealSize(real)
                if (real.x > 0 && real.y > 0) return@runCatching real.x to real.y
            }
            val max = wm.maximumWindowMetrics.bounds
            if (max.width() > 0 && max.height() > 0) {
                max.width() to max.height()
            } else {
                val dm = context.resources.displayMetrics
                dm.widthPixels to dm.heightPixels
            }
        }.getOrElse {
            val dm = context.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private class TapMarkerView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val glowStartRadius = 5f * density
        private val glowEndRadius = 22f * density
        private val wandStart = 3.8f * density
        private val wandEnd = 17.2f * density
        private val headOuterRadius = 4.4f * density
        private val headFillRadius = 2.7f * density
        private val headCoreRadius = 1.25f * density

        private data class BurstSpec(
            val angleDeg: Float,
            val distanceDp: Float,
            val sizeDp: Float,
            val delay: Float,
        ) {
            val unitX: Float = cos(angleDeg * PI.toFloat() / 180f)
            val unitY: Float = sin(angleDeg * PI.toFloat() / 180f)
        }

        private val burstSpecs = listOf(
            BurstSpec(-160f, 16f, 1.8f, 0.00f),
            BurstSpec(-125f, 23f, 1.4f, 0.05f),
            BurstSpec(-95f, 18f, 2.0f, 0.02f),
            BurstSpec(-60f, 26f, 1.5f, 0.10f),
            BurstSpec(-25f, 17f, 1.7f, 0.06f),
            BurstSpec(15f, 25f, 1.3f, 0.13f),
            BurstSpec(50f, 19f, 1.9f, 0.04f),
            BurstSpec(85f, 28f, 1.4f, 0.16f),
            BurstSpec(120f, 20f, 1.8f, 0.09f),
            BurstSpec(155f, 24f, 1.5f, 0.12f),
            BurstSpec(-10f, 32f, 1.1f, 0.20f),
            BurstSpec(190f, 29f, 1.2f, 0.18f),
        )

        // Built once at max radius and scaled per frame: allocating a new RadialGradient
        // every frame caused visible GC jank during the burst animation.
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = RadialGradient(
                0f,
                0f,
                glowEndRadius,
                intArrayOf(
                    Color.argb(255, 255, 255, 255),
                    Color.argb(225, 80, 242, 255),
                    Color.argb(125, 0, 229, 255),
                    Color.argb(40, 0, 229, 255),
                    Color.argb(0, 0, 229, 255),
                ),
                floatArrayOf(0f, 0.25f, 0.58f, 0.84f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        private val wandOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.2f * density
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }
        private val wandFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
            strokeCap = Paint.Cap.ROUND
            color = 0xFF10141A.toInt()
        }
        private val wandGlintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.95f * density
            strokeCap = Paint.Cap.ROUND
            color = 0xFF9CF8FF.toInt()
        }
        private val headOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val headFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFF4CEBFF.toInt()
        }
        private val headCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val particleHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFF66F5FF.toInt()
        }
        private val particleCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        var windowOffsetX: Float = 0f
        var windowOffsetY: Float = 0f
        var startX: Float = 0f
        var startY: Float = 0f
        var targetX: Float = 0f
        var targetY: Float = 0f
        var currentCursorX: Float = 0f
        var currentCursorY: Float = 0f
        var progress: Float = 0f
            set(value) {
                field = value.coerceIn(0f, 1f)
                invalidate()
            }

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onDraw(canvas: Canvas) {
            canvas.save()
            // View coordinates start at the small window's top-left; drawing uses screen pixels.
            canvas.translate(-windowOffsetX, -windowOffsetY)
            val p = progress.coerceIn(0f, 1f)
            val moveT = (p / MOVE_END).coerceIn(0f, 1f)
            val m = 1f - moveT
            val moveEase = 1f - m * m * m
            val cx = startX + (targetX - startX) * moveEase
            val cy = startY + (targetY - startY) * moveEase
            currentCursorX = cx
            currentCursorY = cy

            // Soft click glow centered on the exact tap coordinate.
            if (p >= GLOW_START) {
                val glowT = ((p - GLOW_START) / (1f - GLOW_START)).coerceIn(0f, 1f)
                val fade = ((1f - glowT) / 0.65f).coerceIn(0f, 1f)
                val ease = 1f - (1f - glowT) * (1f - glowT)
                val radius = glowStartRadius + (glowEndRadius - glowStartRadius) * ease
                glowPaint.alpha = (fade * 255f).toInt().coerceIn(0, 255)
                val scale = radius / glowEndRadius
                canvas.save()
                canvas.translate(targetX, targetY)
                canvas.scale(scale, scale)
                canvas.drawCircle(0f, 0f, glowEndRadius, glowPaint)
                canvas.restore()
            }

            // Starlight particles burst outward from the click point when the wand arrives.
            if (p >= MOVE_END) {
                val effectT = ((p - MOVE_END) / (1f - MOVE_END)).coerceIn(0f, 1f)
                for (spec in burstSpecs) {
                    if (effectT < spec.delay) continue
                    val localT = ((effectT - spec.delay) / (1f - spec.delay)).coerceIn(0f, 1f)
                    val fadeIn = (localT / 0.10f).coerceIn(0f, 1f)
                    val fadeOut = ((1f - localT) / 0.68f).coerceIn(0f, 1f)
                    val alpha = fadeIn * fadeOut
                    if (alpha <= 0.01f) continue
                    val ease = 1f - (1f - localT) * (1f - localT)
                    val distance = (2f * density) + (spec.distanceDp * density - 2f * density) * ease
                    val sx = targetX + spec.unitX * distance
                    val sy = targetY + spec.unitY * distance
                    val size = spec.sizeDp * density * (1f - 0.32f * localT)
                    particleHaloPaint.alpha = (alpha * 105f).toInt().coerceIn(0, 255)
                    particleCorePaint.alpha = (alpha * 250f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(sx, sy, size * 2.6f, particleHaloPaint)
                    canvas.drawCircle(sx, sy, size, particleCorePaint)
                }
            }

            // Photoshop-style magic wand: a short handle with a rounded light bead as its head.
            // The head centre is exactly at the tap coordinate so precision is unchanged.
            val cursorAlpha = if (p > CURSOR_FADE_START) {
                ((1f - p) / (1f - CURSOR_FADE_START)).coerceIn(0f, 1f)
            } else {
                1f
            }
            if (cursorAlpha > 0.01f) {
                val alpha = (cursorAlpha * 255f).toInt().coerceIn(0, 255)
                wandOutlinePaint.alpha = alpha
                wandFillPaint.alpha = alpha
                wandGlintPaint.alpha = (cursorAlpha * 225f).toInt().coerceIn(0, 255)
                headOuterPaint.alpha = alpha
                headFillPaint.alpha = alpha
                headCorePaint.alpha = alpha

                val arrival = ((p - MOVE_END) / (ARRIVAL_END - MOVE_END)).coerceIn(0f, 1f)
                val headScale = 1f + 0.18f * sin(arrival * PI).toFloat()

                canvas.save()
                canvas.translate(cx, cy)

                // Short wand handle extends down-left so it does not cover the target.
                canvas.drawLine(
                    -wandStart, wandStart,
                    -wandEnd, wandEnd,
                    wandOutlinePaint,
                )
                canvas.drawLine(
                    -wandStart, wandStart,
                    -wandEnd, wandEnd,
                    wandFillPaint,
                )
                canvas.drawLine(
                    -9.4f * density, 9.4f * density,
                    -11.8f * density, 11.8f * density,
                    wandGlintPaint,
                )

                // Rounded wand head at the click point; pulse once on arrival.
                canvas.save()
                canvas.scale(headScale, headScale)
                canvas.drawCircle(0f, 0f, headOuterRadius, headOuterPaint)
                canvas.drawCircle(0f, 0f, headFillRadius, headFillPaint)
                canvas.drawCircle(0f, 0f, headCoreRadius, headCorePaint)
                canvas.restore()
                canvas.restore()
            }
            canvas.restore()
        }
    }

    private companion object {
        const val DURATION_MS = 1000L
        const val LAST_TAP_TTL_MS = 5000L
        const val MOVE_END = 0.20f
        const val GLOW_START = 0.20f
        const val ARRIVAL_END = 0.38f
        const val CURSOR_FADE_START = 0.78f

        /** Covers the 22dp glow, 32dp particles and 17dp wand handle with a little safety. */
        const val EFFECT_MARGIN_DP = 42f

        /** Long glides are dropped rather than enlarging the overlay window across most of the screen. */
        const val MAX_WINDOW_AREA_PERCENT = 28L
    }
}
