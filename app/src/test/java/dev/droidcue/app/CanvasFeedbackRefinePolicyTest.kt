package dev.droidcue.app

import dev.droidcue.app.agent.CanvasFeedbackDecision
import dev.droidcue.app.agent.CanvasFeedbackRefinePolicy
import dev.droidcue.app.agent.CanvasVisualChange
import dev.droidcue.app.agent.VisionRefineResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasFeedbackRefinePolicyTest {
    @Test
    fun canvasDefaultsToDeferredFeedbackRefineWhileSemanticStaysPreDispatch() {
        assertTrue(CanvasFeedbackRefinePolicy.CANVAS_FEEDBACK_REFINE_ENABLED)
        assertFalse(CanvasFeedbackRefinePolicy.CANVAS_PRE_DISPATCH_REFINE_ENABLED)
        assertTrue(CanvasFeedbackRefinePolicy.shouldDeferPreDispatchCanvasRefine(canvasLike = true))
        assertFalse(CanvasFeedbackRefinePolicy.shouldDeferPreDispatchCanvasRefine(canvasLike = false))
        assertFalse(
            CanvasFeedbackRefinePolicy.shouldDeferPreDispatchCanvasRefine(
                canvasLike = true,
                feedbackEnabled = false,
            ),
        )
        assertFalse(
            CanvasFeedbackRefinePolicy.shouldDeferPreDispatchCanvasRefine(
                canvasLike = true,
                preDispatchRefineEnabled = true,
            ),
        )
    }

    @Test
    fun feedbackRefineTriggersOnlyForConfirmedUnchangedEligibleCanvasTap() {
        assertTrue(
            CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap(
                canvasLike = true,
                actionSucceeded = true,
                readbackMissing = false,
                coordinateTap = true,
                canvasVisualChange = CanvasVisualChange.NOT_CHANGED,
                retryEligibleTarget = true,
            ),
        )
        assertFalse(
            "changed canvas is a hit, no feedback refine",
            CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap(
                true, true, false, true, CanvasVisualChange.CHANGED, true,
            ),
        )
        assertFalse(
            "animated/ambiguous canvas must never refine or retry",
            CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap(
                true, true, false, true, CanvasVisualChange.ANIMATED_AMBIGUOUS, true,
            ),
        )
        assertFalse(
            "unknown change must not trigger refinement",
            CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap(
                true, true, false, true, null, true,
            ),
        )
        assertFalse(
            "arbitrary canvas coordinate taps without a close/visual target never retry",
            CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap(
                true, true, false, true, CanvasVisualChange.NOT_CHANGED, false,
            ),
        )
        assertFalse(
            "semantic page behavior stays unchanged",
            CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap(
                false, true, false, true, CanvasVisualChange.NOT_CHANGED, true,
            ),
        )
        assertFalse(
            "elementId tap must not use coordinate feedback path",
            CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap(
                true, true, false, false, CanvasVisualChange.NOT_CHANGED, true,
            ),
        )
        assertFalse(
            "failed action never retries",
            CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap(
                true, false, false, true, CanvasVisualChange.NOT_CHANGED, true,
            ),
        )
        assertFalse(
            "missing readback never retries",
            CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap(
                true, true, true, true, CanvasVisualChange.NOT_CHANGED, true,
            ),
        )
        assertFalse(
            CanvasFeedbackRefinePolicy.shouldRefineAfterCanvasTap(
                true, true, false, true, CanvasVisualChange.NOT_CHANGED, true,
                enabled = false,
            ),
        )
    }

    @Test
    fun retryEligibilityRequiresCloseOrVisualTarget() {
        assertTrue(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("关闭弹窗"))
        assertTrue(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("关闭"))
        assertTrue(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("关闭图标"))
        assertTrue(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("小图标"))
        assertTrue(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("×"))
        assertTrue(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("X"))
        assertTrue(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("点击右上角的叉"))
        assertTrue(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("点击「关闭」"))
        assertTrue(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("点击屏幕上的图标"))
        assertTrue(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("关闭按钮"))
        assertFalse(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("点击屏幕上的图案"))
        assertFalse(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("点击设置"))
        assertFalse(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("打开设置"))
        assertFalse(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("点击坐标 (800,100)"))
        assertFalse(CanvasFeedbackRefinePolicy.isRetryEligibleTarget("点击坐标 (800,100)「广告」"))
        assertFalse(CanvasFeedbackRefinePolicy.isRetryEligibleTarget(""))
        // Generic visual references never trigger an automatic second tap.
        listOf(
            "这个",
            "那个",
            "旁边",
            "附近",
            "第3个",
            "第2个图标",
            "这个图标",
            "那个按钮",
            "点击旁边",
        ).forEach { generic ->
            assertFalse("generic reference must not retry: $generic", CanvasFeedbackRefinePolicy.isRetryEligibleTarget(generic))
        }
        // Non-close words containing 叉/× must never become close retry targets.
        listOf("叉烧", "交叉", "×2", "3×5", "点击「叉烧」").forEach { nonClose ->
            assertFalse("non-close text must not retry: $nonClose", CanvasFeedbackRefinePolicy.isRetryEligibleTarget(nonClose))
        }
    }

    @Test
    fun minShiftIsSmallerForCloseOrSmallIconTargets() {
        assertEquals(
            CanvasFeedbackRefinePolicy.REFINE_RETRY_MIN_SHIFT,
            CanvasFeedbackRefinePolicy.minRetryShift("关闭弹窗"),
            0.0,
        )
        assertEquals(
            CanvasFeedbackRefinePolicy.REFINE_RETRY_MIN_SHIFT,
            CanvasFeedbackRefinePolicy.minRetryShift("关闭图标"),
            0.0,
        )
        assertEquals(
            CanvasFeedbackRefinePolicy.REFINE_RETRY_MIN_SHIFT,
            CanvasFeedbackRefinePolicy.minRetryShift("点击屏幕上的图标"),
            0.0,
        )
        assertEquals(
            CanvasFeedbackRefinePolicy.REFINE_RETRY_MIN_SHIFT,
            CanvasFeedbackRefinePolicy.minRetryShift("小图标"),
            0.0,
        )
        assertEquals(
            CanvasFeedbackRefinePolicy.REFINE_RETRY_MIN_SHIFT_LARGE_TARGET,
            CanvasFeedbackRefinePolicy.minRetryShift("点击屏幕中的红色区域"),
            0.0,
        )
        assertEquals(
            CanvasFeedbackRefinePolicy.REFINE_RETRY_MIN_SHIFT_LARGE_TARGET,
            CanvasFeedbackRefinePolicy.minRetryShift("点击坐标 (800,100)"),
            0.0,
        )
        val belowLarge = CanvasFeedbackRefinePolicy.decideAfterRefine(
            refine = VisionRefineResult.Success(110.0, 100.0),
            originalX = 100.0,
            originalY = 100.0,
            minShift = CanvasFeedbackRefinePolicy.REFINE_RETRY_MIN_SHIFT_LARGE_TARGET,
        )
        assertEquals(CanvasFeedbackDecision.KeepFirst("small_shift"), belowLarge)
        val atLarge = CanvasFeedbackRefinePolicy.decideAfterRefine(
            refine = VisionRefineResult.Success(112.0, 100.0),
            originalX = 100.0,
            originalY = 100.0,
            minShift = CanvasFeedbackRefinePolicy.REFINE_RETRY_MIN_SHIFT_LARGE_TARGET,
        )
        assertTrue(atLarge is CanvasFeedbackDecision.Retry)
    }

    @Test
    fun retryRequiresThresholdShiftAndAtMostOneRetry() {
        val boundary = CanvasFeedbackRefinePolicy.decideAfterRefine(
            refine = VisionRefineResult.Success(108.0, 100.0),
            originalX = 100.0,
            originalY = 100.0,
        )
        assertTrue("exactly 8 normalized units must retry: $boundary", boundary is CanvasFeedbackDecision.Retry)
        boundary as CanvasFeedbackDecision.Retry
        assertEquals(8.0, boundary.shift, 1e-9)
        assertEquals(108.0, boundary.x, 0.0)
        assertEquals(100.0, boundary.y, 0.0)

        val diagonal = CanvasFeedbackRefinePolicy.decideAfterRefine(
            refine = VisionRefineResult.Success(106.0, 106.0),
            originalX = 100.0,
            originalY = 100.0,
        )
        assertTrue("hypot(6,6) >= 8 retries", diagonal is CanvasFeedbackDecision.Retry)

        val small = CanvasFeedbackRefinePolicy.decideAfterRefine(
            refine = VisionRefineResult.Success(107.9, 100.0),
            originalX = 100.0,
            originalY = 100.0,
        )
        assertEquals(CanvasFeedbackDecision.KeepFirst("small_shift"), small)

        val retryLimit = CanvasFeedbackRefinePolicy.decideAfterRefine(
            refine = VisionRefineResult.Success(300.0, 300.0),
            originalX = 100.0,
            originalY = 100.0,
            retriesUsed = 1,
        )
        assertEquals(CanvasFeedbackDecision.KeepFirst("retry_limit"), retryLimit)

        assertEquals(
            CanvasFeedbackDecision.KeepFirst("not_found"),
            CanvasFeedbackRefinePolicy.decideAfterRefine(
                VisionRefineResult.NotFound("找不到"),
                100.0,
                100.0,
            ),
        )
        assertEquals(
            CanvasFeedbackDecision.KeepFirst("timeout"),
            CanvasFeedbackRefinePolicy.decideAfterRefine(VisionRefineResult.Timeout, 100.0, 100.0),
        )
        assertEquals(
            CanvasFeedbackDecision.KeepFirst("failed"),
            CanvasFeedbackRefinePolicy.decideAfterRefine(VisionRefineResult.Failed("x"), 100.0, 100.0),
        )
        assertEquals(
            CanvasFeedbackDecision.KeepFirst("refine_error"),
            CanvasFeedbackRefinePolicy.decideAfterRefine(null, 100.0, 100.0),
        )
        assertEquals(
            CanvasFeedbackDecision.KeepFirst("invalid_refined"),
            CanvasFeedbackRefinePolicy.decideAfterRefine(
                VisionRefineResult.Success(1001.0, 100.0),
                100.0,
                100.0,
            ),
        )
    }

    @Test
    fun detailResolutionRetryFollowsActualGridApplicationAndFirstImageSize() {
        assertFalse(CanvasFeedbackRefinePolicy.shouldRetryVisionAtDetailResolution(canvasLike = true))
        assertTrue(CanvasFeedbackRefinePolicy.shouldRetryVisionAtDetailResolution(canvasLike = false))
        assertTrue(
            CanvasFeedbackRefinePolicy.shouldRetryVisionAtDetailResolution(
                canvasLike = true,
                gridOverlayEnabled = false,
            ),
        )
        // Runtime grid fallback (decode/copy/encode failed) keeps the 1536 retry opportunity.
        assertTrue(
            CanvasFeedbackRefinePolicy.shouldRetryVisionAtDetailResolution(
                canvasLike = true,
                gridApplied = false,
                requestedScreenshotMaxSide = 1280,
            ),
        )
        // A first image that was not the 1280 canvas capture also keeps the retry.
        assertTrue(
            CanvasFeedbackRefinePolicy.shouldRetryVisionAtDetailResolution(
                canvasLike = true,
                gridApplied = true,
                requestedScreenshotMaxSide = 768,
            ),
        )
        assertFalse(
            CanvasFeedbackRefinePolicy.shouldRetryVisionAtDetailResolution(
                canvasLike = true,
                gridApplied = true,
                requestedScreenshotMaxSide = 1280,
            ),
        )
    }

    @Test
    fun missAndAnimatedNotesExplicitlyStateUnchangedOrUncertainCanvasAndAreIdempotent() {
        val note = CanvasFeedbackRefinePolicy.appendMissNote("已点击坐标 (1,2)")
        assertTrue(note.contains("画面未变化"))
        assertTrue(note.contains("可能未命中"))
        assertEquals(
            note,
            CanvasFeedbackRefinePolicy.appendMissNote(note),
        )
        assertTrue(CanvasFeedbackRefinePolicy.withMissSuffix("点击").contains(CanvasFeedbackRefinePolicy.MISS_NOTE))
        val uncertain = CanvasFeedbackRefinePolicy.appendUncertainNote("已点击")
        assertTrue(uncertain.contains(CanvasFeedbackRefinePolicy.ANIMATED_UNCERTAIN_NOTE))
        assertEquals(uncertain, CanvasFeedbackRefinePolicy.appendUncertainNote(uncertain))
        assertTrue(
            CanvasFeedbackRefinePolicy.withUncertainSuffix("已执行")
                .contains(CanvasFeedbackRefinePolicy.ANIMATED_UNCERTAIN_NOTE),
        )
    }
}
