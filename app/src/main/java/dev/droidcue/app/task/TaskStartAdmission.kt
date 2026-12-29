package dev.droidcue.app.task

import dev.droidcue.app.data.TaskRecord

/** H8-03: signals that the data-clear generation changed before a guarded write could run. */
internal class DataGenerationClearedException : RuntimeException("data_cleared")

/** H16-04: live-instruction session/epoch/instance guard rejected a guarded admission write. */
internal class LiveInstructionRevokedException(val reason: String) : RuntimeException(reason)

/** H19-03: clear transaction is undecided (freeze in progress / epoch unavailable); keep work. */
internal class DataClearInProgressException(
    val reason: String = "data_clear_in_progress",
) : RuntimeException(reason)

/** H14-01 test seam: simulates a process crash at a named window (never caught/settled). */
internal class SimulatedProcessCrash(val point: String) : Error("simulated_process_crash:$point")

/**
 * H8-01 residual: admission failed AND rolling back the already-persisted partial facts failed.
 * Callers must keep a visible compensation ticket and return an explicit unavailable result
 * instead of silently dropping the pending start ticket.
 */
internal class AdmissionRollbackFailedException(
    val original: Throwable,
    val receipt: TaskStartAdmission.Receipt,
    val rollbackError: Throwable,
) : RuntimeException("admission_rollback_failed: ${original.message ?: original.javaClass.simpleName}", original) {
    init {
        addSuppressed(rollbackError)
    }
}

/**
 * H8-03: serializes admission writes with clear-all-data and rejects stale data generations.
 * Implementations MUST throw [DataGenerationClearedException] when the generation is stale.
 */
internal interface AdmissionWriteGuard {
    fun runWrite(block: () -> Unit)
}

/**
 * N3-H01/M-09: persists every admission fact BEFORE a task/workflow may produce side effects.
 * Order: external alias (when ids differ) -> initial task record -> idempotency internal id binding.
 * Any write failure rolls back the facts already written and rethrows so the caller returns an
 * explicit failure without starting the workflow/task. The same coordinator is used for direct
 * submissions, automation instructions and queue-drained tasks.
 */
internal class TaskStartAdmission(
    private val saveTask: (TaskRecord) -> Unit,
    private val deleteTask: (String) -> Unit,
    private val saveAlias: ((externalId: String, internalId: String, updatedAt: Long) -> Unit)? = null,
    private val deleteAlias: ((externalId: String) -> Unit)? = null,
    /**
     * N3-H01/N4-H01: returns true only when the persisted occupancy exists and belongs to the
     * exact external task id; false/missing/wrong-owner must abort admission before any side effect.
     */
    private val bindIdempotency: ((key: String, externalTaskId: String, internalId: String) -> Boolean)? = null,
    private val clearIdempotency: ((key: String, externalTaskId: String, internalId: String) -> Unit)? = null,
) {
    data class Receipt(
        val recordId: String,
        val externalId: String?,
        val internalId: String,
        val idempotencyKey: String?,
        val aliasWritten: Boolean,
        val taskSaved: Boolean,
        val idempotencyBound: Boolean,
    )

    fun admit(
        record: TaskRecord,
        externalId: String?,
        internalId: String,
        idempotencyKey: String?,
        now: Long,
        /**
         * H7-01: optional hook invoked with the partial receipt when admission fails. Returning
         * true means the caller handles rollback itself (e.g. preserving a user-cancelled row);
         * default keeps the original destructive internal rollback.
         */
        onAdmissionFailure: ((Throwable, Receipt) -> Boolean)? = null,
        /** H8-03: optional data-generation write barrier around every persistent mutation. */
        guard: AdmissionWriteGuard? = null,
        /** H8-03: test hook executed outside the write barrier right before idempotency binding. */
        beforeIdempotencyBind: (() -> Unit)? = null,
    ): Receipt {
        val normalizedExternal = externalId?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedKey = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
        var receipt = Receipt(
            recordId = record.id,
            externalId = normalizedExternal,
            internalId = internalId,
            idempotencyKey = normalizedKey,
            aliasWritten = false,
            taskSaved = false,
            idempotencyBound = false,
        )
        fun write(block: () -> Unit) {
            if (guard != null) guard.runWrite(block) else block()
        }
        try {
            if (normalizedExternal != null && normalizedExternal != internalId) {
                val writer = saveAlias
                    ?: throw IllegalStateException("别名持久化不可用")
                write { writer(normalizedExternal, internalId, now) }
                receipt = receipt.copy(aliasWritten = true)
            }
            write { saveTask(record) }
            receipt = receipt.copy(taskSaved = true)
            if (normalizedKey != null && normalizedExternal != null) {
                val binder = bindIdempotency
                    ?: throw IllegalStateException("幂等持久化不可用")
                beforeIdempotencyBind?.invoke()
                var bound = false
                write { bound = binder(normalizedKey, normalizedExternal, internalId) }
                // N3-H01: a missing/mismatched/expired occupancy must prevent startup; never
                // ignore the bind result and execute without a persisted idempotency owner.
                if (!bound) {
                    throw IllegalStateException("idempotency_binding_failed：幂等占用不存在、已失效或归属不一致")
                }
                receipt = receipt.copy(idempotencyBound = true)
            }
        } catch (t: Throwable) {
            val handledByCaller = runCatching { onAdmissionFailure?.invoke(t, receipt) == true }
                .getOrDefault(false)
            if (!handledByCaller) {
                val rollbackError = runCatching { rollback(receipt, guard = guard) }.exceptionOrNull()
                if (rollbackError != null) {
                    throw AdmissionRollbackFailedException(t, receipt, rollbackError)
                }
            }
            throw t
        }
        return receipt
    }

    /**
     * Best-effort reverse-order rollback for a pre-side-effect admission that will not start.
     * H6-01/H7-02: cleared work passes touchIdempotency=false so a post-clear rollback never writes
     * an idempotency mutation into the just-cleared store.
     */
    fun rollback(
        receipt: Receipt,
        touchIdempotency: Boolean = true,
        guard: AdmissionWriteGuard? = null,
    ) {
        var firstError: Throwable? = null
        fun write(block: () -> Unit) {
            try {
                if (guard != null) guard.runWrite(block) else block()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t
            }
        }
        if (touchIdempotency && receipt.idempotencyBound && receipt.idempotencyKey != null && receipt.externalId != null) {
            write { clearIdempotency?.invoke(receipt.idempotencyKey, receipt.externalId, receipt.internalId) }
        }
        if (receipt.taskSaved) {
            write { deleteTask(receipt.recordId) }
        }
        if (receipt.aliasWritten && receipt.externalId != null) {
            write { deleteAlias?.invoke(receipt.externalId) }
        }
        firstError?.let { throw it }
    }
}
