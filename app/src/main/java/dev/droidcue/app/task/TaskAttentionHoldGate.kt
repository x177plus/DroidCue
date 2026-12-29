package dev.droidcue.app.task

/**
 * N-M01: coordinates terminal state publication, NEEDS_USER/take-over MCP pause flags and user
 * dismissal with a task instance token. A user dismissal atomically clears the hold and records
 * the dismissed task id so later post-publish steps (DB save / service finish / delayed finalize)
 * can never re-arm the hold for an already dismissed task.
 */
internal class TaskAttentionHoldGate {
    private val lock = Any()
    private var holdPaused = false
    private var holdTaskId: String? = null
    private var publishedTaskId: String? = null
    private var publishedToken: Long = 0L
    private var dismissedTaskId: String? = null
    private var counter: Long = 0L

    /** Test hook simulating an async delay between terminal publish and hold installation. */
    @Volatile
    internal var beforeHoldInstallHook: (() -> Unit)? = null

    data class TerminalToken(val taskId: String, val token: Long)

    fun beginTerminal(taskId: String): TerminalToken = synchronized(lock) {
        counter++
        publishedTaskId = taskId
        publishedToken = counter
        TerminalToken(taskId, counter)
    }

    fun isDismissed(taskId: String): Boolean = synchronized(lock) { dismissedTaskId == taskId }

    /**
     * Installs the attention hold only when this exact terminal instance was not dismissed in the
     * meantime. Returns false when dismissed or superseded (caller then leaves the queue drainable).
     */
    fun installHold(token: TerminalToken, requiresHold: Boolean): Boolean {
        if (!requiresHold) return true
        beforeHoldInstallHook?.let { runCatching { it() } }
        return synchronized(lock) {
            if (dismissedTaskId == token.taskId) return@synchronized false
            if (publishedTaskId != token.taskId || publishedToken != token.token) return@synchronized false
            holdPaused = true
            holdTaskId = token.taskId
            true
        }
    }

    /** User dismisses the terminal task: records the dismissed id and clears its hold atomically. */
    fun dismiss(taskId: String): Boolean = synchronized(lock) {
        dismissedTaskId = taskId
        if (holdTaskId == null || holdTaskId == taskId) {
            holdPaused = false
            holdTaskId = null
        }
        true
    }

    fun isPaused(): Boolean = synchronized(lock) { holdPaused }

    fun heldTaskId(): String? = synchronized(lock) { holdTaskId }

    /**
     * Clears only the hold flags (new non-MCP task / explicit user clear); keeps dismissed ids.
     * N3-M01: bumping the published token invalidates every older terminal token so an old
     * automation finish callback can never install its hold after a newer task started.
     */
    fun clearHold() {
        synchronized(lock) {
            holdPaused = false
            holdTaskId = null
            publishedTaskId = null
            publishedToken++
        }
    }

    /** N3-M01: invalidates all earlier terminal tokens when any new task instance starts. */
    fun invalidateTerminalTokens() {
        synchronized(lock) {
            publishedTaskId = null
            publishedToken++
        }
    }

    fun reset() {
        synchronized(lock) {
            holdPaused = false
            holdTaskId = null
            publishedTaskId = null
            publishedToken = 0L
            dismissedTaskId = null
            counter = 0L
        }
    }
}

/**
 * N-M02: binds append-instruction checks, per-instance extra buffers and terminal transitions to
 * one active task instance. All state mutations that read/modify `_current` or instruction buffers
 * run under [withLock]; [commitAppend] re-validates the exact active instance inside the lock.
 */
internal class TaskInstanceBinding {
    private val lock = Any()
    private var activeId: String? = null
    private var generation: Long = 0L
    private var activeJob: kotlinx.coroutines.Job? = null
    private var jobTaskId: String? = null
    private val extraInstructions = ArrayDeque<String>()

    /** Test hook executed BEFORE acquiring the lock to reproduce finish/start interleavings. */
    @Volatile
    internal var beforeAppendLock: (() -> Unit)? = null

    fun <T> withLock(block: () -> T): T = synchronized(lock) { block() }

    fun activeTaskId(): String? = synchronized(lock) { activeId }

    fun start(taskId: String, setup: () -> Unit = {}) {
        synchronized(lock) {
            generation++
            activeId = taskId
            activeJob = null
            jobTaskId = null
            extraInstructions.clear()
            setup()
        }
    }

    /** Attaches the exact coroutine Job owned by [taskId] (per-instance cancellation, N3-M02). */
    fun attachJob(taskId: String, job: kotlinx.coroutines.Job): Boolean = synchronized(lock) {
        if (activeId != taskId) return@synchronized false
        activeJob = job
        jobTaskId = taskId
        true
    }

    fun jobFor(taskId: String): kotlinx.coroutines.Job? = synchronized(lock) {
        if (activeId == taskId && jobTaskId == taskId) activeJob else null
    }

    fun clearJob(taskId: String) {
        synchronized(lock) {
            if (jobTaskId == taskId) {
                activeJob = null
                jobTaskId = null
            }
        }
    }

    /** Ends [taskId] while running [publish] under the same lock; false if it is no longer active. */
    fun <T> finish(taskId: String, publish: () -> T): T? {
        return synchronized(lock) {
            if (activeId != taskId) return@synchronized null
            val result = publish()
            activeId = null
            if (jobTaskId == taskId) {
                activeJob = null
                jobTaskId = null
            }
            extraInstructions.clear()
            result
        }
    }

    fun <T> ifActive(taskId: String, block: () -> T): T? = synchronized(lock) {
        if (activeId == taskId) block() else null
    }

    fun appendExtra(taskId: String, text: String): Boolean = synchronized(lock) {
        if (activeId != taskId) return@synchronized false
        extraInstructions.addLast(text)
        true
    }

    fun consumeExtra(taskId: String): String? = synchronized(lock) {
        if (activeId != taskId) null else extraInstructions.removeFirstOrNull()
    }

    /**
     * N-M02: runs [action] only if [taskId] is still the active instance. The hook lets tests
     * deterministically interleave another task finishing/starting before the commit.
     */
    fun <T> commitAppend(taskId: String, action: () -> T): T? {
        beforeAppendLock?.let { runCatching { it() } }
        return synchronized(lock) {
            if (activeId != taskId) null else action()
        }
    }

    fun clearExtras() {
        synchronized(lock) { extraInstructions.clear() }
    }
}

/**
 * N3-M02: validates the exact active task instance under [TaskInstanceBinding]'s real lock and
 * freezes its Job + confirmation instance before any later cancellation. A late unlock then only
 * cancels those frozen objects; a newer task B (job/confirmation/run id) is never touched.
 */
internal class TaskCancellationController(
    private val binding: TaskInstanceBinding,
    private val confirmationManager: ConfirmationManager,
    private val currentState: () -> ActiveTaskState?,
    private val markCancelling: (ActiveTaskState, String) -> Unit,
    private val cancelJob: (kotlinx.coroutines.Job?) -> Unit,
    private val cancelWorkflow: (expectedTaskId: String, source: String) -> Unit,
    /** M6-02: receives the exact cancelling instance id so stale updates can be dropped. */
    private val onServiceUpdate: (expectedTaskId: String, source: String) -> Unit,
) {
    /** Test hook simulating A finishing / B starting between validation and cancellation actions. */
    @Volatile
    internal var afterValidationHook: (() -> Unit)? = null

    fun cancelExact(expectedId: String, source: String): Boolean {
        var frozenJob: kotlinx.coroutines.Job? = null
        var frozenConfirmationInstanceId: String? = null
        var workflowTask = false
        val validated = binding.withLock {
            val cur = currentState()
            if (cur == null || cur.id != expectedId || !cur.isActive) return@withLock false
            markCancelling(cur, source)
            frozenJob = binding.jobFor(expectedId)
            frozenConfirmationInstanceId = confirmationManager.pending.value
                ?.takeIf { it.taskId == expectedId }
                ?.instanceId
            workflowTask = cur.workflowId != null
            true
        }
        if (!validated) return false
        afterValidationHook?.let { runCatching { it() } }
        // Only exact A-owned confirmation instances/requests are cancelled; a newer B request has
        // a different instance id/taskId and stays pending.
        confirmationManager.cancelForTask(expectedId)
        frozenConfirmationInstanceId?.let { confirmationManager.cancelInstance(it) }
        if (workflowTask) {
            cancelWorkflow(expectedId, source)
        } else {
            cancelJob(frozenJob)
        }
        onServiceUpdate(expectedId, source)
        return true
    }
}
