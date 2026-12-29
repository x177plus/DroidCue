package dev.droidcue.app.workflow

import dev.droidcue.app.task.ExecutionGate

/**
 * H-03: acquires the device lock and re-runs the MCP admission check while owning it, before any
 * shared run state is mutated/published. The pre-lock check in TaskEngine can go stale when
 * another task finishes with a take-over/needs-user hold between that check and WorkflowRunner.run().
 */
internal object WorkflowStartAdmission {
    sealed interface Result {
        data class Acquired(val owner: String) : Result
        data class Busy(val blocker: String) : Result
    }

    fun acquireAndAdmit(
        gate: ExecutionGate,
        owner: String,
        admissionCheck: (() -> String?)? = null,
    ): Result {
        if (!gate.tryAcquire(owner)) return Result.Busy(gate.owner.orEmpty())
        val blocker = runCatching { admissionCheck?.invoke() }.getOrElse { "needs_user" }
        if (blocker != null) {
            gate.release(owner)
            return Result.Busy(blocker)
        }
        return Result.Acquired(owner)
    }
}
