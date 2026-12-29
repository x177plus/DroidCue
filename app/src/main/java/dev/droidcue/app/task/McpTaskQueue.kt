package dev.droidcue.app.task

import dev.droidcue.app.data.TaskStatus
import kotlinx.coroutines.delay

/** MCP task waiting for the single-device task lock; kept in memory only (lost on process restart). */
data class QueuedMcpTask(
    val id: String,
    val instruction: String,
    val clientName: String? = null,
    val submittedAt: Long,
    /** H2: per-task duration limit carried through queueing (MCP max_duration_ms). */
    val maxDurationMs: Long? = null,
    /** M-09: idempotency key bound to the persisted occupancy reservation for this queued task. */
    val idempotencyKey: String? = null,
)

enum class QueuedMcpTaskOutcome { CANCELLED, FAILED }

/** Bounded terminal record for a queued MCP task cancelled or failed before it could start. */
data class McpQueueTerminal(
    val task: QueuedMcpTask,
    val outcome: QueuedMcpTaskOutcome,
    val finishedAt: Long,
    val summary: String?,
    val error: String? = null,
    val errorCode: String? = null,
    val cancelReason: String? = null,
)

sealed class McpQueueState {
    data class Queued(
        val task: QueuedMcpTask,
        val position: Int,
        /** H5-03: true while this entry is the in-flight head being admitted (STARTING). */
        val starting: Boolean = false,
    ) : McpQueueState()
    data class Terminal(val terminal: McpQueueTerminal) : McpQueueState()
}

sealed class McpQueueAdmission {
    data class Queued(val taskId: String, val position: Int) : McpQueueAdmission()
    data class Busy(val activeTaskId: String) : McpQueueAdmission()
    data class QueueFull(val limit: Int) : McpQueueAdmission()
}

/**
 * H16-01: atomic cancellation outcome returned under one queue-monitor acquisition so the caller
 * never has to re-read the mutable STARTING ticket to decide how to persist the cancellation.
 */
sealed class McpQueueCancelOutcome {
    data object NotFound : McpQueueCancelOutcome()
    data class Waiting(val task: QueuedMcpTask) : McpQueueCancelOutcome()
    data class Starting(val task: QueuedMcpTask) : McpQueueCancelOutcome()
    data object StartingCommitted : McpQueueCancelOutcome()

    val cancelled: Boolean
        get() = this is Waiting || this is Starting
}

sealed class McpQueueStart {
    data class Started(val taskId: String) : McpQueueStart()
    data class Busy(val activeTaskId: String) : McpQueueStart()
    data class Cancelled(
        val taskId: String? = null,
        val message: String = "任务已在启动前取消",
        val cancelReason: String = "cancelled_before_start",
    ) : McpQueueStart()
    data class Error(val message: String) : McpQueueStart()
    /** H19-03: clear transaction undecided; keep the head as queued work for retry. */
    data object Retry : McpQueueStart()
}

/** Pure MCP queue admission/limit policy shared by TaskEngine and JVM tests. */
object McpQueuePolicy {
    const val DEFAULT_LIMIT = 3
    const val MAX_LIMIT = 10

    fun effectiveLimit(raw: Int): Int = raw.coerceIn(0, MAX_LIMIT)

    fun admit(
        queue: McpTaskQueue,
        task: QueuedMcpTask,
        rawLimit: Int,
        activeTaskId: String,
    ): McpQueueAdmission {
        val limit = effectiveLimit(rawLimit)
        if (limit <= 0) return McpQueueAdmission.Busy(activeTaskId)
        val position = queue.enqueue(task, limit) ?: return McpQueueAdmission.QueueFull(limit)
        return McpQueueAdmission.Queued(task.id, position)
    }
}

/**
 * FIFO queue for MCP submissions waiting behind the device-wide task lock.
 *
 * Thread-safe on its own; TaskEngine additionally serializes drain/cancel so a queued task can
 * never race with cancellation while it is being started. Terminal records and id redirects are
 * bounded in memory so `statusFor`/`stop_task` keep working for cancelled/failed/redirected tasks
 * without writing `queued` rows to the database.
 */
class McpTaskQueue(
    private val terminalTtlMs: Long = 30 * 60_000L,
    private val terminalCapacity: Int = 64,
    private val redirectTtlMs: Long = 24 * 3600_000L,
    private val redirectCapacity: Int = 64,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * M-09: persistent external t_* <-> internal r_* aliases. In-memory redirects stay a bounded
     * cache; capacity pruning/TTL expiry/process restart fall back to this store.
     */
    private val aliasStore: McpTaskAliasStore = InMemoryMcpTaskAliasStore(),
) {
    private val queue = ArrayDeque<QueuedMcpTask>()
    private data class StartingEntry(
        val task: QueuedMcpTask,
        val generation: Long,
        var cancelRequested: Boolean = false,
        var committed: Boolean = false,
        /** M12-04: a CANCELLED terminal was already published for this ticket (may be pruned). */
        var cancelTerminalPublished: Boolean = false,
    )
    /** H6-01: bumped by clear() so an old drainer ticket can never commit after a full reset. */
    private var generation: Long = 0L
    /**
     * H5-03/M5-02: the head taken out of the waiting FIFO but not yet finished admission. It stays
     * part of capacity/FIFO accounting and has a queryable STARTING state; cancellation during
     * this window is atomic with the final commit check in TaskEngine.
     */
    private var starting: StartingEntry? = null
    private val terminals = LinkedHashMap<String, McpQueueTerminal>()
    private val redirects = LinkedHashMap<String, Pair<String, Long>>()
    /** Serializes queue drainers without holding the queue monitor across task starts. */
    private val drainLock = Any()

    private fun StartingEntry.isLiveLocked(): Boolean =
        !cancelRequested && terminals[task.id]?.outcome != QueuedMcpTaskOutcome.CANCELLED

    /**
     * M10-05: only a live STARTING head occupies capacity/FIFO position. A cancelled physical
     * ticket remains in [starting] until the paused drainer calls [completeStart] so late
     * completion can still release it, but it must never keep charging the queue limit/offset.
     */
    private fun liveStartingLocked(): StartingEntry? = starting?.takeIf { it.isLiveLocked() }

    private fun totalSizeLocked(): Int = queue.size + if (liveStartingLocked() != null) 1 else 0

    @Synchronized
    fun enqueue(task: QueuedMcpTask, limit: Int): Int? {
        prune(clock())
        val total = totalSizeLocked()
        if (limit <= 0 || total >= limit) return null
        if (starting?.task?.id == task.id || queue.any { it.id == task.id } || terminals.containsKey(task.id)) return null
        queue.addLast(task)
        return total + 1
    }

    @Synchronized
    fun snapshot(): List<QueuedMcpTask> {
        val head = liveStartingLocked()?.task
        return if (head != null) listOf(head) + queue.toList() else queue.toList()
    }

    @Synchronized
    fun size(): Int = totalSizeLocked()

    @Synchronized
    fun isEmpty(): Boolean = liveStartingLocked() == null && queue.isEmpty()

    @Synchronized
    fun head(): QueuedMcpTask? {
        val current = liveStartingLocked()
        if (current != null) return current.task
        return queue.firstOrNull()
    }

    /** H5-03/M5-02/M8-02: id of the live STARTING head (cancelled starting tickets are terminal). */
    @Synchronized
    fun startingTaskId(): String? =
        starting?.takeIf { it.isLiveLocked() }?.task?.id

    /** H5-03/M5-02/M8-02: true while a live starting head or waiting queue actually owns work. */
    @Synchronized
    fun hasLiveWork(): Boolean =
        queue.isNotEmpty() || starting?.isLiveLocked() == true

    /** H9/H6-01: full reset of pending tasks, terminal history and id aliases (used by clear-all-data). */
    @Synchronized
    fun clear() {
        clearAfterDataCleared()
        aliasStore.clear()
    }

    /**
     * H12-03: in-memory queue reset used under the data-clear write barrier after the database
     * transaction already deleted alias rows. Must not issue a second DB write that could throw
     * after the data generation was advanced.
     */
    @Synchronized
    fun clearAfterDataCleared() {
        generation++
        queue.clear()
        starting = null
        terminals.clear()
        redirects.clear()
    }

    @Synchronized
    fun stateFor(id: String, now: Long = clock()): McpQueueState? {
        prune(now)
        terminals[id]?.let { return McpQueueState.Terminal(it) }
        val current = starting
        if (current != null && current.task.id == id) {
            // M10-05 residual: a cancelled physical STARTING ticket is never a live STARTING
            // queue entry. Once its terminal record TTL expired it is unqueryable (null), matching
            // size/isEmpty/snapshot/startingTaskId; the ticket stays only for late completeStart check.
            if (current.isLiveLocked()) {
                return McpQueueState.Queued(current.task, position = 1, starting = true)
            }
            return null
        }
        val index = queue.indexOfFirst { it.id == id }
        // L6-01/M10-05: waiting positions share the live STARTING occupancy offset with enqueue().
        val offset = if (liveStartingLocked() != null) 2 else 1
        if (index >= 0) return McpQueueState.Queued(queue[index], index + offset, starting = false)
        return null
    }

    /**
     * H16-01: atomically cancel a queue entry and return both the result and the ORIGINAL ticket
     * kind under the same monitor acquisition. Callers must base persistence decisions only on
     * this frozen outcome, never on a later `starting`/`isStartingTicket` re-read.
     */
    @Synchronized
    fun cancelQueuedTicket(
        id: String,
        source: String,
        summary: String,
        now: Long = clock(),
    ): McpQueueCancelOutcome {
        val current = starting
        if (current != null && current.task.id == id) {
            if (current.committed) return McpQueueCancelOutcome.StartingCommitted
            if (!current.cancelRequested) {
                current.cancelRequested = true
                recordTerminalLocked(
                    McpQueueTerminal(
                        task = current.task,
                        outcome = QueuedMcpTaskOutcome.CANCELLED,
                        finishedAt = now,
                        summary = summary,
                        cancelReason = source,
                    ),
                    now,
                )
                current.cancelTerminalPublished = true
            }
            return McpQueueCancelOutcome.Starting(current.task)
        }
        val index = queue.indexOfFirst { it.id == id }
        if (index < 0) return McpQueueCancelOutcome.NotFound
        val task = queue.removeAt(index)
        recordTerminalLocked(
            McpQueueTerminal(
                task = task,
                outcome = QueuedMcpTaskOutcome.CANCELLED,
                finishedAt = now,
                summary = summary,
                cancelReason = source,
            ),
            now,
        )
        return McpQueueCancelOutcome.Waiting(task)
    }

    /** Removes a still-queued task and records it as cancelled so status stays queryable. */
    @Synchronized
    fun cancelQueued(
        id: String,
        source: String,
        summary: String,
        now: Long = clock(),
    ): Boolean = cancelQueuedTicket(id, source, summary, now).cancelled

    /**
     * M16-01: cache an alias that was already persisted atomically by the database transaction;
     * this only updates the bounded in-memory redirect table (no second DB write).
     */
    @Synchronized
    fun rememberPersistedAlias(externalId: String, internalId: String, now: Long = clock()) {
        if (externalId.isBlank() || externalId == internalId) return
        prune(now)
        redirects[externalId] = internalId to now
        trimLocked()
    }

    /** Maps a queued task id to the actual runner id when an automation instruction starts a workflow. */
    @Synchronized
    fun recordRedirect(queuedId: String, startedId: String, now: Long = clock()) {
        if (queuedId == startedId) return
        prune(now)
        // Persist FIRST: a failed alias write must not leave a memory-only redirect that makes the
        // caller believe admission succeeded (N3-H01).
        aliasStore.saveAlias(queuedId, startedId, now)
        redirects[queuedId] = startedId to now
        trimLocked()
    }

    /** N3-H01: persist the alias before side effects, then update the bounded memory cache. */
    @Synchronized
    fun persistAlias(externalId: String, internalId: String, now: Long = clock()) {
        if (externalId.isBlank() || externalId == internalId) return
        prune(now)
        aliasStore.saveAlias(externalId, internalId, now)
        redirects[externalId] = internalId to now
        trimLocked()
    }

    @Synchronized
    fun deleteAlias(externalId: String) {
        if (externalId.isBlank()) return
        redirects.remove(externalId)
        aliasStore.deleteAlias(externalId)
    }

    @Synchronized
    fun redirectTarget(id: String, now: Long = clock()): String? {
        prune(now)
        return redirects[id]?.first ?: aliasStore.resolveInternalId(id)
    }

    /** M9: reverse lookup so a redirected running instance can report its stable external id. */
    @Synchronized
    fun externalIdFor(internalId: String, now: Long = clock()): String? {
        prune(now)
        return redirects.entries.firstOrNull { it.value.first == internalId }?.key
            ?: aliasStore.resolveExternalId(internalId)
    }

    /**
     * N4-H01 two-phase dequeue: under the queue monitor only take/mark the head. The caller MUST
     * release all locks, run the start logic (which may take idempotency locks), and then call
     * [completeStart]. A throwing or busy start never leaves the task silently lost.
     */
    fun takeNextForStart(isDeviceIdle: () -> Boolean): QueuedMcpTask? {
        if (!isDeviceIdle()) return null
        return synchronized(this) {
            prune(clock())
            if (starting != null) return null
            val next = queue.removeFirstOrNull() ?: return null
            starting = StartingEntry(next, generation)
            next
        }
    }

    /**
     * H5-03/H6-01: atomically confirms the exact STARTING instance (task + queue generation) still
     * exists, was not cancelled and commits its launch. Missing/mismatched instances are rejected.
     */
    fun tryCommitStart(id: String): Boolean = synchronized(this) {
        val current = starting ?: return false
        if (current.generation != generation) return false
        if (current.task.id != id) return false
        if (current.cancelRequested) return false
        current.committed = true
        true
    }

    /** H5-03: true when a cancel request was recorded for this STARTING instance. */
    @Synchronized
    fun isStartCancelled(id: String): Boolean = starting?.let { it.task.id == id && it.cancelRequested } == true

    /** H14-01: true while a physical STARTING head (cancelled or live) still matches [id]. */
    @Synchronized
    fun isStartingTicket(id: String): Boolean = starting?.task?.id == id

    /**
     * H6-01/H7-02: the exact STARTING ticket is still live in the current queue generation.
     * A full reset()/clear(), cancel request or completed start makes this false.
     */
    @Synchronized
    fun isStarting(id: String): Boolean {
        val current = starting ?: return false
        return current.task.id == id && current.generation == generation && !current.cancelRequested
    }

    /** Completes a [takeNextForStart] outcome. @return true when a task actually started. */
    fun completeStart(
        task: QueuedMcpTask,
        result: McpQueueStart,
        now: Long = clock(),
    ): Boolean = synchronized(this) {
        val current = starting
        val isStarting = current != null && current.task.id == task.id && current.generation == generation
        if (current != null && current.task.id == task.id && current.generation != generation) {
            // H6-01: stale ticket from before clear() must never alter the current generation.
            return false
        }
        if (!isStarting) {
            if (current != null && current.task.id != task.id) return false
            // H6-01: cleared/missing STARTING instance: never accept a start or requeue, and never
            // resurrect terminal history after a full reset.
            if (result !is McpQueueStart.Started && terminals[task.id]?.outcome == QueuedMcpTaskOutcome.CANCELLED) {
                prune(now)
                trimLocked()
                return false
            }
            return false
        }
        val cancelled = current!!.cancelRequested || result is McpQueueStart.Cancelled ||
            terminals[task.id]?.outcome == QueuedMcpTaskOutcome.CANCELLED
        val cancelTerminalAlreadyPublished = current!!.cancelTerminalPublished
        val cancelSource = (result as? McpQueueStart.Cancelled)?.cancelReason
            ?: "cancelled_before_start"
        starting = null
        if (cancelled) {
            // H5-03: a cancelled STARTING instance is closed as CANCELLED and never starts/requeues.
            // M12-04: if the CANCELLED terminal was already published and later pruned by TTL,
            // late completeStart only releases the physical ticket; it never recreates a terminal
            // with a new timestamp/cancel source or resets the TTL.
            if (terminals[task.id] == null && !cancelTerminalAlreadyPublished) {
                recordTerminalLocked(
                    McpQueueTerminal(
                        task = task,
                        outcome = QueuedMcpTaskOutcome.CANCELLED,
                        finishedAt = now,
                        summary = "任务已在启动前取消",
                        cancelReason = cancelSource,
                    ),
                    now,
                )
            } else {
                prune(now)
                trimLocked()
            }
            return false
        }
        when (result) {
            is McpQueueStart.Started -> {
                if (result.taskId != task.id) {
                    // TaskEngine persists the alias BEFORE starting side effects. Only persist
                    // here when a direct queue caller did not; never requeue on alias failure.
                    val alreadyPersisted = runCatching {
                        aliasStore.resolveInternalId(task.id)
                    }.getOrNull() == result.taskId
                    if (!alreadyPersisted) {
                        runCatching { aliasStore.saveAlias(task.id, result.taskId, now) }
                    }
                    redirects[task.id] = result.taskId to now
                }
                trimLocked()
                true
            }
            is McpQueueStart.Busy -> {
                // No side effect occurred; restore the head for the next idle event. Capacity
                // accounting already included the STARTING entry, so this never overfills.
                queue.addFirst(task)
                false
            }
            McpQueueStart.Retry -> {
                // H19-03: clear freeze/unavailable is provisional; preserve the original work item
                // at the head (no FAILED terminal, no loss when clear later fails).
                queue.addFirst(task)
                false
            }
            is McpQueueStart.Cancelled -> false
            is McpQueueStart.Error -> {
                recordTerminalLocked(
                    McpQueueTerminal(
                        task = task,
                        outcome = QueuedMcpTaskOutcome.FAILED,
                        finishedAt = now,
                        summary = result.message,
                        error = result.message,
                        errorCode = START_FAILED_CODE,
                    ),
                    now,
                )
                false
            }
        }
    }

    /**
     * Starts queued tasks in FIFO order while the device is idle. The queue monitor is held only
     * for take/complete; [start] runs outside every queue/idempotency lock pair (N4-H01).
     */
    fun drain(
        isDeviceIdle: () -> Boolean,
        start: (QueuedMcpTask) -> McpQueueStart,
    ): Int {
        var started = 0
        synchronized(drainLock) {
            var attempts = 0
            while (attempts < DRAIN_ATTEMPT_CAP) {
                if (!isDeviceIdle()) break
                val head = takeNextForStart(isDeviceIdle) ?: break
                attempts++
                val result = try {
                    start(head)
                } catch (t: Throwable) {
                    McpQueueStart.Error("启动失败：${t.message ?: t.javaClass.simpleName}")
                }
                if (completeStart(head, result)) started++
                when (result) {
                    is McpQueueStart.Started -> if (!isDeviceIdle()) break
                    is McpQueueStart.Busy -> break
                    is McpQueueStart.Cancelled -> break
                    McpQueueStart.Retry -> break
                    is McpQueueStart.Error -> if (!isDeviceIdle()) break
                }
            }
        }
        return started
    }

    private fun recordTerminalLocked(terminal: McpQueueTerminal, now: Long) {
        prune(now)
        terminals[terminal.task.id] = terminal
        trimLocked()
    }

    private fun trimLocked() {
        while (terminals.size > terminalCapacity) {
            val oldest = terminals.keys.firstOrNull() ?: break
            terminals.remove(oldest)
        }
        while (redirects.size > redirectCapacity) {
            val oldest = redirects.keys.firstOrNull() ?: break
            redirects.remove(oldest)
        }
    }

    private fun prune(now: Long) {
        if (terminals.isNotEmpty()) {
            val iterator = terminals.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (now - entry.value.finishedAt > terminalTtlMs) iterator.remove()
            }
        }
        if (redirects.isNotEmpty()) {
            val iterator = redirects.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (now - entry.value.second > redirectTtlMs) iterator.remove()
            }
        }
    }

    /**
     * H5-03: terminal records for cancelled/failed STARTING entries must stay queryable for the
     * normal terminal TTL; the generic prune above already handles them.
     */
    private fun pruneStartingIfDone(now: Long) {
        val current = starting ?: return
        if (current.committed) return
        prune(now)
    }

    companion object {
        const val START_FAILED_CODE = "start_failed"
        private const val DRAIN_ATTEMPT_CAP = 64
    }
}

/** Maps in-memory queue state to the MCP task status object (same shape as running/DB tasks). */
object McpQueueStatusMapper {
    fun toStatus(state: McpQueueState, now: Long = System.currentTimeMillis()): McpTaskStatus = when (state) {
        is McpQueueState.Queued -> McpTaskStatus(
            taskId = state.task.id,
            status = TaskStatus.QUEUED.wire,
            instruction = state.task.instruction,
            progressStep = 0,
            lastAction = if (state.starting) "正在启动（第 ${state.position} 位）" else "排队中（第 ${state.position} 位）",
            app = null,
            summary = null,
            error = null,
            errorCode = null,
            cancelReason = null,
            pendingUserActionType = null,
            pendingUserMessage = null,
            stepCount = 0,
            elapsedMs = (now - state.task.submittedAt).coerceAtLeast(0),
            createdAt = state.task.submittedAt,
            terminal = false,
        )
        is McpQueueState.Terminal -> {
            val terminal = state.terminal
            val cancelled = terminal.outcome == QueuedMcpTaskOutcome.CANCELLED
            McpTaskStatus(
                taskId = terminal.task.id,
                status = if (cancelled) TaskStatus.CANCELLED.wire else TaskStatus.FAILED.wire,
                instruction = terminal.task.instruction,
                progressStep = 0,
                lastAction = terminal.summary ?: terminal.error ?: if (cancelled) "已取消" else "启动失败",
                app = null,
                summary = terminal.summary,
                error = terminal.error,
                errorCode = terminal.errorCode,
                cancelReason = terminal.cancelReason,
                pendingUserActionType = null,
                pendingUserMessage = null,
                stepCount = 0,
                elapsedMs = (terminal.finishedAt - terminal.task.submittedAt).coerceAtLeast(0),
                createdAt = terminal.task.submittedAt,
                terminal = true,
            )
        }
    }
}

/**
 * Polls a task status until terminal or deadline. Queued tasks are not terminal, so long-polling
 * keeps waiting while they wait for the device lock.
 */
suspend fun awaitMcpTaskStatus(
    taskId: String?,
    waitSeconds: Int,
    currentTaskId: () -> String?,
    latestStoredTaskId: () -> String?,
    statusFor: (String?) -> McpTaskStatus?,
    pollIntervalMs: Long = 200L,
    clock: () -> Long = System::currentTimeMillis,
    sleep: suspend (Long) -> Unit = { delay(it) },
): McpTaskStatus? {
    val id = taskId?.takeIf { it.isNotBlank() } ?: currentTaskId() ?: latestStoredTaskId() ?: return null
    val deadline = clock() + waitSeconds.coerceIn(0, 30) * 1000L
    var status = statusFor(id)
    while (status != null && !status.terminal && clock() < deadline) {
        sleep(pollIntervalMs)
        status = statusFor(id)
    }
    return status
}
