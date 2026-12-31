package dev.droidcue.app.agent

/**
 * Post-action settle policy: the engine waits only as long as the screen actually needs to react.
 *
 * Semantic pages emit accessibility events quickly; the caller polls the service's cheap change
 * counters and exits once the screen changed and stayed quiet for a bounded window. The quiet
 * window is intentionally long enough for the new activity/content tree to load (the previous
 * 80ms could exit right after a WINDOW_STATE event while the new page was still blank/loading, so
 * the readback captured the old or blank transition page). Window/package transitions keep
 * waiting longer within the same [maxWaitMs] bound. Canvas/game pages never emit tree events for
 * redraws, so they use a short fixed wait (tap wait keeps a >= 300ms safety margin for delayed
 * app reactions; the canvas feedback path adds a confirmation frame before any retry).
 */
object PostActionSettlePolicy {
    const val POLL_INTERVAL_MS: Long = 40L
    const val QUIET_AFTER_CHANGE_MS: Long = 200L
    /** Window/package transitions wait out nearly the full 380ms settle budget. */
    const val QUIET_AFTER_TRANSITION_MS: Long = 340L

    fun quietWindowMs(windowOrPackageChanged: Boolean): Long =
        if (windowOrPackageChanged) QUIET_AFTER_TRANSITION_MS else QUIET_AFTER_CHANGE_MS

    /** True when the adaptive settle loop may stop: bounded max reached or changed + quiet. */
    fun shouldFinishSettle(
        waitedMs: Long,
        maxWaitMs: Long,
        sawChange: Boolean,
        quietMs: Long,
        windowOrPackageChanged: Boolean,
    ): Boolean {
        if (maxWaitMs <= 0L) return true
        if (waitedMs >= maxWaitMs) return true
        if (!sawChange) return false
        return quietMs >= quietWindowMs(windowOrPackageChanged)
    }

    fun maxWaitMs(tool: String): Long = when (tool) {
        "launch_app" -> 900L
        "open_url" -> 700L
        "wait_for", WaitPolicy.TOOL_NAME -> 0L
        "swipe", "scroll" -> 450L
        "type", "clear_text" -> 300L
        else -> 380L
    }

    /** Canvas/game pages have no tree events; drawing is complete within a few frames. */
    fun canvasWaitMs(tool: String): Long = when (tool) {
        "launch_app" -> 600L
        "open_url" -> 500L
        "wait_for", WaitPolicy.TOOL_NAME -> 0L
        "swipe", "scroll" -> 200L
        "type", "clear_text" -> 150L
        "tap" -> 320L
        else -> 200L
    }
}
