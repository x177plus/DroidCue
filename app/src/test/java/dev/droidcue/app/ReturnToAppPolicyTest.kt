package dev.droidcue.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReturnToAppPolicyTest {
    @Test
    fun backgroundedWhileScreenOffOrLockedDoesNotCancelOnReturn() {
        val policy = ReturnToAppPolicy(elapsedRealtime = { 10_000L })
        policy.onBackgrounded(screenOffOrLocked = true)
        assertFalse(policy.consumeUserReturn(lastAutomationUnlockElapsedMs = null))
    }

    @Test
    fun normalBackgroundWithScreenOnAndUnlockedCancelsOnReturn() {
        val policy = ReturnToAppPolicy(elapsedRealtime = { 10_000L })
        policy.onBackgrounded(screenOffOrLocked = false)
        assertTrue(policy.consumeUserReturn(lastAutomationUnlockElapsedMs = null))
    }

    @Test
    fun repeatedResumeConsumesBackgroundMarkerOnlyOnce() {
        val policy = ReturnToAppPolicy(elapsedRealtime = { 10_000L })
        policy.onBackgrounded(screenOffOrLocked = false)
        assertTrue(policy.consumeUserReturn(lastAutomationUnlockElapsedMs = null))
        assertFalse("second resume without a new backgrounding must not cancel", policy.consumeUserReturn(null))

        policy.onBackgrounded(screenOffOrLocked = true)
        assertFalse(policy.consumeUserReturn(lastAutomationUnlockElapsedMs = null))
        assertFalse(policy.consumeUserReturn(lastAutomationUnlockElapsedMs = null))
    }

    @Test
    fun lockReasonIsStickyAcrossPauseAndStopWithinOneBackgrounding() {
        val policy = ReturnToAppPolicy(elapsedRealtime = { 10_000L })
        // onPause observes screen off/locked, then onStop observes interactive again.
        policy.onBackgrounded(screenOffOrLocked = true)
        policy.onBackgrounded(screenOffOrLocked = false)
        assertFalse(policy.consumeUserReturn(lastAutomationUnlockElapsedMs = null))
    }

    @Test
    fun resumeWithinAutomatedUnlockWindowDoesNotCancel() {
        var now = 100_000L
        val policy = ReturnToAppPolicy(elapsedRealtime = { now })
        policy.onBackgrounded(screenOffOrLocked = false)
        now = 100_000L + ReturnToAppPolicy.UNLOCK_GRACE_MS
        assertFalse(policy.consumeUserReturn(lastAutomationUnlockElapsedMs = 100_000L))
    }

    @Test
    fun resumeOutsideAutomatedUnlockWindowCancels() {
        var now = 100_000L
        val policy = ReturnToAppPolicy(elapsedRealtime = { now })
        policy.onBackgrounded(screenOffOrLocked = false)
        now = 100_000L + ReturnToAppPolicy.UNLOCK_GRACE_MS + 1
        assertTrue(policy.consumeUserReturn(lastAutomationUnlockElapsedMs = 100_000L))
    }

    @Test
    fun unlockWindowDoesNotSuppressLaterReturnWithoutNewBackgrounding() {
        var now = 100_000L
        val policy = ReturnToAppPolicy(elapsedRealtime = { now })
        policy.onBackgrounded(screenOffOrLocked = false)
        assertFalse(policy.consumeUserReturn(lastAutomationUnlockElapsedMs = 100_000L))
        now += 10_000L
        assertFalse(policy.consumeUserReturn(lastAutomationUnlockElapsedMs = 100_000L))
    }
}
