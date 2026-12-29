package dev.droidcue.app.execution

/**
 * H-06: every fixed or bounded wait inside the automation service / overlay suppression is clipped
 * by the same absolute remaining budget (SystemClock.elapsedRealtime domain or an injected clock).
 */
object AutomationTimingPolicy {
    fun remainingMs(deadlineElapsedMs: Long?, nowElapsedMs: Long): Long =
        deadlineElapsedMs?.let { (it - nowElapsedMs).coerceAtLeast(0L) } ?: Long.MAX_VALUE

    fun expired(deadlineElapsedMs: Long?, nowElapsedMs: Long): Boolean =
        deadlineElapsedMs != null && nowElapsedMs >= deadlineElapsedMs

    /** Requested delay capped to the remaining budget (never negative). */
    fun boundedDelayMs(requestedMs: Long, deadlineElapsedMs: Long?, nowElapsedMs: Long): Long =
        minOf(requestedMs.coerceAtLeast(0L), remainingMs(deadlineElapsedMs, nowElapsedMs))

    /** Overlay suppression settle delay capped by the remaining budget (0 when already expired). */
    fun settleMs(settleMs: Long, deadlineElapsedMs: Long?, nowElapsedMs: Long): Long =
        boundedDelayMs(settleMs, deadlineElapsedMs, nowElapsedMs)

    /** Gesture completion callback timeout capped by the remaining budget (min 1ms when allowed). */
    fun gestureTimeoutMs(
        strokeDurationMs: Long,
        deadlineElapsedMs: Long?,
        nowElapsedMs: Long,
    ): Long {
        val base = (strokeDurationMs + 2500L).coerceIn(2500L, 8000L)
        return boundedDelayMs(base, deadlineElapsedMs, nowElapsedMs)
    }
}
