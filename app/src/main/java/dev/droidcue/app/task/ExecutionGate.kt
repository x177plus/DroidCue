package dev.droidcue.app.task

/** Full-device single-task lock shared by app tasks, MCP, voice, workflows and Gemini Live. */
class ExecutionGate {
    @Volatile
    var owner: String? = null
        private set

    /**
     * Unified idle notification: invoked after a successful owner-checked release, covering every
     * release path (TaskEngine, WorkflowRunner, RealtimeSessionManager, failed startup rollbacks).
     */
    @Volatile
    var onReleased: ((String) -> Unit)? = null

    /** Test hook: runs after owner is cleared and before beforeNotify/onReleased (race interleavings). */
    @Volatile
    internal var afterOwnerClearHook: ((String) -> Unit)? = null

    /**
     * M5-09/M6-01: instance ids created by THIS process. Startup recovery retries (after an initial
     * listing failure) exclude these so an in-process task/run can never be terminalized as an
     * old-process orphan, while rows left by a previous process are still recovered.
     */
    private val processLock = Any()
    private val processTaskIds = LinkedHashSet<String>()
    private val processRunIds = LinkedHashSet<String>()

    private fun rememberProcessId(set: LinkedHashSet<String>, id: String) {
        if (id.isBlank()) return
        set.add(id)
        while (set.size > PROCESS_INSTANCE_LIMIT) {
            val iterator = set.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    fun registerProcessTask(id: String) = synchronized(processLock) { rememberProcessId(processTaskIds, id) }

    fun registerProcessRun(id: String) = synchronized(processLock) { rememberProcessId(processRunIds, id) }

    fun isProcessTask(id: String): Boolean = synchronized(processLock) { id in processTaskIds }

    fun isProcessRun(id: String): Boolean = synchronized(processLock) { id in processRunIds }

    @Synchronized
    fun tryAcquire(id: String): Boolean {
        if (owner != null) return false
        owner = id
        return true
    }

    @Synchronized
    fun isHeld(): Boolean = owner != null

    /**
     * Releases the gate only if [id] still owns it. [beforeNotify] runs after the lock is cleared
     * but before the unified [onReleased] listener, so callers can finalize observers/deferred
     * work before the MCP queue is notified.
     */
    fun release(id: String, beforeNotify: (() -> Unit)? = null) {
        val released = synchronized(this) {
            if (owner == id) {
                owner = null
                true
            } else {
                false
            }
        }
        if (!released) return
        afterOwnerClearHook?.let { hook -> runCatching { hook(id) } }
        beforeNotify?.let { runCatching { it() } }
        onReleased?.let { listener -> runCatching { listener(id) } }
    }

    /**
     * Runs a startup block after ownership was acquired; any failure rolls the owner back and
     * rethrows. Ensures a failed first persistence / launch step never strands the shared gate.
     */
    fun <T> runOwned(id: String, block: () -> T): T = try {
        block()
    } catch (e: Throwable) {
        release(id)
        throw e
    }

    private companion object {
        const val PROCESS_INSTANCE_LIMIT = 2048
    }
}

/**
 * Pure admission checks for the mutually exclusive executors (Tasks, Workflows, MCP via TaskEngine,
 * phone live instructions, web live instructions and Gemini Live). Keeping these checks in one
 * place ensures the exclusion works in both directions.
 */
object LiveEntryPolicy {
    fun conflictForRealtime(
        taskBusy: Boolean,
        workflowActive: Boolean,
        phoneLive: Boolean,
        webLiveActive: Boolean,
        confirmationPending: Boolean,
        executionGateHeld: Boolean,
        dictationActive: Boolean = false,
    ): String? = when {
        taskBusy || workflowActive || executionGateHeld -> "当前有任务或实时会话正在进行，请先结束后再开启实时会话"
        phoneLive || webLiveActive -> "当前有实时指令会话正在进行，请先结束后再开启实时会话"
        dictationActive -> "当前正在语音听写或语音确认，请先结束后再开启实时会话"
        confirmationPending -> "当前有待确认的操作，请先处理后再开启实时会话"
        else -> null
    }

    fun conflictForPhoneLive(realtimeActive: Boolean, webLiveActive: Boolean): String? = when {
        realtimeActive -> "Gemini 实时会话正在进行，请先停止后再开启实时指令"
        webLiveActive -> "网页正在实时指令中，请先在网页停止实时指令"
        else -> null
    }

    fun conflictForWebLive(realtimeActive: Boolean, phoneLive: Boolean, dictationActive: Boolean = false): String? = when {
        realtimeActive -> "手机正在 Gemini 实时会话中，请先在手机停止实时会话"
        phoneLive -> "手机正在实时指令中，请先在手机停止实时指令"
        dictationActive -> "手机正在语音听写中，请先结束听写"
        else -> null
    }

    fun conflictForDictation(realtimeActive: Boolean, webLiveActive: Boolean, phoneLive: Boolean): String? = when {
        realtimeActive -> "Gemini 实时会话正在使用麦克风，请先停止后再听写"
        phoneLive -> "实时指令正在使用麦克风，请先停止后再听写"
        webLiveActive -> "网页实时指令正在使用麦克风，请先停止后再听写"
        else -> null
    }
}
