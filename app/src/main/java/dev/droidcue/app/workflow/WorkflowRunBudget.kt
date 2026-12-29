package dev.droidcue.app.workflow

import dev.droidcue.app.agent.AgentLoopPolicy

/**
 * Monotonic per-run duration budget for MCP-triggered automation executions (H2) and repair
 * deadlines (H6). A null [maxDurationMs] keeps ordinary manual/scheduled automation semantics
 * unchanged; [deadlineAtMs] carries one absolute clock deadline (same domain as [clock]).
 */
/**
 * H-02: takes exactly ONE run-start clock sample and derives the run budget from that same value.
 * Used by WorkflowRunner so task/repair deadlines never drift by one clock tick.
 */
internal object WorkflowRunClock {
    data class Started(val startedAtElapsedMs: Long, val budget: WorkflowRunBudget)

    fun begin(clock: () -> Long, maxDurationMs: Long?): Started {
        val startedAt = clock()
        return Started(
            startedAtElapsedMs = startedAt,
            budget = WorkflowRunBudget(
                maxDurationMs = maxDurationMs,
                clock = clock,
                startedAtElapsedMs = startedAt,
            ),
        )
    }
}

internal class WorkflowRunBudget(
    val maxDurationMs: Long? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    deadlineAtMs: Long? = null,
    /**
     * H-02: a caller that already took the single run-start clock sample passes it here so the
     * budget and every derived deadline share exactly the same origin (never a second clock read).
     */
    startedAtElapsedMs: Long? = null,
) {
    private val startedAt: Long = startedAtElapsedMs ?: clock()
    /** Absolute monotonic deadline in the same clock domain, null when unlimited. */
    val deadlineElapsedMs: Long? = deadlineAtMs ?: maxDurationMs?.let { startedAt + it.coerceAtLeast(0L) }

    val limited: Boolean get() = deadlineElapsedMs != null || maxDurationMs != null

    fun elapsedMs(): Long = (clock() - startedAt).coerceAtLeast(0L)

    fun remainingMs(): Long {
        val deadline = deadlineElapsedMs
        return if (deadline != null) (deadline - clock()).coerceAtLeast(0L)
        else if (maxDurationMs != null) (startedAt + maxDurationMs - clock()).coerceAtLeast(0L)
        else Long.MAX_VALUE
    }

    fun remainingAt(now: Long): Long {
        val deadline = deadlineElapsedMs ?: return if (maxDurationMs != null) {
            (startedAt + maxDurationMs - now).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        return (deadline - now).coerceAtLeast(0L)
    }

    fun expired(): Boolean = deadlineElapsedMs != null && remainingMs() <= 0L ||
        (deadlineElapsedMs == null && maxDurationMs != null && remainingMs() <= 0L)

    /** True before dispatch/wait/confirmation while the run still has budget. */
    fun canDispatch(): Boolean = !expired()

    /** Caps a single wait/timeout by the remaining run budget; unlimited runs keep the request. */
    fun boundedTimeoutMs(requestedMs: Long): Long =
        if (!limited) requestedMs.coerceAtLeast(0L)
        else minOf(requestedMs.coerceAtLeast(0L), remainingMs())

    fun confirmationTimeoutMs(defaultTimeoutMs: Long = 60_000L): Long =
        boundedTimeoutMs(defaultTimeoutMs)

    fun timeoutMessage(): String =
        AgentLoopPolicy.taskTimeoutMessage(maxDurationMs ?: AgentLoopPolicy.TASK_MAX_DURATION_MS)
}
