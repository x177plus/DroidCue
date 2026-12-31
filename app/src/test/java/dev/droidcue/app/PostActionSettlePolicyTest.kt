package dev.droidcue.app

import dev.droidcue.app.agent.PostActionSettlePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PostActionSettlePolicyTest {
    @Test
    fun quietWindowNoLongerExitsAfterEightyMilliseconds() {
        // Old behavior: change event then 80ms quiet -> early exit with an old/blank page.
        assertFalse(
            PostActionSettlePolicy.shouldFinishSettle(
                waitedMs = 120L,
                maxWaitMs = 380L,
                sawChange = true,
                quietMs = 80L,
                windowOrPackageChanged = false,
            ),
        )
        assertFalse(
            PostActionSettlePolicy.shouldFinishSettle(
                waitedMs = 200L,
                maxWaitMs = 380L,
                sawChange = true,
                quietMs = PostActionSettlePolicy.QUIET_AFTER_CHANGE_MS - 40L,
                windowOrPackageChanged = false,
            ),
        )
        assertTrue(
            PostActionSettlePolicy.shouldFinishSettle(
                waitedMs = 280L,
                maxWaitMs = 380L,
                sawChange = true,
                quietMs = PostActionSettlePolicy.QUIET_AFTER_CHANGE_MS,
                windowOrPackageChanged = false,
            ),
        )
        assertEquals(200L, PostActionSettlePolicy.QUIET_AFTER_CHANGE_MS)
        assertTrue(
            "quiet window must be longer than the old 80ms early-exit window",
            PostActionSettlePolicy.QUIET_AFTER_CHANGE_MS > 80L,
        )
    }

    @Test
    fun windowOrPackageTransitionWaitsLongerWithinMaxBound() {
        assertEquals(340L, PostActionSettlePolicy.QUIET_AFTER_TRANSITION_MS)
        assertTrue(
            PostActionSettlePolicy.QUIET_AFTER_TRANSITION_MS > PostActionSettlePolicy.QUIET_AFTER_CHANGE_MS,
        )
        assertFalse(
            PostActionSettlePolicy.shouldFinishSettle(
                waitedMs = 300L,
                maxWaitMs = 380L,
                sawChange = true,
                quietMs = PostActionSettlePolicy.QUIET_AFTER_CHANGE_MS,
                windowOrPackageChanged = true,
            ),
        )
        assertTrue(
            PostActionSettlePolicy.shouldFinishSettle(
                waitedMs = 320L,
                maxWaitMs = 380L,
                sawChange = true,
                quietMs = PostActionSettlePolicy.QUIET_AFTER_TRANSITION_MS,
                windowOrPackageChanged = true,
            ),
        )
        // Max bound always terminates even without a quiet window or change.
        assertTrue(PostActionSettlePolicy.shouldFinishSettle(380L, 380L, sawChange = false, quietMs = 0L, windowOrPackageChanged = true))
        assertFalse(PostActionSettlePolicy.shouldFinishSettle(200L, 380L, sawChange = false, quietMs = 0L, windowOrPackageChanged = false))
        assertTrue(PostActionSettlePolicy.shouldFinishSettle(0L, 0L, sawChange = false, quietMs = 0L, windowOrPackageChanged = false))
    }

    @Test
    fun canvasTapSettleRestoresSafetyMarginWithinSemanticMax() {
        val tapWait = PostActionSettlePolicy.canvasWaitMs("tap")
        assertTrue("canvas tap wait must be >= 300ms: $tapWait", tapWait >= 300L)
        assertTrue(tapWait < PostActionSettlePolicy.maxWaitMs("tap"))
        assertTrue(PostActionSettlePolicy.canvasWaitMs("swipe") < PostActionSettlePolicy.maxWaitMs("swipe"))
        assertEquals(0L, PostActionSettlePolicy.maxWaitMs("wait"))
        assertEquals(0L, PostActionSettlePolicy.canvasWaitMs("wait"))
    }
}
