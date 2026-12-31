package dev.droidcue.app.agent

import kotlin.math.hypot

sealed interface CanvasFeedbackDecision {
    data class Retry(val x: Double, val y: Double, val shift: Double) : CanvasFeedbackDecision
    data class KeepFirst(val reason: String) : CanvasFeedbackDecision
}

/**
 * Feedback-driven canvas coordinate refinement policy.
 *
 * Normal canvas coordinate taps use one full-screen 1280px screenshot with a coordinate grid and
 * are dispatched directly (no mandatory pre-dispatch crop refine). Only when the post-action
 * readback confirms no significant canvas visual change (not animated/ambiguous) and the target is
 * an unambiguous close icon / visual icon target does the engine run one magnified crop refine
 * around the clicked point and retry the same geometric target at most once when the refined point
 * moved by at least the target-specific threshold (0-1000 scale).
 */
object CanvasFeedbackRefinePolicy {
    const val CANVAS_FEEDBACK_REFINE_ENABLED = true

    /**
     * Rollback switch: set true to restore the pre-P1 mandatory pre-dispatch crop refine on
     * canvas coordinate taps (two model calls on a normal hit).
     */
    const val CANVAS_PRE_DISPATCH_REFINE_ENABLED = false

    const val REFINE_RETRY_MIN_SHIFT = 8.0
    const val REFINE_RETRY_MIN_SHIFT_LARGE_TARGET = 12.0
    const val MAX_RETRIES_PER_ACTION = 1
    const val FEEDBACK_REFINE_TIMEOUT_MS = 4000L
    const val FEEDBACK_REFINE_MIN_BUDGET_MS = 1200L
    const val RETRY_MIN_REMAINING_BUDGET_MS = 500L

    const val MISS_NOTE = "画面未变化，可能未命中"
    const val MISS_SUFFIX = "（$MISS_NOTE）"
    const val ANIMATED_UNCERTAIN_NOTE = "画面持续变化，无法确认点击是否生效"
    const val RETRY_POSTCHECK_NOTE = "首次点击画面未变化，已按反馈精修重试"

    fun shouldDeferPreDispatchCanvasRefine(
        canvasLike: Boolean,
        feedbackEnabled: Boolean = CANVAS_FEEDBACK_REFINE_ENABLED,
        preDispatchRefineEnabled: Boolean = CANVAS_PRE_DISPATCH_REFINE_ENABLED,
    ): Boolean = canvasLike && feedbackEnabled && !preDispatchRefineEnabled

    /**
     * Generic deictic/positional references ("这个/那个/旁边/附近/第N个") carry no explicit
     * close/icon identity: an automatic second tap must never be derived from them.
     */
    private val GENERIC_VISUAL_REFERENCE = Regex(
        "这个|那个|旁边|附近|第[一二三四五六七八九十0-9]+个|这边|那边|这儿|那儿|这里|那里|周围",
    )

    /**
     * Explicit non-close visual cues (icon/arrow/shape/color/position) that are specific enough
     * to justify one feedback refinement; plain nouns ("图案") and text targets do not qualify.
     */
    private val EXPLICIT_VISUAL_TARGET = Regex(
        "图标|箭头|圆形|方形|红色|绿色|蓝色|黄色|白色|黑色|右上|左上|右下|左下|顶部|底部|左侧|右侧|左边|右边|上方|下方|角落|角上",
    )

    private fun isExplicitCloseTarget(text: String): Boolean =
        SingleCloseTaskPolicy.isCloseTargetEvidence(elementText = text, actionSummary = text)

    /**
     * Feedback retry is only allowed for an unambiguous close icon / explicit visual icon target
     * of the CURRENT step. The caller must pass the step's own target text (never the whole
     * multi-step instruction); generic references (`这个/那个/旁边/附近/第N个`) and blank targets
     * never trigger an automatic second tap, and animated/ambiguous frames never retry.
     */
    fun isRetryEligibleTarget(target: String): Boolean {
        val t = target.trim()
        if (t.isEmpty()) return false
        if (isExplicitCloseTarget(t)) return true
        if (GENERIC_VISUAL_REFERENCE.containsMatchIn(t)) return false
        return t.contains("图标") || EXPLICIT_VISUAL_TARGET.containsMatchIn(t)
    }

    /** Close icons/small icon lookups keep 8 units; larger visual targets need a bigger shift. */
    fun isCloseOrSmallTarget(target: String): Boolean {
        val t = target.trim()
        if (t.isEmpty()) return false
        return isExplicitCloseTarget(t) || t.contains("图标")
    }

    fun minRetryShift(target: String): Double =
        if (isCloseOrSmallTarget(target)) {
            REFINE_RETRY_MIN_SHIFT
        } else {
            REFINE_RETRY_MIN_SHIFT_LARGE_TARGET
        }

    fun shouldRefineAfterCanvasTap(
        canvasLike: Boolean,
        actionSucceeded: Boolean,
        readbackMissing: Boolean,
        coordinateTap: Boolean,
        canvasVisualChange: CanvasVisualChange?,
        retryEligibleTarget: Boolean,
        enabled: Boolean = CANVAS_FEEDBACK_REFINE_ENABLED,
    ): Boolean = enabled &&
        canvasLike &&
        actionSucceeded &&
        !readbackMissing &&
        coordinateTap &&
        canvasVisualChange == CanvasVisualChange.NOT_CHANGED &&
        retryEligibleTarget

    fun normalizedDistance(x1: Double, y1: Double, x2: Double, y2: Double): Double {
        if (!x1.isFinite() || !y1.isFinite() || !x2.isFinite() || !y2.isFinite()) {
            return Double.POSITIVE_INFINITY
        }
        return hypot(x2 - x1, y2 - y1)
    }

    fun decideAfterRefine(
        refine: VisionRefineResult?,
        originalX: Double,
        originalY: Double,
        retriesUsed: Int = 0,
        minShift: Double = REFINE_RETRY_MIN_SHIFT,
    ): CanvasFeedbackDecision {
        if (retriesUsed >= MAX_RETRIES_PER_ACTION) {
            return CanvasFeedbackDecision.KeepFirst("retry_limit")
        }
        return when (refine) {
            is VisionRefineResult.Success -> {
                if (!refine.x.isFinite() || !refine.y.isFinite() ||
                    refine.x !in 0.0..1000.0 || refine.y !in 0.0..1000.0
                ) {
                    CanvasFeedbackDecision.KeepFirst("invalid_refined")
                } else {
                    val shift = normalizedDistance(originalX, originalY, refine.x, refine.y)
                    if (shift >= minShift) {
                        CanvasFeedbackDecision.Retry(refine.x, refine.y, shift)
                    } else {
                        CanvasFeedbackDecision.KeepFirst("small_shift")
                    }
                }
            }
            is VisionRefineResult.NotFound -> CanvasFeedbackDecision.KeepFirst("not_found")
            VisionRefineResult.Timeout -> CanvasFeedbackDecision.KeepFirst("timeout")
            is VisionRefineResult.Failed -> CanvasFeedbackDecision.KeepFirst("failed")
            null -> CanvasFeedbackDecision.KeepFirst("refine_error")
        }
    }

    /**
     * Canvas pages already used the 1280px grid screenshot; a NotFound/failed vision lookup must
     * not pay for another 1536px re-capture. The skip only applies when the grid overlay was
     * actually applied to a full-resolution first image: a runtime grid fallback
     * (`gridApplied = false`) or a non-1280 first capture keeps the detail-resolution retry.
     */
    fun shouldRetryVisionAtDetailResolution(
        canvasLike: Boolean,
        gridOverlayEnabled: Boolean = CanvasGridPolicy.CANVAS_GRID_OVERLAY_ENABLED,
        gridApplied: Boolean? = null,
        requestedScreenshotMaxSide: Int? = null,
    ): Boolean {
        if (!canvasLike || !gridOverlayEnabled) return true
        val gridOk = gridApplied ?: true
        val sizeOk = requestedScreenshotMaxSide == null ||
            requestedScreenshotMaxSide >= CanvasTapPolicy.CANVAS_SCREENSHOT_MAX_SIDE
        return !(gridOk && sizeOk)
    }

    fun appendMissNote(text: String?): String {
        val base = text?.trim().orEmpty()
        if (base.contains(MISS_NOTE)) return base
        return if (base.isEmpty()) MISS_NOTE else "$base；$MISS_NOTE"
    }

    fun withMissSuffix(summary: String): String {
        if (summary.contains(MISS_NOTE)) return summary
        return "$summary$MISS_SUFFIX"
    }

    fun appendUncertainNote(text: String?): String {
        val base = text?.trim().orEmpty()
        if (base.contains(ANIMATED_UNCERTAIN_NOTE)) return base
        return if (base.isEmpty()) ANIMATED_UNCERTAIN_NOTE else "$base；$ANIMATED_UNCERTAIN_NOTE"
    }

    fun withUncertainSuffix(summary: String): String {
        if (summary.contains(ANIMATED_UNCERTAIN_NOTE)) return summary
        return "$summary（$ANIMATED_UNCERTAIN_NOTE）"
    }
}
