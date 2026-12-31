package dev.droidcue.app.agent

import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import kotlin.math.roundToInt

/**
 * Pure policy for coordinate taps on canvas/game screens.
 *
 * Canvas pages expose no usable semantics (empty tree, only a full-screen container, or unlabeled
 * non-operable nodes). They use the 1280px grid screenshot; pre-dispatch refinement is deferred
 * to [CanvasFeedbackRefinePolicy] (post-tap visual change -> one crop refine/retry) unless the
 * rollback switch enables the old pre-dispatch pass, where a NotFound refinement must never fall
 * back to blindly tapping the coarse point. Semantic pages keep the fast 768px screenshot and may
 * skip refinement when the coarse point already lands on a small, non-scrollable actionable/labeled leaf.
 */
object CanvasTapPolicy {
    const val FAST_SCREENSHOT_MAX_SIDE = 768
    const val CANVAS_SCREENSHOT_MAX_SIDE = 1280

    /**
     * Reserved request marker meaning "choose 1280 on canvas-like pages and 768 on semantic pages
     * after the tree has been read". Never passed to the bitmap scaler as-is.
     */
    const val ADAPTIVE_SCREENSHOT_MAX_SIDE = -1

    private const val SEMANTIC_OPERABLE_MAX_AREA_RATIO = 0.10
    private const val SKIP_REFINE_MAX_AREA_RATIO = 0.15
    /** A node covering at least this much of the screen is a full-screen canvas root container. */
    private const val CANVAS_CONTAINER_MIN_AREA_RATIO = 0.60
    /** Below this many labeled nodes, a full-screen canvas container stays canvas-like (HUD/ad labels). */
    private const val SPARSE_CANVAS_LABEL_THRESHOLD = 3

    fun isCanvasLike(snapshot: UiSnapshot): Boolean =
        isCanvasLike(snapshot.elements, snapshot.width, snapshot.height)

    /**
     * Classification rules:
     * - synthetic OCR observations are not accessibility semantics and are ignored;
     * - any scrollable node or small operable node (clickable/longClickable/checkable/editable/
     *   scrollable within [SEMANTIC_OPERABLE_MAX_AREA_RATIO] of the screen) is strong semantics;
     * - otherwise a full-screen root container with only a few labeled nodes (HUD numbers,
     *   ad-SDK "广告", a single text) stays canvas-like; a page without such a container and with
     *   labels, or with 3+ labeled nodes, is semantic.
     */
    fun isCanvasLike(elements: List<ScreenElement>, screenWidth: Int, screenHeight: Int): Boolean {
        val tree = elements.filter { it.source != "ocr" }
        if (tree.isEmpty()) return true
        val screenArea = if (screenWidth > 0 && screenHeight > 0) {
            screenWidth.toDouble() * screenHeight.toDouble()
        } else {
            0.0
        }
        fun areaOf(element: ScreenElement): Double? {
            val bounds = element.bounds ?: return null
            return boundsArea(bounds.left, bounds.top, bounds.right, bounds.bottom)?.toDouble()
        }
        if (tree.any { it.scrollable }) return false
        val hasSmallOperable = tree.any { element ->
            val area = areaOf(element) ?: return@any false
            val operable = element.clickable || element.longClickable ||
                element.checkable || element.editable
            operable && screenArea > 0.0 &&
                area <= screenArea * SEMANTIC_OPERABLE_MAX_AREA_RATIO
        }
        if (hasSmallOperable) return false
        val labeledCount = tree.count { it.label.isNotBlank() }
        if (labeledCount == 0) return true
        val hasFullScreenContainer = screenArea > 0.0 && tree.any { element ->
            val area = areaOf(element) ?: return@any false
            area >= screenArea * CANVAS_CONTAINER_MIN_AREA_RATIO
        }
        if (hasFullScreenContainer && labeledCount < SPARSE_CANVAS_LABEL_THRESHOLD) return true
        return false
    }

    /**
     * Pre-dispatch skip rule. Canvas-like pages skip the mandatory pre-dispatch crop refine by
     * default and defer it to the post-tap feedback path
     * ([CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap]); pass
     * `canvasDeferRefineEnabled = false` (or enable the rollback pre-dispatch switch) to keep the
     * old forced crop pass. Semantic pages use the small-leaf heuristic below.
     */
    fun shouldSkipCoordinateRefine(
        snapshot: UiSnapshot,
        xNorm: Double,
        yNorm: Double,
        canvasDeferRefineEnabled: Boolean =
            CanvasFeedbackRefinePolicy.shouldDeferPreDispatchCanvasRefine(canvasLike = true),
    ): Boolean {
        if (isCanvasLike(snapshot)) return canvasDeferRefineEnabled
        val width = snapshot.width
        val height = snapshot.height
        if (width <= 0 || height <= 0) return false
        if (!xNorm.isFinite() || !yNorm.isFinite()) return false
        if (xNorm !in 0.0..1000.0 || yNorm !in 0.0..1000.0) return false
        val screenArea = width.toDouble() * height.toDouble()
        val px = (xNorm / 1000.0 * width).toFloat()
        val py = (yNorm / 1000.0 * height).toFloat()
        return snapshot.elements.any { element ->
            val bounds = element.bounds ?: return@any false
            if (px < bounds.left || px > bounds.right || py < bounds.top || py > bounds.bottom) {
                return@any false
            }
            val area = boundsArea(bounds.left, bounds.top, bounds.right, bounds.bottom)
                ?: return@any false
            if (area.toDouble() > screenArea * SKIP_REFINE_MAX_AREA_RATIO) return@any false
            if (element.scrollable) return@any false
            val operable = element.clickable || element.longClickable ||
                element.checkable || element.editable
            operable || element.label.isNotBlank()
        }
    }

    fun resolveScreenshotMaxSide(
        requestedMaxSide: Int,
        elements: List<ScreenElement>,
        screenWidth: Int,
        screenHeight: Int,
    ): Int {
        if (requestedMaxSide != ADAPTIVE_SCREENSHOT_MAX_SIDE) return requestedMaxSide
        return if (isCanvasLike(elements, screenWidth, screenHeight)) {
            CANVAS_SCREENSHOT_MAX_SIDE
        } else {
            FAST_SCREENSHOT_MAX_SIDE
        }
    }

    /** Compact, pixel-free diagnostic fields for tap normalization/log correlation. */
    fun tapMapDiagnostics(snapshot: UiSnapshot, xNorm: Double, yNorm: Double): String {
        val px = if (snapshot.width > 0 && xNorm.isFinite()) {
            (xNorm / 1000.0 * snapshot.width).roundToInt()
        } else {
            -1
        }
        val py = if (snapshot.height > 0 && yNorm.isFinite()) {
            (yNorm / 1000.0 * snapshot.height).roundToInt()
        } else {
            -1
        }
        return "x=$xNorm y=$yNorm px=$px,$py snap=${snapshot.width}x${snapshot.height} " +
            "shot=${snapshot.screenshotWidth}x${snapshot.screenshotHeight} " +
            "canvas=${isCanvasLike(snapshot)}"
    }

    private fun boundsArea(left: Int, top: Int, right: Int, bottom: Int): Long? {
        if (right <= left || bottom <= top) return null
        return (right - left).toLong() * (bottom - top).toLong()
    }
}

/** Pure geometry for the magnified crop used by vision coordinate refinement. */
data class RefineCropGeometry(
    val left: Int,
    val top: Int,
    val cropWidth: Int,
    val cropHeight: Int,
)

object RefineCropPolicy {
    const val TARGET_LONG_SIDE = 1024
    private const val CROP_RATIO = 0.34f
    private const val MIN_CROP_SIDE = 64
    private const val MAX_SCALE = 4f
    private const val MARKER_RADIUS_RATIO = 0.016f
    private const val MARKER_RADIUS_MIN = 10f
    private const val MARKER_RADIUS_MAX = 18f

    fun geometry(
        fullWidth: Int,
        fullHeight: Int,
        coarseX: Double,
        coarseY: Double,
    ): RefineCropGeometry? {
        if (fullWidth <= 0 || fullHeight <= 0) return null
        if (!coarseX.isFinite() || !coarseY.isFinite()) return null
        val px = (coarseX / 1000.0 * fullWidth).toFloat().coerceIn(0f, (fullWidth - 1).toFloat())
        val py = (coarseY / 1000.0 * fullHeight).toFloat().coerceIn(0f, (fullHeight - 1).toFloat())
        val cropW = maxOf(MIN_CROP_SIDE, (fullWidth * CROP_RATIO).toInt()).coerceAtMost(fullWidth)
        val cropH = maxOf(MIN_CROP_SIDE, (fullHeight * CROP_RATIO).toInt()).coerceAtMost(fullHeight)
        val left = (px - cropW / 2f).roundToInt().coerceIn(0, maxOf(0, fullWidth - cropW))
        val top = (py - cropH / 2f).roundToInt().coerceIn(0, maxOf(0, fullHeight - cropH))
        return RefineCropGeometry(left, top, cropW, cropH)
    }

    fun outputSize(cropWidth: Int, cropHeight: Int): Pair<Int, Int> {
        if (cropWidth <= 0 || cropHeight <= 0) return 0 to 0
        val scale = (TARGET_LONG_SIDE.toFloat() / maxOf(cropWidth, cropHeight)).coerceIn(1f, MAX_SCALE)
        val outW = (cropWidth * scale).roundToInt().coerceAtLeast(1)
        val outH = (cropHeight * scale).roundToInt().coerceAtLeast(1)
        return outW to outH
    }

    /**
     * Crosshair position in the scaled crop bitmap for the coarse full-screen normalized point.
     * Clamped to the output bitmap bounds so edge/corner targets still leave a visible marker.
     */
    fun crosshairPoint(
        coarseX: Double,
        coarseY: Double,
        fullWidth: Int,
        fullHeight: Int,
        geometry: RefineCropGeometry,
        outWidth: Int,
        outHeight: Int,
    ): Pair<Float, Float>? {
        if (fullWidth <= 0 || fullHeight <= 0) return null
        if (!coarseX.isFinite() || !coarseY.isFinite()) return null
        if (geometry.cropWidth <= 0 || geometry.cropHeight <= 0 || outWidth <= 0 || outHeight <= 0) {
            return null
        }
        val fullPx = (coarseX / 1000.0 * fullWidth).toFloat()
        val fullPy = (coarseY / 1000.0 * fullHeight).toFloat()
        val localX = (fullPx - geometry.left) / geometry.cropWidth * outWidth
        val localY = (fullPy - geometry.top) / geometry.cropHeight * outHeight
        return localX.coerceIn(0f, (outWidth - 1).toFloat()) to
            localY.coerceIn(0f, (outHeight - 1).toFloat())
    }

    /** Ring radius: ~20-36px diameter on a 1024px-long crop, including small portrait crops. */
    fun markerRadius(outWidth: Int, outHeight: Int): Float =
        (minOf(outWidth, outHeight) * MARKER_RADIUS_RATIO).coerceIn(
            MARKER_RADIUS_MIN,
            MARKER_RADIUS_MAX,
        )
}

sealed interface MainLoopRefineDecision {
    data class UseRefined(val x: Double, val y: Double) : MainLoopRefineDecision
    data class KeepCoarse(val reason: String) : MainLoopRefineDecision
    data class Fail(val message: String) : MainLoopRefineDecision
}

/**
 * Main-loop refinement outcome policy:
 * - canvas + explicit NotFound -> fail the step without tapping the coarse point;
 * - semantic NotFound / canvas or semantic Timeout or image/IO Failed -> keep coarse tolerance
 *   (documented main-loop choice; direct vision resolution keeps its stricter H10 abort).
 */
object MainLoopTapRefinePolicy {
    fun decide(
        canvasLike: Boolean,
        result: VisionRefineResult,
        coarseX: Double,
        coarseY: Double,
    ): MainLoopRefineDecision = when (result) {
        is VisionRefineResult.Success -> MainLoopRefineDecision.UseRefined(result.x, result.y)
        is VisionRefineResult.NotFound -> if (canvasLike) {
            MainLoopRefineDecision.Fail("视觉精修未找到目标，未点击")
        } else {
            MainLoopRefineDecision.KeepCoarse("not_found")
        }
        VisionRefineResult.Timeout -> MainLoopRefineDecision.KeepCoarse("timeout")
        is VisionRefineResult.Failed -> MainLoopRefineDecision.KeepCoarse("failed")
    }
}
