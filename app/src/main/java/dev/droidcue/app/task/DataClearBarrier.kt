package dev.droidcue.app.task

/**
 * Shared data-clear generation barrier owned by [TaskEngine].
 *
 * Admission, workflow runs, workflow scheduling/missed-run inspection and UI/scheduled submission
 * entries freeze the epoch BEFORE reading persisted workflow definitions and gate every later
 * write/notification on the same epoch under the single dataWriteLock. Clearing all data advances
 * the epoch inside that lock so a request/worker that froze the old generation can never re-acquire
 * the new generation or write into the cleared store.
 *
 * Lock order: dataWriteLock -> instanceBinding / queueLock / idempotency store / notification owner
 * lock (never the reverse).
 */
/** H19-03: three-way outcome for an epoch-guarded write attempt. */
enum class EpochWriteOutcome {
    /** The block ran while the generation was still current. */
    WRITTEN,
    /** The clear transaction is in progress; the caller must wait for it to settle and retry. */
    RETRY,
    /** Clear-all-data succeeded and advanced the generation; old work must be discarded. */
    STALE,
    /** Persistent generation could not be loaded; keep the work item protected/retryable. */
    UNAVAILABLE,
}

interface DataClearBarrier {
    /** Current data generation. Freeze this before reading any persisted workflow definition. */
    fun currentDataEpoch(): Long

    /** Runs [block] under the shared write lock only while [epoch] is still current; null otherwise. */
    fun <T> withDataEpoch(epoch: Long, block: () -> T): T?

    /**
     * H19-03: explicit write outcome so callers never confuse a concurrent freeze (clear may
     * still fail) with a confirmed successful clear that advanced the generation.
     */
    fun writeWorkflowEpoch(epoch: Long, block: () -> Unit): EpochWriteOutcome {
        val written = withDataEpoch(epoch) { block(); true }
        return if (written != null) EpochWriteOutcome.WRITTEN else EpochWriteOutcome.STALE
    }

    /**
     * Runs [block] under the shared write lock with the current epoch (atomic read + write).
     * Returns null when the persistent data generation could not be loaded (fail-closed).
     */
    fun <T> withCurrentDataEpoch(block: (Long) -> T): T? = null

    /**
     * M12-01: blocks new-generation scheduler reads/writes while clear-all-data is still running
     * its post-barrier local cleanup (trigger/alarm/retry revocation). Must be called without
     * holding dataWriteLock; the clear path never needs the caller's monitor, so no cycle exists.
     *
     * M14-04: returns false when the wait was interrupted (interrupt flag restored) so callers
     * fail closed instead of treating cleanup as ready.
     */
    fun awaitDataClearCleanup(): Boolean = true

    /**
     * M14-04: atomic stable-generation admission for scheduler reads/writes. Returns the current
     * epoch only while no data-clear cleanup is pending; waits outside the write lock and returns
     * null when interrupted so callers fail closed.
     */
    fun stableDataEpoch(): Long? = if (awaitDataClearCleanup()) currentDataEpoch() else null

    /**
     * H17-04/M18-01: current generation only when the persistent epoch is loaded; null while the
     * metadata is unreadable/invalid so UI can expose an explicit unavailable state and retry.
     */
    fun loadedDataEpoch(): Long? = currentDataEpoch()

    /** H17-04/M18-01: queryable epoch load failure message (null while the epoch is available). */
    fun dataEpochUnavailable(): String? = null

    /**
     * H18-01/H18-02: block while a clear-all-data transaction is frozen/settling so already
     * admitted work can decide against the final generation (clear failed -> persist; cleared ->
     * discard). Never called by the clear owner itself.
     */
    fun awaitDataClearSettled(): Boolean = true

    /** H18-01: true while clear-all-data freeze is active. */
    fun isDataClearFrozen(): Boolean = false

    /** H12-03: register a synchronous listener invoked after a successful clear advances epoch. */
    fun addDataClearListener(listener: () -> Unit) {}

    /** H19-01: clear-all-data revokes old-generation work without waiting on observers. */
    fun revokeForDataClear() {}
}
