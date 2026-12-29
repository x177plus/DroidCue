package dev.droidcue.app.realtime

/**
 * Pure coordinator for Live tool-call ownership, connection/session generations and the snapshot
 * version that was actually advertised to the model.
 *
 * - Every WebSocket connection gets a new connection generation; listeners capture their immutable
 *   session/connection generation and pass it to enqueue/cancel/outcome updates so a late callback
 *   from an old connection can never pollute a new connection's queue or confirmations (H2/M8).
 * - Tool calls bind to the exact snapshot version the model echoed back; a late outcome from an
 *   older snapshot never overwrites a newer advertised snapshot (H3).
 * - Active calls and completed history are separated: queued/executing/awaiting-confirmation and
 *   cancelled-but-unconsumed ids can NEVER be evicted by bounded history trimming. Resource budgets
 *   reject oversized batches/active sets instead of silently forgetting live calls.
 */
class LiveCallCoordinator {
    data class QueuedBatch(
        val sessionGeneration: Long,
        val connectionGeneration: Long,
        val sessionId: String,
        val calls: List<RealtimeToolCall>,
        val snapshot: LiveScreenSnapshot?,
    )

    sealed interface EnqueueResult {
        data class Accepted(val batch: QueuedBatch) : EnqueueResult
        data class Rejected(val reason: String, val detail: String) : EnqueueResult
    }

    private val lock = Any()
    /** Process-unique prefix so a session id can never collide after process restart (M5). */
    private val sessionPrefix: String = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
    private var sessionGeneration = 0L
    private var connectionGeneration = 0L
    private var sessionId: String = ""
    private var advertisedSnapshot: LiveScreenSnapshot? = null
    /** In-flight ids (enqueued, not yet completed/cancelled-consumed). Never evicted. */
    private val activeCallIds = LinkedHashSet<String>()
    /** Subset of active ids whose cancellation arrived and has not been consumed yet. Never evicted. */
    private val cancelledActiveIds = LinkedHashSet<String>()
    /** Bounded completed history for duplicate-call rejection. */
    private val completedCallIds = LinkedHashSet<String>()
    /** Bounded cancellations for ids not currently active (e.g. cancellation before enqueue). */
    private val orphanCancelledIds = LinkedHashSet<String>()

    fun startSession(): Long = synchronized(lock) {
        sessionGeneration++
        connectionGeneration++
        sessionId = "live-$sessionPrefix-$sessionGeneration"
        advertisedSnapshot = null
        activeCallIds.clear()
        cancelledActiveIds.clear()
        completedCallIds.clear()
        orphanCancelledIds.clear()
        connectionGeneration
    }

    fun endSession() = synchronized(lock) {
        sessionGeneration++
        connectionGeneration++
        advertisedSnapshot = null
        activeCallIds.clear()
        cancelledActiveIds.clear()
        completedCallIds.clear()
        orphanCancelledIds.clear()
    }

    /** Opens a new WebSocket connection for [session]. Returns the new connection generation. */
    fun openConnection(session: Long): Long {
        synchronized(lock) {
            if (session != sessionGeneration) return connectionGeneration
            connectionGeneration++
            // A new WebSocket is a fresh server session with its own call ids.
            activeCallIds.clear()
            cancelledActiveIds.clear()
            completedCallIds.clear()
            orphanCancelledIds.clear()
            advertisedSnapshot = null
            return connectionGeneration
        }
    }

    /** Disconnect/timeout: invalidates all queued calls and the advertised snapshot. */
    fun closeConnection() = synchronized(lock) {
        connectionGeneration++
        advertisedSnapshot = null
        activeCallIds.clear()
        cancelledActiveIds.clear()
        orphanCancelledIds.clear()
    }

    /**
     * Generation-aware disconnect: only closes when the caller's connection is still the current
     * one, so a stale disconnect callback can never invalidate a newly opened connection.
     */
    fun closeConnection(session: Long, connection: Long): Boolean = synchronized(lock) {
        if (session != sessionGeneration || connection != connectionGeneration) return false
        connectionGeneration++
        advertisedSnapshot = null
        activeCallIds.clear()
        cancelledActiveIds.clear()
        orphanCancelledIds.clear()
        true
    }

    fun currentSessionGeneration(): Long = synchronized(lock) { sessionGeneration }
    fun currentConnectionGeneration(): Long = synchronized(lock) { connectionGeneration }
    fun currentSessionId(): String = synchronized(lock) { sessionId }

    fun isCurrent(session: Long, connection: Long): Boolean = synchronized(lock) {
        session == sessionGeneration && connection == connectionGeneration
    }

    fun updateAdvertisedSnapshot(session: Long, connection: Long, snapshot: LiveScreenSnapshot?) =
        synchronized(lock) {
            if (session == sessionGeneration && connection == connectionGeneration) {
                advertisedSnapshot = snapshot
            }
        }

    fun clearAdvertisedSnapshot() = synchronized(lock) { advertisedSnapshot = null }

    fun advertisedSnapshot(): LiveScreenSnapshot? = synchronized(lock) { advertisedSnapshot }

    /**
     * Registers calls received from the connection identified by [session]/[connection], dropping
     * duplicates/blank ids and rejecting batches that exceed the resource budget. Returns a
     * detailed result so the manager can notify/reject without silently forgetting active calls.
     */
    fun tryEnqueue(calls: List<RealtimeToolCall>, session: Long, connection: Long): EnqueueResult =
        synchronized(lock) {
            if (session != sessionGeneration || connection != connectionGeneration) {
                return EnqueueResult.Rejected("stale_connection", "连接已失效，旧调用未入队")
            }
            if (calls.size > MAX_BATCH_CALLS) {
                return EnqueueResult.Rejected(
                    "batch_too_large",
                    "单次工具调用数量超过上限（${calls.size} > $MAX_BATCH_CALLS），已拒绝本批次",
                )
            }
            if (calls.any { utf8Bytes(it.id) > MAX_CALL_ID_CHARS || it.name.length > MAX_CALL_NAME_CHARS }) {
                return EnqueueResult.Rejected("invalid_identifier", "工具调用标识超过大小限制，已拒绝本批次")
            }
            // Count calls that would become newly active (ignore blanks/duplicates already tracked).
            val candidates = LinkedHashSet<String>()
            var candidateBytes = 0L
            calls.forEach { call ->
                val id = call.id
                if (id.isBlank()) return@forEach
                if (id in activeCallIds || id in completedCallIds || id in candidates) return@forEach
                candidates += id
                candidateBytes += utf8Bytes(id)
            }
            if (candidateBytes > MAX_BATCH_ID_BYTES) {
                return EnqueueResult.Rejected("batch_too_large", "单批工具调用标识总大小超过限制，已拒绝本批次")
            }
            if (activeCallIds.size + candidates.size > MAX_ACTIVE_CALLS) {
                return EnqueueResult.Rejected(
                    "active_budget_exhausted",
                    "未完成的工具调用过多，已拒绝本批次以避免丢失调用状态",
                )
            }
            val accepted = mutableListOf<RealtimeToolCall>()
            calls.forEach { call ->
                val id = call.id
                if (id.isBlank()) return@forEach
                if (id in activeCallIds || id in completedCallIds) return@forEach
                if (!activeCallIds.add(id)) return@forEach
                if (orphanCancelledIds.remove(id)) cancelledActiveIds += id
                accepted += call
            }
            if (accepted.isEmpty()) {
                return EnqueueResult.Rejected("duplicate_or_empty", "重复或无效的工具调用已被忽略")
            }
            EnqueueResult.Accepted(
                QueuedBatch(
                    sessionGeneration = session,
                    connectionGeneration = connection,
                    sessionId = sessionId,
                    calls = accepted,
                    snapshot = advertisedSnapshot,
                ),
            )
        }

    /** Backwards-compatible nullable form bound to the current generation. */
    fun enqueue(calls: List<RealtimeToolCall>, session: Long, connection: Long): QueuedBatch? =
        (tryEnqueue(calls, session, connection) as? EnqueueResult.Accepted)?.batch

    fun enqueue(calls: List<RealtimeToolCall>): QueuedBatch? {
        val (session, connection) = synchronized(lock) { sessionGeneration to connectionGeneration }
        return enqueue(calls, session, connection)
    }

    /**
     * Marks ids as cancelled. Active ids are remembered in the non-evictable active cancellation
     * set until the worker consumes the call; ids not yet active go to a bounded orphan set.
     */
    fun cancel(ids: List<String>, session: Long, connection: Long): Set<String> = synchronized(lock) {
        if (session != sessionGeneration || connection != connectionGeneration) return emptySet()
        val added = linkedSetOf<String>()
        ids.forEach { id ->
            if (id.isBlank()) return@forEach
            if (id in activeCallIds) {
                if (cancelledActiveIds.add(id)) added += id
            } else if (id !in completedCallIds) {
                if (addBounded(orphanCancelledIds, id)) added += id
            }
        }
        added
    }

    fun cancel(ids: List<String>): Set<String> {
        val (session, connection) = synchronized(lock) { sessionGeneration to connectionGeneration }
        return cancel(ids, session, connection)
    }

    fun isCallCancelled(id: String): Boolean = synchronized(lock) {
        id in cancelledActiveIds || id in orphanCancelledIds
    }

    /** Legacy un-scoped completion (tests/helpers only); production uses the generation-scoped form. */
    fun completeCall(id: String) = synchronized(lock) {
        if (id.isBlank()) return
        activeCallIds.remove(id)
        cancelledActiveIds.remove(id)
        if (id !in completedCallIds) addBounded(completedCallIds, id)
    }

    fun completeBatch(ids: Iterable<String>) = synchronized(lock) {
        ids.forEach { id ->
            if (id.isBlank()) return@forEach
            activeCallIds.remove(id)
            cancelledActiveIds.remove(id)
            if (id !in completedCallIds) addBounded(completedCallIds, id)
        }
    }

    /**
     * Generation-scoped completion (H11/M8): a late worker from an old session/connection must
     * never delete a same-id call that belongs to the new generation.
     */
    fun completeCall(session: Long, connection: Long, id: String): Boolean = synchronized(lock) {
        if (session != sessionGeneration || connection != connectionGeneration) return false
        if (id.isBlank()) return false
        activeCallIds.remove(id)
        cancelledActiveIds.remove(id)
        if (id !in completedCallIds) addBounded(completedCallIds, id)
        true
    }

    fun completeBatch(session: Long, connection: Long, ids: Iterable<String>): Boolean = synchronized(lock) {
        if (session != sessionGeneration || connection != connectionGeneration) return false
        ids.forEach { id ->
            if (id.isBlank()) return@forEach
            activeCallIds.remove(id)
            cancelledActiveIds.remove(id)
            if (id !in completedCallIds) addBounded(completedCallIds, id)
        }
        true
    }

    /**
     * Rolls back ids added by a queue-full enqueue attempt (M13): they were never delivered to the
     * worker, so they must not permanently consume the active budget or survive as cancellations.
     */
    fun rollbackEnqueue(session: Long, connection: Long, ids: Iterable<String>): Int = synchronized(lock) {
        if (session != sessionGeneration || connection != connectionGeneration) return 0
        var removed = 0
        ids.forEach { id ->
            if (id.isBlank()) return@forEach
            if (activeCallIds.remove(id)) removed++
            // M2: a cancellation that arrived before enqueue must NOT be forgotten by a queue-full
            // rollback; restore it to the orphan set so the same id can never re-acquire execution
            // eligibility within this connection lifecycle.
            if (cancelledActiveIds.remove(id)) addBounded(orphanCancelledIds, id)
        }
        removed
    }

    fun activeCallCount(): Int = synchronized(lock) { activeCallIds.size }

    /**
     * Records the snapshot returned to the model via tool responses (tool batch end). A late
     * outcome bound to an older snapshot must never overwrite a newer advertised snapshot (H3).
     */
    fun applyToolOutcomeSnapshot(
        session: Long,
        connection: Long,
        outcomeSnapshot: LiveScreenSnapshot?,
        baseSnapshotId: String? = null,
    ) = synchronized(lock) {
        if (session != sessionGeneration || connection != connectionGeneration) return
        val current = advertisedSnapshot
        if (baseSnapshotId != null && current != null &&
            current.snapshotId != baseSnapshotId && outcomeSnapshot != null &&
            outcomeSnapshot.snapshotId != current.snapshotId
        ) {
            // The model has already been shown a newer snapshot; keep it.
            return
        }
        advertisedSnapshot = outcomeSnapshot
    }

    private fun utf8Bytes(value: String): Long = value.toByteArray(Charsets.UTF_8).size.toLong()

    private fun addBounded(set: LinkedHashSet<String>, value: String): Boolean {
        if (value.toByteArray(Charsets.UTF_8).size > MAX_TRACKED_ID_BYTES) return false
        if (!set.add(value)) return false
        var bytes = set.sumOf { utf8Bytes(it) }
        while ((set.size > MAX_TRACKED_IDS || bytes > MAX_TRACKED_ID_BYTES) && set.size > 1) {
            val oldest = set.first()
            set.remove(oldest)
            bytes -= utf8Bytes(oldest)
        }
        return true
    }

    companion object {
        const val MAX_TRACKED_IDS = 512
        const val MAX_TRACKED_ID_BYTES = 64L * 1024L
        const val MAX_BATCH_CALLS = 16
        const val MAX_ACTIVE_CALLS = 128
        const val MAX_CALL_ID_CHARS = 128
        const val MAX_CALL_NAME_CHARS = 64
        const val MAX_BATCH_ID_BYTES = 16L * 1024L
    }
}


/** Pure decision used by the Live tool worker loop for each dequeued batch. */
object LiveWorkerBatchPolicy {
    enum class Action { PROCESS, DROP }

    fun decide(
        batchSessionGeneration: Long,
        workerSessionGeneration: Long,
        coordinatorSessionGeneration: Long,
        connectionCurrent: Boolean,
    ): Action = when {
        batchSessionGeneration != workerSessionGeneration -> Action.DROP
        batchSessionGeneration != coordinatorSessionGeneration -> Action.DROP
        !connectionCurrent -> Action.DROP
        else -> Action.PROCESS
    }
}
