package dev.droidcue.app

import android.os.SystemClock

/**
 * Decides whether MainActivity returning to the foreground counts as the user manually returning
 * to DroidCue (and should cancel in-app tasks / an active workflow run).
 *
 * A resume caused by the system restoring the pre-lock top task after an automated unlock must not
 * cancel the run: it is suppressed when MainActivity was backgrounded while the screen was off or
 * the keyguard was locked, and also within [UNLOCK_GRACE_MS] of a successful automated unlock.
 */
class ReturnToAppPolicy(
    private val elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
    private val unlockGraceMs: Long = UNLOCK_GRACE_MS,
) {
    private var wasBackgrounded = false
    private var backgroundedWhileScreenOffOrLocked = false

    /** Record that MainActivity left the foreground; [screenOffOrLocked] is sampled at pause/stop. */
    fun onBackgrounded(screenOffOrLocked: Boolean) {
        wasBackgrounded = true
        if (screenOffOrLocked) backgroundedWhileScreenOffOrLocked = true
    }

    /**
     * Consume the background marker on resume. Always clears both flags so a later resume without
     * a new backgrounding never cancels again.
     *
     * @param lastAutomationUnlockElapsedMs monotonic timestamp of the last successful automated
     * unlock, or null if none completed in this process.
     * @return true only for a genuine user return to the foreground.
     */
    fun consumeUserReturn(lastAutomationUnlockElapsedMs: Long?): Boolean {
        val backgrounded = wasBackgrounded
        val whileLocked = backgroundedWhileScreenOffOrLocked
        wasBackgrounded = false
        backgroundedWhileScreenOffOrLocked = false
        return shouldCancelOnReturn(
            wasBackgrounded = backgrounded,
            backgroundedWhileScreenOffOrLocked = whileLocked,
            nowElapsedMs = elapsedRealtime(),
            lastAutomationUnlockElapsedMs = lastAutomationUnlockElapsedMs,
            unlockGraceMs = unlockGraceMs,
        )
    }

    companion object {
        /** Window after an automated unlock during which a resume is attributed to that unlock. */
        const val UNLOCK_GRACE_MS = 3_000L

        fun shouldCancelOnReturn(
            wasBackgrounded: Boolean,
            backgroundedWhileScreenOffOrLocked: Boolean,
            nowElapsedMs: Long,
            lastAutomationUnlockElapsedMs: Long?,
            unlockGraceMs: Long = UNLOCK_GRACE_MS,
        ): Boolean {
            if (!wasBackgrounded) return false
            if (backgroundedWhileScreenOffOrLocked) return false
            if (lastAutomationUnlockElapsedMs != null) {
                val sinceUnlock = nowElapsedMs - lastAutomationUnlockElapsedMs
                if (sinceUnlock in 0..unlockGraceMs) return false
            }
            return true
        }
    }
}
