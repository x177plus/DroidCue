package dev.droidcue.app

import dev.droidcue.app.agent.CanvasScreenChangePolicy
import dev.droidcue.app.agent.CanvasVisualChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasScreenChangePolicyTest {
    private val gridWidth = CanvasScreenChangePolicy.GRID_WIDTH
    private val gridHeight = CanvasScreenChangePolicy.GRID_HEIGHT
    private val cells = CanvasScreenChangePolicy.CELL_COUNT

    private fun frame(base: Int = 80): IntArray = IntArray(cells) { base }

    private fun paintRect(
        frame: IntArray,
        leftCol: Int,
        topRow: Int,
        rightCol: Int,
        bottomRow: Int,
        shade: Int,
    ) {
        for (row in topRow..bottomRow) {
            for (col in leftCol..rightCol) {
                frame[row * gridWidth + col] = shade
            }
        }
    }

    private fun assertOldGlobalThresholdsMiss(
        before: IntArray,
        after: IntArray,
    ) {
        var changed = 0
        var totalDelta = 0L
        for (i in before.indices) {
            val delta = kotlin.math.abs(before[i] - after[i])
            totalDelta += delta
            if (delta > CanvasScreenChangePolicy.CELL_DELTA) changed++
        }
        val ratio = changed.toFloat() / before.size
        val mean = totalDelta.toFloat() / before.size
        assertTrue("scenario should be below old 5% changed threshold: $ratio", ratio < 0.05f)
        assertTrue("scenario should be below old mean>=5 threshold: $mean", mean < 5.0f)
    }

    @Test
    fun identicalFramesAndSubThresholdNoiseHaveNoVisualChange() {
        val frame = frame()
        assertEquals(
            CanvasVisualChange.NOT_CHANGED,
            CanvasScreenChangePolicy.classify(frame, frame.copyOf()).change,
        )
        val noisy = frame.copyOf()
        for (index in 0 until 40) noisy[index] = 88
        assertEquals(
            CanvasVisualChange.NOT_CHANGED,
            CanvasScreenChangePolicy.classify(frame, noisy).change,
        )
        // Base64 API stays null for missing/undecodable input.
        assertEquals(null, CanvasScreenChangePolicy.classify(null, null))
        assertEquals(null, CanvasScreenChangePolicy.hasSignificantVisualChange("missing", "missing"))
    }

    @Test
    fun smallPopupCloseBelowFivePercentAreaIsDetectedNearClickPoint() {
        // ~10x8 cells out of 128x72 = ~0.87% of the frame (a 200x150 popup on a 2400x1080 canvas).
        val before = frame(30)
        paintRect(before, leftCol = 35, topRow = 15, rightCol = 44, bottomRow = 22, shade = 225)
        val after = frame(30)
        assertOldGlobalThresholdsMiss(before, after)

        val clickX = (44f / gridWidth * 1000f).toDouble() // popup top-right close X
        val clickY = (15f / gridHeight * 1000f).toDouble()
        val result = CanvasScreenChangePolicy.classify(before, after, clickX, clickY)
        assertEquals(CanvasVisualChange.CHANGED, result.change)
        assertEquals("local_compact", result.reason)
        assertTrue(result.localChangedRatio ?: 0f >= CanvasScreenChangePolicy.LOCAL_CHANGED_RATIO_THRESHOLD)
        assertTrue(result.localMeanDelta ?: 0f >= CanvasScreenChangePolicy.LOCAL_MEAN_DELTA_THRESHOLD)
    }

    @Test
    fun smallPopupCloseIsAlsoDetectedAsCompactBlobWithoutClickPoint() {
        val before = frame(30)
        paintRect(before, leftCol = 35, topRow = 15, rightCol = 44, bottomRow = 22, shade = 225)
        val after = frame(30)
        assertOldGlobalThresholdsMiss(before, after)
        val result = CanvasScreenChangePolicy.classify(before, after)
        assertEquals(CanvasVisualChange.CHANGED, result.change)
        assertTrue(result.reason.startsWith("global"))
    }

    @Test
    fun dismissedLargePopupCountsAsVisualChange() {
        val before = frame(40)
        val after = before.copyOf()
        paintRect(after, leftCol = 20, topRow = 10, rightCol = 90, bottomRow = 50, shade = 220)
        val result = CanvasScreenChangePolicy.classify(before, after, 500.0, 500.0)
        assertEquals(CanvasVisualChange.CHANGED, result.change)
    }

    @Test
    fun uniformBrightnessChangeCountsAsVisualChange() {
        val before = frame(60)
        val after = frame(90)
        assertEquals(CanvasVisualChange.CHANGED, CanvasScreenChangePolicy.classify(before, after).change)
    }

    @Test
    fun highAmplitudeRandomNoiseStaysAmbiguousNotHit() {
        val before = frame(30)
        val after = before.copyOf()
        var state = 987654321L
        var changed = 0
        for (i in after.indices) {
            state = (state * 1103515245L + 12345L) and 0x7FFFFFFFL
            if (state % 100 < 30) {
                after[i] = if ((state shr 8) % 2L == 0L) 245 else 12
                changed++
            }
        }
        assertTrue("scattered high-amplitude noise should cover a large spread", changed > cells / 4)
        val result = CanvasScreenChangePolicy.classify(before, after, 500.0, 500.0)
        assertEquals(CanvasVisualChange.ANIMATED_AMBIGUOUS, result.change)
    }

    @Test
    fun persistentLocalAnimationNearClickPointIsAmbiguousAfterConfirmation() {
        val before = frame(30)
        val after = before.copyOf()
        paintRect(after, leftCol = 40, topRow = 20, rightCol = 48, bottomRow = 26, shade = 220)
        val clickX = (48f / gridWidth * 1000f).toDouble()
        val clickY = (20f / gridHeight * 1000f).toDouble()
        val first = CanvasScreenChangePolicy.classify(before, after, clickX, clickY)
        assertEquals(CanvasVisualChange.CHANGED, first.change)
        assertEquals("local_compact", first.reason)

        // The next frame keeps animating near the click point instead of settling.
        val later = before.copyOf()
        paintRect(later, leftCol = 41, topRow = 21, rightCol = 49, bottomRow = 27, shade = 160)
        val confirmed = CanvasScreenChangePolicy.classifyWithConfirmation(before, after, later, clickX, clickY)
        assertEquals(CanvasVisualChange.ANIMATED_AMBIGUOUS, confirmed.change)
        assertEquals("persistent_animation", confirmed.reason)
    }

    @Test
    fun persistentScatteredAnimationIsAmbiguousNotHit() {
        val before = frame(80)
        val after = before.copyOf()
        // Deterministic pseudo-random 30% cells change by 40 (particles/video noise).
        var state = 123456789L
        var changed = 0
        for (i in after.indices) {
            state = (state * 1103515245L + 12345L) and 0x7FFFFFFFL
            if (state % 100 < 30) {
                after[i] = before[i] + 40
                changed++
            }
        }
        assertTrue("scattered noise should cover a large spread", changed > cells / 5)
        val result = CanvasScreenChangePolicy.classify(before, after, 500.0, 500.0)
        assertEquals(CanvasVisualChange.ANIMATED_AMBIGUOUS, result.change)
    }

    @Test
    fun movingBandAnimationStaysAmbiguousAfterConfirmationFrame() {
        val before = frame(20)
        val after = before.copyOf()
        paintRect(after, leftCol = 0, topRow = 10, rightCol = gridWidth - 1, bottomRow = 28, shade = 120)
        val later = after.copyOf()
        // The band moved: later is different from after too.
        for (row in 10..28) {
            for (col in 0 until gridWidth) later[row * gridWidth + col] = 20
        }
        paintRect(later, leftCol = 0, topRow = 34, rightCol = gridWidth - 1, bottomRow = 52, shade = 120)
        val first = CanvasScreenChangePolicy.classify(before, after)
        assertEquals(CanvasVisualChange.CHANGED, first.change)
        val confirmed = CanvasScreenChangePolicy.classifyWithConfirmation(before, after, later, 500.0, 500.0)
        assertEquals(CanvasVisualChange.ANIMATED_AMBIGUOUS, confirmed.change)
        assertEquals("persistent_animation", confirmed.reason)
    }

    @Test
    fun stableConfirmedFrameCountsAsRealChange() {
        val before = frame(30)
        paintRect(before, leftCol = 40, topRow = 20, rightCol = 88, bottomRow = 52, shade = 220)
        val after = frame(30)
        val later = after.copyOf()
        val result = CanvasScreenChangePolicy.classifyWithConfirmation(before, after, later, 500.0, 500.0)
        assertEquals(CanvasVisualChange.CHANGED, result.change)
        assertTrue(result.reason.endsWith("confirmed"))
    }

    @Test
    fun delayedChangeInConfirmationFrameCountsAsHitNotRetry() {
        val before = frame(30)
        paintRect(before, leftCol = 40, topRow = 20, rightCol = 88, bottomRow = 52, shade = 220)
        val after = before.copyOf() // first readback still shows the popup
        val later = frame(30) // popup closed a moment later
        val result = CanvasScreenChangePolicy.classifyWithConfirmation(before, after, later, 500.0, 500.0)
        assertEquals(CanvasVisualChange.CHANGED, result.change)
        assertTrue("delayed change reason: ${result.reason}", result.reason.startsWith("delayed_"))
    }

    @Test
    fun unchangedFramesAfterConfirmationStayNotChanged() {
        val before = frame(30)
        val after = before.copyOf()
        val later = before.copyOf()
        val result = CanvasScreenChangePolicy.classifyWithConfirmation(before, after, later)
        assertFalse(result.change == CanvasVisualChange.CHANGED)
        assertEquals(CanvasVisualChange.NOT_CHANGED, result.change)
    }

}
