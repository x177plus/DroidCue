package dev.droidcue.app.agent

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Pure JVM policy for the fixed-duration `wait` tool.
 *
 * `wait` is a screen-independent timer (max 10 s per call, repeatable): it reads no screen, has no
 * side effect, needs no snapshotId, and never participates in LoopGuard no-progress/signature
 * windows. It still occupies one normal action slot; a task-budget cap trims the wait and ends
 * with the existing timeout outcome. Waiting is sliced so cancellation is observed promptly
 * instead of blocking in one long delay.
 */
internal object WaitPolicy {
    const val TOOL_NAME = "wait"
    const val MIN_MS = 100
    const val MAX_MS = 10_000
    const val SLICE_MS = 100L

    sealed interface Result {
        data class Completed(val waitedMs: Long) : Result
        data object Cancelled : Result
        data object BudgetExhausted : Result
    }

    /** Semantic validation shared by ToolArgumentValidator for every provider. */
    fun semanticError(args: JsonObject): String? {
        val raw = args["ms"] as? JsonPrimitive ?: return "wait 的 ms 必须为整数"
        if (raw.isString) return "wait 的 ms 必须为整数"
        val ms = raw.intOrNull ?: raw.contentOrNull?.toIntOrNull() ?: return "wait 的 ms 必须为整数"
        return validateMs(ms)
    }

    fun validateMs(ms: Int?): String? = when {
        ms == null -> "wait 的 ms 必须为整数"
        ms !in MIN_MS..MAX_MS -> "wait 的 ms 需在 $MIN_MS-$MAX_MS 范围内"
        else -> null
    }

    /** Effective duration: schema cap 10 s, further capped by the remaining task budget if any. */
    fun effectiveMs(requestedMs: Int, remainingBudgetMs: Long?): Long {
        val capped = requestedMs.coerceIn(MIN_MS, MAX_MS).toLong()
        return if (remainingBudgetMs == null) capped else minOf(capped, remainingBudgetMs.coerceAtLeast(0L))
    }

    /**
     * Waits [requestedMs] in [SLICE_MS] slices, checking [isCancelled] between slices.
     * [remainingBudgetMs] is the remaining task budget (null = no task budget); when the wait is
     * trimmed by or reaches the budget, the result is [Result.BudgetExhausted].
     * [pause] is injectable so tests never sleep for real.
     */
    suspend fun await(
        requestedMs: Int,
        remainingBudgetMs: Long?,
        isCancelled: () -> Boolean,
        /** H-06: absolute monotonic deadline (task budget/repair deadline) in [clock] domain. */
        deadlineElapsedMs: Long? = null,
        /** H-06: monotonic clock; recomputed before and after every slice. */
        clock: () -> Long = { System.nanoTime() / 1_000_000L },
        pause: suspend (Long) -> Unit = ::defaultWaitPause,
        /** Pause gate check between slices; suspended time does not consume the wait timer. */
        awaitResume: suspend () -> Unit = {},
    ): Result {
        if (isCancelled()) return Result.Cancelled
        if (remainingBudgetMs != null && remainingBudgetMs <= 0L) return Result.BudgetExhausted
        val start = clock()
        if (deadlineElapsedMs != null && start >= deadlineElapsedMs) return Result.BudgetExhausted
        val targetMs = effectiveMs(requestedMs, remainingBudgetMs)
        if (targetMs <= 0L) return Result.BudgetExhausted
        val budgetCapped = remainingBudgetMs != null && targetMs >= remainingBudgetMs
        val requestedDeadline = start + targetMs
        val hardDeadline = listOfNotNull(
            deadlineElapsedMs,
            remainingBudgetMs?.let { start + it.coerceAtLeast(0L) },
        ).minOrNull()
        val targetDeadline = minOf(requestedDeadline, hardDeadline ?: Long.MAX_VALUE)
        var plannedRemaining = targetMs
        while (plannedRemaining > 0L) {
            if (isCancelled()) return Result.Cancelled
            awaitResume()
            if (isCancelled()) return Result.Cancelled
            val now = clock()
            if (hardDeadline != null && now >= hardDeadline) return Result.BudgetExhausted
            val clockRemaining = targetDeadline - now
            if (clockRemaining <= 0L) break
            val remaining = minOf(plannedRemaining, clockRemaining)
            val slice = minOf(remaining, SLICE_MS)
            if (slice <= 0L) break
            pause(slice)
            if (isCancelled()) return Result.Cancelled
            val after = clock()
            if (hardDeadline != null && after >= hardDeadline) return Result.BudgetExhausted
            val advanced = (after - now).coerceAtLeast(0L)
            val consumed = maxOf(slice, advanced)
            plannedRemaining = (plannedRemaining - consumed).coerceAtLeast(0L)
            if (after >= targetDeadline) {
                if (hardDeadline != null && targetDeadline == hardDeadline) return Result.BudgetExhausted
                break
            }
        }
        if (isCancelled()) return Result.Cancelled
        if (hardDeadline != null && clock() >= hardDeadline) return Result.BudgetExhausted
        return if (budgetCapped) Result.BudgetExhausted else Result.Completed(targetMs)
    }
}

private suspend fun defaultWaitPause(ms: Long) {
    delay(ms)
}
