package dev.droidcue.app.mcp

import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.newId
import dev.droidcue.app.task.McpTaskStatus

/** Persisted 24h MCP idempotency record (key + external task id + internal run id + expiry). */
data class McpIdempotencyRecord(
    val key: String,
    val taskId: String,
    val internalId: String? = null,
    val createdAt: Long,
    val expiresAt: Long,
    val terminalStatus: String? = null,
    /** M10-03: full cached terminal status snapshot preserving errorCode/summary/cancelReason. */
    val terminalJson: String? = null,
)

/** Persistent backend for idempotency occupancy (SQLite in production; shareable fake in tests). */
interface McpIdempotencyPersistence {
    fun loadAll(): List<McpIdempotencyRecord>
    fun save(record: McpIdempotencyRecord)
    fun delete(key: String)
    fun clear()
}

class InMemoryMcpIdempotencyPersistence : McpIdempotencyPersistence {
    private val lock = Any()
    private val records = LinkedHashMap<String, McpIdempotencyRecord>()

    override fun loadAll(): List<McpIdempotencyRecord> = synchronized(lock) { records.values.toList() }

    override fun save(record: McpIdempotencyRecord) {
        synchronized(lock) { records[record.key] = record }
    }

    override fun delete(key: String) {
        synchronized(lock) { records.remove(key) }
    }

    override fun clear() {
        synchronized(lock) { records.clear() }
    }
}

/** DB-backed persistence (AppDatabase schema v7, `mcp_idempotency` table). */
class DbMcpIdempotencyPersistence(private val db: AppDatabase) : McpIdempotencyPersistence {
    override fun loadAll(): List<McpIdempotencyRecord> = db.loadMcpIdempotencyRecords()
    override fun save(record: McpIdempotencyRecord) = db.saveMcpIdempotencyRecord(record)
    override fun delete(key: String) = db.deleteMcpIdempotencyRecord(key)
    override fun clear() = db.clearMcpIdempotencyRecords()
}

class McpIdempotencyPersistenceException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * M-09 24h MCP idempotency ledger (H2):
 * - [run] / [runReserved] holds one lock across lookup -> persistent reservation -> submit so
 *   concurrent requests with the same key cannot both submit/execute;
 * - the occupancy record (key, external task id, internal run id, expiry) is persisted BEFORE any
 *   task/workflow side effect; write failures roll back and fail closed without starting work;
 * - entries only expire after the 24h TTL (never evicted by queue/history capacity limits);
 * - entries are loaded from persistence at startup so a process restart reuses the original
 *   task/status (or reports unavailable) instead of re-executing;
 * - the last observed terminal status is cached, and when the engine can no longer resolve the
 *   task id the caller is told it is unavailable instead of re-submitting/re-executing.
 */
class McpIdempotencyStore(
    private val ttlMs: Long = 24 * 3600_000L,
    private val clock: () -> Long = System::currentTimeMillis,
    private val persistence: McpIdempotencyPersistence = InMemoryMcpIdempotencyPersistence(),
    private val idGenerator: () -> String = { newId("t") },
    /**
     * M18-01: startup pruning persists deletes and must wait until TaskEngine confirmed the
     * persistent data generation. Tests using the default gate keep immediate behavior.
     */
    private val startupWriteGate: () -> Boolean = { true },
) {
    private data class Entry(
        val taskId: String,
        var internalId: String?,
        val createdAt: Long,
        val expiresAt: Long,
        var terminalStatus: McpTaskStatus? = null,
        /** In-memory only: this reservation is currently inside submit (never persisted). */
        var inFlight: Boolean = false,
        /**
         * H5-08: persistent delete/binding failed; the occupancy can never be safely replayed and
         * retries must fail closed immediately instead of waiting forever or re-executing.
         */
        var unusableReason: String? = null,
        /** M7-07: original failure kept for internal diagnostics/logging; never exposed as replayable. */
        var unusableCause: Throwable? = null,
    )

    private val lock: Any = java.lang.Object()
    private val entries = LinkedHashMap<String, Entry>()
    @Volatile private var loadError: Throwable? = null
    /** M18-01: expired rows still await an epoch-confirmed persisted prune. */
    private var startupPrunePending: Boolean = false

    init {
        try {
            synchronized(lock) {
                restoreEntriesLocked(persistence.loadAll())
                if (startupWriteGate()) {
                    pruneLocked(clock())
                } else {
                    startupPrunePending = true
                }
            }
        } catch (t: Throwable) {
            loadError = t
        }
    }

    /**
     * M18-01: retry deferred startup cleanup once the persistent generation is confirmed. Returns
     * true when no deferred cleanup remains (or storage has recovered); failures stay retryable.
     */
    fun retryStartupCleanup(): Boolean {
        synchronized(lock) {
            if (!startupPrunePending && loadError == null) return true
            if (!startupWriteGate()) return false
            if (loadError != null) {
                try {
                    restoreEntriesLocked(persistence.loadAll())
                    loadError = null
                } catch (t: Throwable) {
                    loadError = t
                    return false
                }
            }
            return try {
                pruneLocked(clock())
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun restoreEntriesLocked(records: List<McpIdempotencyRecord>) {
        entries.clear()
        records.forEach { record ->
            if (record.key.isNotBlank() && record.taskId.isNotBlank()) {
                val restoredTerminal = record.terminalJson
                    ?.takeIf { it.isNotBlank() }
                    ?.let { json ->
                        runCatching {
                            AppJson.decodeFromString(McpTaskStatus.serializer(), json)
                        }.getOrNull()
                    }
                    ?: record.terminalStatus?.takeIf { it.isNotBlank() }?.let { wire ->
                        cachedStatus(record.taskId, wire, record.createdAt)
                    }
                entries[record.key] = Entry(
                    taskId = record.taskId,
                    internalId = record.internalId,
                    createdAt = record.createdAt,
                    expiresAt = record.expiresAt,
                    terminalStatus = restoredTerminal,
                )
            }
        }
    }

    /**
     * M17-02 residual: a startup read failure must stay fail-closed, but later entries retry the
     * load once storage is readable again instead of pinning a permanent null binding.
     */
    private fun ensureLoaded() {
        if (loadError == null) return
        synchronized(lock) {
            if (loadError == null) return
            try {
                restoreEntriesLocked(persistence.loadAll())
                pruneLocked(clock())
                loadError = null
            } catch (t: Throwable) {
                loadError = t
                throw McpIdempotencyPersistenceException("读取幂等记录失败", t)
            }
        }
    }

    private fun normalizeKey(key: String?): String? =
        key?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Production entry point: reserves the preferred external task id persistently BEFORE calling
     * [submit]; a submit returning no task id (Busy/Error/QueueFull before side effects) releases
     * the reservation so a later retry can run, while a crash/exception after side-effect start
     * keeps the persisted task id and never allows a duplicate execution.
     */
    fun <T> runReserved(
        key: String?,
        submit: (preferredTaskId: String?) -> T,
        taskIdOf: (T) -> String?,
        findStatus: (String) -> McpTaskStatus?,
        onReuse: (taskId: String, status: McpTaskStatus) -> T,
        onUnavailable: (taskId: String) -> T,
    ): T {
        val normalized = normalizeKey(key)
        if (normalized == null) return submit(null)
        var preferredTaskId = ""
        var entry: Entry? = null
        var reuseTaskId: String? = null
        var reuseCachedTerminal: McpTaskStatus? = null
        synchronized(lock) {
            while (true) {
                ensureLoaded()
                val now = clock()
                pruneLocked(now)
                val existing = entries[normalized]
                if (existing != null) {
                    if (existing.unusableReason != null) {
                        // H5-08: fail closed immediately; never block or re-execute a broken occupancy.
                        return onUnavailable(existing.taskId)
                    }
                    if (existing.inFlight) {
                        // N4-H01: another request with the same key is inside submit (which may
                        // take TaskEngine queue locks). Wait ONLY on the idempotency monitor; no
                        // queue/engine lock is ever held here, so there is no lock-order cycle.
                        try {
                            (lock as java.lang.Object).wait(100L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return onUnavailable(existing.taskId)
                        }
                        continue
                    }
                    // M5-01: freeze only the occupancy identity under the lock; all queue/task
                    // status queries happen OUTSIDE the idempotency lock below.
                    reuseTaskId = existing.taskId
                    reuseCachedTerminal = existing.terminalStatus
                    break
                }
                val preferred = idGenerator()
                val created = Entry(
                    taskId = preferred,
                    internalId = null,
                    createdAt = now,
                    expiresAt = now + ttlMs,
                    inFlight = true,
                )
                entries[normalized] = created
                try {
                    persistence.save(created.toRecord(normalized))
                } catch (t: Throwable) {
                    entries.remove(normalized)
                    throw McpIdempotencyPersistenceException("保存幂等占用失败", t)
                }
                preferredTaskId = preferred
                entry = created
                break
            }
        }
        val frozenTaskId = reuseTaskId
        if (frozenTaskId != null) {
            if (frozenTaskId.isBlank()) return onUnavailable("")
            // M5-01: never call findStatus (TaskEngine.statusFor -> queue/db locks) under lock.
            val status = findStatus(frozenTaskId)
            if (status != null) {
                synchronized(lock) {
                    val current = entries[normalized]
                    if (current == null || current.taskId != frozenTaskId ||
                        current.inFlight || current.unusableReason != null
                    ) {
                        return onUnavailable(frozenTaskId)
                    }
                    // M10-03: compensation-pending (and any other non-terminal) status is temporary
                    // and must never be stored as a long-lived terminal; live temporary state also
                    // invalidates any stale cached failure (e.g. persisted by an older build).
                    val cacheable = status.terminal && !status.compensationPending
                    if (cacheable) {
                        if (current.terminalStatus != status) {
                            current.terminalStatus = status
                            runCatching { persistence.save(current.toRecord(normalized)) }
                        }
                    } else if (current.terminalStatus != null) {
                        current.terminalStatus = null
                        runCatching { persistence.save(current.toRecord(normalized)) }
                    }
                }
                return onReuse(frozenTaskId, status)
            }
            val cachedTerminal = reuseCachedTerminal
            if (cachedTerminal != null) return onReuse(frozenTaskId, cachedTerminal)
            return onUnavailable(frozenTaskId)
        }
        // N4-H01: submit runs OUTSIDE the idempotency lock. TaskEngine.submitMcp acquires its
        // queueLock; holding the idempotency lock across that call inverted lock order against
        // queue-drain admission (which takes the idempotency lock after releasing queue locks).
        val createdEntry = entry!!
        val result = try {
            submit(preferredTaskId)
        } catch (t: Throwable) {
            // M7-07: unify exception-failure release with the normal-failure exit. When the
            // persistent delete also fails the occupancy becomes non-replayable and the ORIGINAL
            // caller receives the same explicit unavailable receipt as waiters/retries; the
            // original exception is retained on the entry for diagnostics.
            var unavailableTaskId: String? = null
            synchronized(lock) {
                try {
                    val current = entries[normalized]
                    if (current === createdEntry) {
                        val released = releaseReservationLocked(normalized, preferredTaskId, t)
                        if (!released) {
                            unavailableTaskId = current.taskId
                                .takeIf { it.isNotBlank() } ?: preferredTaskId
                        }
                    } else if (current != null && current.unusableReason != null) {
                        unavailableTaskId = current.taskId.takeIf { it.isNotBlank() } ?: preferredTaskId
                    }
                    current?.inFlight = false
                } finally {
                    (lock as java.lang.Object).notifyAll()
                }
            }
            if (unavailableTaskId != null) return onUnavailable(unavailableTaskId!!)
            throw t
        }
        synchronized(lock) {
            try {
                val current = entries[normalized]
                val actualId = taskIdOf(result)?.takeIf { it.isNotBlank() }
                if (actualId == null) {
                    // H5-08: every final exit clears this instance's inFlight; a failed persistent
                    // delete keeps the occupancy, marks it unusable and wakes all waiters. The
                    // original caller must observe the same explicit unavailable state as waiters
                    // and retries instead of a normal business failure.
                    val released = if (current === createdEntry) {
                        releaseReservationLocked(normalized, preferredTaskId)
                    } else {
                        current == null || current.unusableReason == null
                    }
                    current?.inFlight = false
                    if (!released || current?.unusableReason != null) {
                        return onUnavailable(current?.taskId?.takeIf { it.isNotBlank() } ?: preferredTaskId)
                    }
                    return result
                }
                if (actualId != preferredTaskId && current != null && current.taskId == preferredTaskId) {
                    val updated = current.copy(taskId = actualId, inFlight = false)
                    entries[normalized] = updated
                    try {
                        persistence.save(updated.toRecord(normalized))
                    } catch (t: Throwable) {
                        current.inFlight = false
                        entries[normalized] = current
                        markUnusableLocked(current, "保存幂等任务绑定失败")
                        throw McpIdempotencyPersistenceException("保存幂等任务绑定失败", t)
                    }
                } else {
                    current?.inFlight = false
                }
                return result
            } finally {
                // H5-08: guarantee inFlight is always cleared for this instance and waiters wake.
                entries[normalized]?.takeIf { it === createdEntry || it.taskId == preferredTaskId }?.let {
                    it.inFlight = false
                }
                (lock as java.lang.Object).notifyAll()
            }
        }
    }

    /** Legacy/helper entry point kept for existing callers/tests; persistent reservation semantics. */
    fun <T> run(
        key: String?,
        submit: () -> T,
        taskIdOf: (T) -> String?,
        findStatus: (String) -> McpTaskStatus?,
        onReuse: (taskId: String, status: McpTaskStatus) -> T,
        onUnavailable: (taskId: String) -> T,
    ): T = runReserved(
        key = key,
        submit = { _ -> submit() },
        taskIdOf = taskIdOf,
        findStatus = findStatus,
        onReuse = onReuse,
        onUnavailable = onUnavailable,
    )

    private fun markUnusableLocked(entry: Entry, reason: String, cause: Throwable? = null) {
        entry.unusableReason = reason
        entry.unusableCause = cause ?: entry.unusableCause
        entry.inFlight = false
    }

    /** Internal diagnostic accessor for the preserved original failure of an unusable occupancy. */
    internal fun unusableCauseForTest(key: String?): Throwable? {
        val normalized = normalizeKey(key) ?: return null
        synchronized(lock) { return entries[normalized]?.unusableCause }
    }

    /**
     * Binds the internal run/database id to the reserved idempotency entry. Called by TaskEngine
     * admission BEFORE any workflow side effect; a persistence failure rolls the in-memory binding
     * back and throws so the admission itself rolls back without starting work.
     */
    fun bindInternalId(key: String?, externalTaskId: String, internalId: String): Boolean {
        val normalized = normalizeKey(key) ?: return false
        synchronized(lock) {
            ensureLoaded()
            val now = clock()
            pruneLocked(now)
            val entry = entries[normalized] ?: return false
            if (entry.unusableReason != null) return false
            if (now >= entry.expiresAt) return false
            if (entry.taskId != externalTaskId) return false
            if (entry.internalId == internalId) return true
            val previous = entry.internalId
            entry.internalId = internalId
            try {
                persistence.save(entry.toRecord(normalized))
            } catch (t: Throwable) {
                entry.internalId = previous
                throw McpIdempotencyPersistenceException("保存幂等内部运行 ID 失败", t)
            }
            return true
        }
    }

    /**
     * H8-01 residual: clears the internal task binding; persistence failure is surfaced (never
     * swallowed) so admission rollback can keep the pending ticket and enter compensation.
     */
    fun clearInternalId(key: String?, externalTaskId: String, internalId: String? = null) {
        val normalized = normalizeKey(key) ?: return
        ensureLoaded()
        synchronized(lock) {
            val entry = entries[normalized] ?: return
            if (entry.unusableReason != null) return
            if (entry.taskId != externalTaskId) return
            if (internalId != null && entry.internalId != internalId) return
            if (entry.internalId == null) return
            val previous = entry.internalId
            entry.internalId = null
            try {
                persistence.save(entry.toRecord(normalized))
            } catch (t: Throwable) {
                entry.internalId = previous
                throw McpIdempotencyPersistenceException("清理幂等内部运行 ID 失败", t)
            }
        }
    }

    /**
     * M10-03: invalidates a cached terminal snapshot when compensation completes/fails or the
     * data is cleared so a later reuse cannot observe a stale compensation/terminal failure.
     */
    fun invalidateTerminalStatus(key: String?, expectedTaskId: String? = null) {
        val normalized = normalizeKey(key) ?: return
        synchronized(lock) {
            val entry = entries[normalized] ?: return
            if (expectedTaskId != null && expectedTaskId.isNotBlank() && entry.taskId != expectedTaskId) return
            if (entry.terminalStatus == null) return
            entry.terminalStatus = null
            runCatching { persistence.save(entry.toRecord(normalized)) }
        }
    }

    /** Releases a failed pre-side-effect reservation so a clean retry is possible. */
    fun releaseReservation(key: String?, expectedTaskId: String?): Boolean {
        val normalized = normalizeKey(key) ?: return false
        val expected = expectedTaskId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        synchronized(lock) {
            val released = releaseReservationLocked(normalized, expected)
            entries[normalized]?.inFlight = false
            (lock as java.lang.Object).notifyAll()
            return released
        }
    }

    private fun releaseReservationLocked(
        key: String,
        expectedTaskId: String,
        cause: Throwable? = null,
    ): Boolean {
        val entry = entries[key] ?: return true
        if (entry.taskId != expectedTaskId) return false
        return try {
            persistence.delete(key)
            entries.remove(key)
            true
        } catch (deleteFailure: Throwable) {
            // Keep the reservation fail-closed: without a successful persistent delete a retry
            // could execute a second time after restart. H5-08/M7-07: mark it unusable, keep the
            // original cause for diagnostics and clear inFlight so retries fail fast.
            markUnusableLocked(entry, "删除幂等占用失败", cause ?: deleteFailure)
            false
        }
    }

    fun clear() {
        try {
            persistence.clear()
        } finally {
            synchronized(lock) { entries.clear() }
            loadError = null
        }
    }

    private fun pruneLocked(now: Long): Boolean {
        // M18-01: never persist expired-row deletes before the data epoch is confirmed.
        if (!startupWriteGate()) {
            startupPrunePending = true
            return false
        }
        if (entries.isEmpty()) {
            startupPrunePending = false
            return true
        }
        var ok = true
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.inFlight) continue
            // N4-M02/H5-08: prune strictly by the persisted absolute expiresAt (loaded from SQLite);
            // unusable entries are no longer inFlight and are pruned once their TTL expires (or
            // keep failing closed if the persistent delete still cannot complete).
            if (now >= entry.value.expiresAt) {
                try {
                    persistence.delete(entry.key)
                    iterator.remove()
                } catch (_: Throwable) {
                    // Fail closed if the expired persisted record cannot be removed.
                    ok = false
                }
            }
        }
        if (ok) startupPrunePending = false
        return ok
    }

    private fun Entry.toRecord(key: String): McpIdempotencyRecord =
        McpIdempotencyRecord(
            key = key,
            taskId = taskId,
            internalId = internalId,
            createdAt = createdAt,
            expiresAt = expiresAt,
            terminalStatus = terminalStatus?.status,
            terminalJson = terminalStatus?.let { status ->
                runCatching { AppJson.encodeToString(McpTaskStatus.serializer(), status) }.getOrNull()
            },
        )

    private fun cachedStatus(taskId: String, wireStatus: String, createdAt: Long): McpTaskStatus =
        McpTaskStatus(
            taskId = taskId,
            status = wireStatus,
            instruction = "",
            progressStep = 0,
            lastAction = null,
            app = null,
            summary = null,
            error = null,
            errorCode = null,
            cancelReason = null,
            pendingUserActionType = null,
            pendingUserMessage = null,
            stepCount = 0,
            elapsedMs = 0L,
            createdAt = createdAt,
            terminal = true,
        )
}
