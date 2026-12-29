package dev.droidcue.app.workflow

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.InputActionPolicy
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.TargetLookupStatus
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.AgentLoopPolicy
import dev.droidcue.app.agent.WorkflowAiRepairRunner
import dev.droidcue.app.agent.WorkflowRepairVerification
import dev.droidcue.app.agent.WorkflowRepairVerifyContext
import dev.droidcue.app.safety.WorkflowRepairIntentPolicy
import dev.droidcue.app.safety.WorkflowRepairOriginalRisk
import dev.droidcue.app.safety.WorkflowRepairRiskPolicy
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.AuditEntry
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.ManualRepeatSpec
import dev.droidcue.app.data.RunRecord
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.DeviceRelockController
import dev.droidcue.app.execution.DispatchOutcomePolicy
import dev.droidcue.app.execution.ForegroundRestorePolicy
import dev.droidcue.app.execution.NavigationWindowGate
import dev.droidcue.app.execution.NavigationWindowResult
import dev.droidcue.app.data.newId
import dev.droidcue.app.execution.RelockController
import dev.droidcue.app.execution.UnlockExecutor
import dev.droidcue.app.execution.UnlockOutcome
import dev.droidcue.app.execution.WorkflowRelockPolicy
import dev.droidcue.app.perception.SnapshotOcrEnricher
import dev.droidcue.app.safety.AuditTargetPolicy
import dev.droidcue.app.safety.ProtectedApps
import dev.droidcue.app.safety.RiskAssessment
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.safety.SwipeTargetIdentity
import dev.droidcue.app.service.TaskForegroundService
import dev.droidcue.app.task.ConfirmationChannel
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.ConfirmationSource
import dev.droidcue.app.task.DataClearBarrier
import dev.droidcue.app.task.EpochWriteOutcome
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.TaskEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ActiveRunState(
    val id: String,
    val workflowId: String,
    val workflowName: String,
    val workflowVersion: Int,
    val triggerType: String,
    val manual: ManualRepeatSpec,
    val status: TaskStatus = TaskStatus.RUNNING,
    val progress: String = "准备执行",
    val steps: List<TaskStepData> = emptyList(),
    val resultSummary: String? = null,
    val error: String? = null,
    val errorCode: String? = null,
    val cancelReason: String? = null,
    /** H-07: real side effect remains unverified; MCP/task hold waits for human confirmation. */
    val pendingVerify: Boolean = false,
    val startedAt: Long = System.currentTimeMillis(),
    val finishedAt: Long? = null,
    val outerIteration: Int = 0,
    val outerTotal: Int? = null,
    /** H5-05: monotonic per-run state generation carried on every observer/cancel notification. */
    val stateGeneration: Long = 0L,
    /** H14-03: data generation frozen when this run started; UI repair drafts carry it. */
    val dataEpoch: Long = 0L,
) {
    val isActive: Boolean get() = status == TaskStatus.RUNNING
}

sealed class RunStart {
    data class Started(val runId: String) : RunStart()
    data class Busy(val owner: String) : RunStart()
    data class Error(val message: String, val code: String? = null) : RunStart()
}

class WorkflowRunner(
    context: Context,
    private val db: AppDatabase,
    private val settingsStore: SettingsStore,
    private val safetyGate: SafetyGate,
    private val confirmationManager: ConfirmationManager,
    private val executionGate: ExecutionGate,
    private val unlockExecutor: UnlockExecutor,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val snapshotOcr: SnapshotOcrEnricher? = null,
    private val relockController: RelockController = DeviceRelockController(context),
    private val repairRunner: WorkflowAiRepairRunner? = null,
    /** Monotonic clock (elapsedRealtime domain); injectable for deadline-origin tests. */
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
    /** H-11: injectable wait primitive so replay timing can be tested without real sleeps. */
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val appContext = context.applicationContext
    private val _current = MutableStateFlow<ActiveRunState?>(null)
    val current: StateFlow<ActiveRunState?> = _current.asStateFlow()

    private val steps = mutableListOf<TaskStepData>()
    private val stepsLock = Any()
    /** Protects run identity/Job/current-state transitions against stale cancel/finalize races. */
    private val stateLock = Any()
    @Volatile private var cancelRequested = false
    @Volatile private var cancelReason: String? = null
    private var runJob: Job? = null
    private var runRecord: RunRecord? = null
    private var stateObserver: ((ActiveRunState) -> Unit)? = null
    private var finishedObserver: ((ActiveRunState) -> Unit)? = null
    private var cancelledPublishObserver: ((String, String) -> Unit)? = null
    private var cancelledPublishAbortObserver: ((String) -> Unit)? = null
    private var stateGenerationCounter: Long = 0L
    private val observerNotifyLock = Any()
    private var lastNotifiedRunId: String? = null
    private var lastNotifiedGeneration: Long = 0L
    /** H5-05 test hook: runs after cancel snapshots the cancelling state before notifying. */
    @Volatile
    internal var afterCancelObserverSnapshotHook: (() -> Unit)? = null
    /** H19-01 test hook: objective state is ordered under observerNotifyLock, callback not entered yet. */
    @Volatile
    internal var afterStateObserverOrderingLockHook: (() -> Unit)? = null
    /** M5-03 test hook: runs after terminal publish while the execution gate is still held. */
    @Volatile
    internal var beforeGateReleaseHook: (() -> Unit)? = null
    private val repairState = WorkflowFallbackState()
    /** H-07: dispatched-but-unverified facts scoped by step path for this run. */
    private val pendingDispatches = PendingDispatchState()
    /** B2/阻断3: intent + live-scene risk accumulated for the step currently executing. */
    private var stepOriginalRiskForFallback: dev.droidcue.app.safety.WorkflowRepairOriginalRisk =
        dev.droidcue.app.safety.WorkflowRepairOriginalRisk()
    /** H6: after an AI repair completes, subsequent deterministic steps must still respect the
     * earliest absolute policy/task deadline (never resume past it). */
    private var postRepairDeadlineElapsedMs: Long? = null
    @Volatile private var runStartedElapsed: Long = 0L
    private var runBudget: WorkflowRunBudget = WorkflowRunBudget(null)
    /** H8-03: shared TaskEngine data-clear generation barrier for every workflow DB write. */
    @Volatile private var dataWriteEpochProvider: (() -> Long)? = null
    @Volatile private var dataWriteBarrier: ((Long, () -> Unit) -> EpochWriteOutcome)? = null
    /** H18-01/H18-02: waits for an in-progress clear attempt to settle / reports freeze. */
    @Volatile private var dataClearSettle: () -> Boolean = { true }
    @Volatile private var dataClearFrozenProvider: () -> Boolean = { false }
    @Volatile private var runDataEpoch: Long = 0L
    /**
     * L-01: terminal run records whose persistence returned UNAVAILABLE are retained and retried
     * (independent scheduled runs have no TaskEngine onFinished second-chance persist), so a
     * provisional clear freeze / transient epoch failure never leaves the DB row RUNNING after the
     * in-memory terminal state was published. Keyed by run id, each carries its own frozen epoch.
     */
    private data class PendingTerminalSave(val record: RunRecord, val dataEpoch: Long)
    private val pendingTerminalLock = Any()
    private val pendingTerminalSaves = LinkedHashMap<String, PendingTerminalSave>()
    @Volatile private var terminalRetryJob: Job? = null
    /**
     * L-1 test hook: runs after the retry job cleared its own reference under pendingTerminalLock
     * and before the coroutine returns (the former exit-registration race window).
     */
    @Volatile internal var afterTerminalRetryExitHook: (() -> Unit)? = null
    /** H8-03 test hooks: invoked outside the write barrier right before the DB mutation. */
    @Volatile internal var beforeRunSaveHook: (() -> Unit)? = null
    @Volatile internal var beforeFinalizeSaveHook: (() -> Unit)? = null
    @Volatile internal var beforeAuditWriteHook: (() -> Unit)? = null
    /**
     * M10-01 test hook: runs after the preliminary generation read and before the atomic
     * generation-check + finish() notification publish under the shared barrier.
     */
    @Volatile internal var afterWorkflowGenerationReadHook: (() -> Unit)? = null

    /**
     * Optional hook fired after finalize releases the execution gate (wired by AppContainer to
     * TaskEngine.requestMcpQueueDrain). Null in tests/unwired setups is a no-op.
     */
    @Volatile
    var onRunFinalized: (() -> Unit)? = null

    /** Lets TaskEngine resume paused MCP dequeue after the user dismisses a take_over/needs_user run. */
    @Volatile
    var onDismissed: (() -> Unit)? = null

    /** Test hook: runs immediately before the execution-gate check (race interleavings). */
    @Volatile
    internal var beforeGateCheckHook: (() -> Unit)? = null

    val isActive: Boolean get() = _current.value?.isActive == true

    /**
     * H8-03: wires this runner's writes to TaskEngine's unified dataClearEpoch + dataWriteLock
     * barrier. Every DB write (runs/run_steps/audit_logs) captures the run's epoch and is rejected
     * when clear-all-data advanced it.
     */
    internal fun attachDataWriteBarrier(
        currentEpoch: () -> Long,
        write: (Long, () -> Unit) -> EpochWriteOutcome,
        awaitSettle: () -> Boolean = { true },
        isFrozen: () -> Boolean = { false },
    ) {
        dataWriteEpochProvider = currentEpoch
        dataWriteBarrier = write
        dataClearSettle = awaitSettle
        dataClearFrozenProvider = isFrozen
    }

    /**
     * H18-02: existing run writes wait for an in-progress clear attempt to settle before deciding
     * against the final generation (clear failure -> persist; cleared -> reject).
     */
    private fun awaitClearSettleLoop(): Boolean {
        while (dataClearFrozenProvider()) {
            if (!dataClearSettle()) return false
        }
        return !dataClearFrozenProvider()
    }

    /**
     * H19-03: a provisional clear freeze is waited out and retried; only a confirmed
     * generation change (STALE) permits discarding old work. UNAVAILABLE keeps the caller
     * fail-closed without pretending the data was cleared.
     */
    private fun writeWorkflowDataOutcome(
        epoch: Long = runDataEpoch,
        block: () -> Unit,
    ): EpochWriteOutcome {
        val barrier = dataWriteBarrier
        if (barrier == null) {
            if (!awaitClearSettleLoop()) return EpochWriteOutcome.UNAVAILABLE
            return try {
                block()
                EpochWriteOutcome.WRITTEN
            } catch (t: Throwable) {
                throw t
            }
        }
        // L-01: no 6s (600x10ms) RETRY ceiling; a provisional clear freeze is waited out until
        // the barrier confirms WRITTEN/STALE or reports UNAVAILABLE (then compensation retries).
        while (true) {
            if (!awaitClearSettleLoop()) return EpochWriteOutcome.UNAVAILABLE
            val outcome = try {
                barrier(epoch, block)
            } catch (t: Throwable) {
                throw t
            }
            when (outcome) {
                EpochWriteOutcome.WRITTEN, EpochWriteOutcome.STALE, EpochWriteOutcome.UNAVAILABLE ->
                    return outcome
                EpochWriteOutcome.RETRY -> {
                    val slept = runCatching { Thread.sleep(10L) }
                    if (slept.isFailure) {
                        Thread.currentThread().interrupt()
                        return EpochWriteOutcome.UNAVAILABLE
                    }
                }
            }
        }
    }

    private fun clearPendingTerminalSave(runId: String) {
        synchronized(pendingTerminalLock) { pendingTerminalSaves.remove(runId) }
    }

    private fun registerPendingTerminalSave(record: RunRecord, epoch: Long) {
        synchronized(pendingTerminalLock) {
            pendingTerminalSaves[record.id] = PendingTerminalSave(record, epoch)
            if (terminalRetryJob?.isActive == true) return
            terminalRetryJob = scope.launch {
                val self = kotlin.coroutines.coroutineContext[Job]
                var backoffMs = 50L
                var delayNext = true
                while (true) {
                    if (delayNext) delay(backoffMs)
                    val batch = synchronized(pendingTerminalLock) {
                        if (pendingTerminalSaves.isEmpty()) {
                            // L-1: clear the job reference atomically with the empty check so a
                            // record registered during job exit always starts a new retry job.
                            if (terminalRetryJob === self) terminalRetryJob = null
                            null
                        } else {
                            pendingTerminalSaves.values.toList()
                        }
                    }
                    if (batch == null) {
                        afterTerminalRetryExitHook?.let { runCatching { it() } }
                        return@launch
                    }
                    var remaining = false
                    for (pending in batch) {
                        val outcome = runCatching {
                            writeWorkflowDataOutcome(pending.dataEpoch) { db.saveRun(pending.record) }
                        }.getOrDefault(EpochWriteOutcome.UNAVAILABLE)
                        if (outcome == EpochWriteOutcome.WRITTEN || outcome == EpochWriteOutcome.STALE) {
                            clearPendingTerminalSave(pending.record.id)
                        } else {
                            remaining = true
                        }
                    }
                    if (remaining) {
                        // L-1: bounded exponential backoff instead of a tight 50ms spin while the
                        // persistence generation/barrier is unavailable.
                        backoffMs = (backoffMs * 2).coerceAtMost(1_000L)
                        delayNext = true
                    } else {
                        backoffMs = 50L
                        delayNext = false
                    }
                }
            }
        }
    }

    /** Returns false only when the captured data generation was cleared before the write. */
    private fun writeWorkflowData(block: () -> Unit): Boolean =
        writeWorkflowDataOutcome(block = block) == EpochWriteOutcome.WRITTEN

    private fun workflowGenerationCurrent(): Boolean {
        if (dataClearFrozenProvider() && !awaitClearSettleLoop()) return false
        if (dataClearFrozenProvider()) return false
        val provider = dataWriteEpochProvider ?: return true
        return provider() == runDataEpoch
    }

    fun run(
        workflow: WorkflowDefinition,
        manualRun: ManualRepeatSpec = ManualRepeatSpec(),
        triggerType: String = "manual",
        recordRun: Boolean = true,
        onState: ((ActiveRunState) -> Unit)? = null,
        onFinished: ((ActiveRunState) -> Unit)? = null,
        maxDurationMs: Long? = null,
        /** H-03: MCP-only admission re-check evaluated AFTER acquiring the execution lock. */
        mcpAdmissionCheck: (() -> String?)? = null,
        /** H-02/N3-H01: preallocated internal run id so persistence happens before side effects. */
        preferredRunId: String? = null,
        /**
         * H5-03: evaluated after the execution lock + admission check, after the initial state was
         * offered to the observer. False means the STARTING ticket was cancelled and the run must
         * abort without launching any job/device action.
         */
        initialStateAccepted: (() -> Boolean)? = null,
        /**
         * H10-01: data-clear generation frozen by the submission entry BEFORE reading the persisted
         * workflow definition. The runner never re-reads the current generation for this run.
         */
        dataEpoch: Long? = null,
        /**
         * H17-03: invoked before the runner publishes a terminal CANCELLED state so automation can
         * establish same-instance persistent cancellation protection first.
         */
        onCancelledPublishPrepared: ((runId: String, source: String) -> Unit)? = null,
        onCancelledPublishAborted: ((runId: String) -> Unit)? = null,
    ): RunStart {
        if (dataEpoch != null) {
            // H18-01: wait for an active clear attempt to settle before judging the frozen epoch.
            if (!awaitClearSettleLoop()) {
                return RunStart.Error("数据已清除，流程未启动", "data_cleared")
            }
        }
        val frozenDataEpoch = dataEpoch ?: dataWriteEpochProvider?.invoke() ?: 0L
        if (dataEpoch != null) {
            val providerNow = dataWriteEpochProvider
            if (providerNow != null && providerNow() != frozenDataEpoch) {
                return RunStart.Error("数据已清除，流程未启动", "data_cleared")
            }
        }
        val service = DroidCueAccessibilityService.instance
        if (service == null || !service.isConnected()) {
            return RunStart.Error("无障碍服务未连接，请先在设置中开启 DroidCue 屏幕操作", "no_accessibility")
        }
        val validation = WorkflowValidator.validate(workflow)
        if (validation.isNotEmpty()) {
            return RunStart.Error(validation.joinToString("；"), "invalid_workflow")
        }
        beforeGateCheckHook?.let { runCatching { it() } }
        if (executionGate.isHeld()) {
            return RunStart.Busy(executionGate.owner.orEmpty())
        }
        val locked = unlockExecutor.isLocked()
        if (locked) {
            val canAutoUnlock = triggerType == "schedule" && workflow.policy.allowLockedRun
            if (!canAutoUnlock) {
                val msg = if (triggerType == "schedule") {
                    "手机处于锁屏状态，且该流程未开启「锁屏时自动解锁」，本次跳过"
                } else {
                    "手机处于锁屏状态，请先解锁后再执行；手动执行不会调用自动解锁"
                }
                return RunStart.Error(msg, "device_locked")
            }
        }
        val runId = preferredRunId?.takeIf { it.isNotBlank() } ?: newId("r")
        when (val admission = WorkflowStartAdmission.acquireAndAdmit(executionGate, "run:$runId", mcpAdmissionCheck)) {
            is WorkflowStartAdmission.Result.Busy -> return RunStart.Busy(admission.blocker)
            is WorkflowStartAdmission.Result.Acquired -> Unit
        }
        // H10-01: verify the frozen generation again after acquiring the execution right and
        // BEFORE the first state publish / run row; a cleared request can never re-acquire the
        // new generation or publish into the cleared store.
        runDataEpoch = frozenDataEpoch
        val epochProviderNow = dataWriteEpochProvider
        if (!awaitClearSettleLoop() || (epochProviderNow != null && epochProviderNow() != runDataEpoch)) {
            executionGate.release("run:$runId")
            return RunStart.Error("数据已清除，流程未启动", "data_cleared")
        }
        // M5-09/M6-01: register this process-owned run id so a delayed startup-recovery retry
        // never terminalizes an in-process run as an old-process orphan.
        executionGate.registerProcessRun(runId)
        val now = System.currentTimeMillis()
        synchronized(stepsLock) { steps.clear() }
        cancelRequested = false
        cancelReason = null
        repairState.reset()
        pendingDispatches.reset()
        postRepairDeadlineElapsedMs = null
        // H-02: ONE run-start clock sample feeds both the run budget and every derived deadline.
        val runClock = WorkflowRunClock.begin(elapsedClock, maxDurationMs)
        runStartedElapsed = runClock.startedAtElapsedMs
        runBudget = runClock.budget
        val effectiveTrigger = when {
            manualRun.mode != "once" -> "manual_repeat"
            else -> triggerType
        }
        val initial = ActiveRunState(
            id = runId,
            workflowId = workflow.id,
            workflowName = workflow.name,
            workflowVersion = workflow.version,
            triggerType = effectiveTrigger,
            manual = manualRun,
            startedAt = now,
            outerTotal = when (manualRun.mode) {
                "count" -> manualRun.count
                "until" -> manualRun.maxIterations
                else -> 1
            },
            dataEpoch = runDataEpoch,
        )
        stateObserver = onState
        finishedObserver = onFinished
        cancelledPublishObserver = onCancelledPublishPrepared
        cancelledPublishAbortObserver = onCancelledPublishAborted
        synchronized(stateLock) {
            stateGenerationCounter = 0L
            lastNotifiedRunId = null
            lastNotifiedGeneration = 0L
        }
        synchronized(observerNotifyLock) {
            lastNotifiedRunId = null
            lastNotifiedGeneration = 0L
        }
        runRecord = if (recordRun) {
            RunRecord(
                id = runId,
                workflowId = workflow.id,
                workflowVersion = workflow.version,
                workflowName = workflow.name,
                triggerType = effectiveTrigger,
                status = TaskStatus.RUNNING,
                startedAt = now,
            )
        } else {
            null
        }
        publishState(initial)
        if (initialStateAccepted?.invoke() == false) {
            // H5-03: the observer rejected the initial bind (STARTING cancelled); undo everything
            // before launching a job or touching the device.
            synchronized(stateLock) {
                if (_current.value?.id == runId) _current.value = null
                runJob = null
                runRecord = null
                stateObserver = null
                finishedObserver = null
                lastNotifiedRunId = null
                lastNotifiedGeneration = 0L
            }
            executionGate.release("run:$runId")
            return RunStart.Error("任务已在启动前取消", "cancelled_before_start")
        }
        try {
            runRecord?.let { record ->
                beforeRunSaveHook?.let { runCatching { it() } }
                val writeOutcome = writeWorkflowDataOutcome { db.saveRun(record) }
                if (writeOutcome != EpochWriteOutcome.WRITTEN) {
                    // H19-03: only a confirmed clear (STALE) discards the run; a transient
                    // unavailable/frozen state must not be reported as data-cleared.
                    synchronized(stateLock) {
                        if (_current.value?.id == runId) _current.value = null
                        runJob = null
                        runRecord = null
                        stateObserver = null
                        finishedObserver = null
                        lastNotifiedRunId = null
                        lastNotifiedGeneration = 0L
                    }
                    executionGate.release("run:$runId")
                    return if (writeOutcome == EpochWriteOutcome.STALE) {
                        RunStart.Error("数据已清除，流程未启动", "data_cleared")
                    } else {
                        RunStart.Error("数据代次不可用，流程未启动", "data_unavailable")
                    }
                }
            }
            if (!workflowGenerationCurrent()) {
                // H10-01: clear-all-data landed after the initial save/publish; never start the
                // foreground service or launch device actions for the cleared generation.
                synchronized(stateLock) {
                    if (_current.value?.id == runId) _current.value = null
                    runJob = null
                    runRecord = null
                    stateObserver = null
                    finishedObserver = null
                    lastNotifiedRunId = null
                    lastNotifiedGeneration = 0L
                }
                executionGate.release("run:$runId")
                return RunStart.Error("数据已清除，流程未启动", "data_cleared")
            }
            // H18-01: actual launch permission (foreground service start) is taken inside the
            // shared clear barrier; a clear that began concurrently never starts this run.
            var launched = false
            while (!launched) {
                if (!workflowGenerationCurrent()) {
                    synchronized(stateLock) {
                        if (_current.value?.id == runId) _current.value = null
                        runJob = null
                        runRecord = null
                        stateObserver = null
                        finishedObserver = null
                        lastNotifiedRunId = null
                        lastNotifiedGeneration = 0L
                    }
                    executionGate.release("run:$runId")
                    return RunStart.Error("数据已清除，流程未启动", "data_cleared")
                }
                val launchOutcome = writeWorkflowDataOutcome {
                    TaskForegroundService.start(
                        appContext,
                        "DroidCue · 流程 ${workflow.name}",
                        if (locked) "准备解锁" else "准备执行",
                        ownerId = runId,
                    )
                    launched = true
                }
                if (launchOutcome != EpochWriteOutcome.WRITTEN) {
                    synchronized(stateLock) {
                        if (_current.value?.id == runId) _current.value = null
                        runJob = null
                        runRecord = null
                        stateObserver = null
                        finishedObserver = null
                        lastNotifiedRunId = null
                        lastNotifiedGeneration = 0L
                    }
                    executionGate.release("run:$runId")
                    return if (launchOutcome == EpochWriteOutcome.STALE) {
                        RunStart.Error("数据已清除，流程未启动", "data_cleared")
                    } else {
                        RunStart.Error("数据代次不可用，流程未启动", "data_unavailable")
                    }
                }
            }
            val startedJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                executeRun(workflow, manualRun, effectiveTrigger, locked, runId)
            }
            synchronized(stateLock) {
                val latest = _current.value
                if (latest != null && latest.id == runId && latest.isActive) {
                    runJob = startedJob
                }
            }
        } catch (e: Throwable) {
            // M32: release the gate and reset state when startup persistence/launch fails.
            synchronized(stateLock) {
                runJob = null
                runRecord = null
                stateObserver = null
                finishedObserver = null
                _current.value = null
            }
            executionGate.release("run:$runId")
            return RunStart.Error("启动流程失败：${e.message ?: "未知错误"}")
        }
        return RunStart.Started(runId)
    }

    /**
     * N3-M02: cancels only the exact expected run id (when supplied) and freezes the target Job +
     * confirmation instance before any unlock, so a finished run's cancellation can never cancel a
     * newer queued/started run or its confirmation.
     */
    fun cancel(source: String, expectedRunId: String? = null): Boolean {
        val frozen: Triple<ActiveRunState, Job?, String?>
        val cancelSnapshot: ActiveRunState
        synchronized(stateLock) {
            val current = _current.value ?: return false
            if (!current.isActive) return false
            if (expectedRunId != null && current.id != expectedRunId) return false
            cancelRequested = true
            cancelReason = source
            val job = runJob
            val pendingInstanceId = confirmationManager.pending.value
                ?.takeIf { it.taskId == current.id || it.taskId.isBlank() }
                ?.instanceId
            stateGenerationCounter++
            cancelSnapshot = current.copy(
                progress = "正在终止…",
                cancelReason = source,
                stateGeneration = stateGenerationCounter,
            )
            _current.value = cancelSnapshot
            frozen = Triple(current, job, pendingInstanceId)
        }
        val target = frozen.first
        // Per-task cancellation: never touch a confirmation already owned by another task.
        confirmationManager.cancelForTask(target.id)
        frozen.third?.let { confirmationManager.cancelInstance(it) }
        auditCancelObserved(target.id, source, cancelSnapshot)
        // M6-02: bound to the exact run id; a late cancel update after B took over is dropped.
        TaskForegroundService.update(
            appContext,
            "DroidCue · 正在终止",
            TaskEngine.cancelReasonLabel(source),
            ownerId = target.id,
        )
        frozen.second?.cancel()
        return true
    }

    private fun auditCancelObserved(runId: String, source: String, snapshot: ActiveRunState) {
        val observer = synchronized(stateLock) {
            if (_current.value?.id != runId) return
            stateObserver
        }
        // H5-05 test hook: lets a test finish the run after the cancel snapshot/observer capture.
        afterCancelObserverSnapshotHook?.let { runCatching { it() } }
        // H5-05: generation-ordered delivery; a late cancel notification is dropped when the run
        // already published a newer/terminal state (never re-activates a finished instance).
        notifyStateObserver(observer, snapshot)
    }

    fun dismissCurrent() {
        val current = _current.value ?: return
        if (!current.isActive) {
            synchronized(stateLock) {
                if (_current.value?.id == current.id && !_current.value!!.isActive) {
                    // Bump the generation so a stale cancel snapshot can never be delivered as current.
                    stateGenerationCounter++
                    _current.value = null
                }
            }
            onDismissed?.let { runCatching { it() } }
        }
    }

    /**
     * M16-02: clear-all-data revokes every old-generation run state before the data epoch advances.
     * The old terminal hold (take_over/pendingVerify) must never block the new generation's MCP
     * tasks, and the old run must never be shown/consumed by UI after the clear.
     */
    fun invalidateForDataClear() {
        var revokedId: String? = null
        var jobToCancel: Job? = null
        synchronized(stateLock) {
            val current = _current.value ?: return
            revokedId = current.id
            jobToCancel = runJob
            cancelRequested = true
            cancelReason = "data_cleared"
            stateGenerationCounter++
            _current.value = null
            runJob = null
            runRecord = null
            stateObserver = null
            finishedObserver = null
            cancelledPublishObserver = null
            cancelledPublishAbortObserver = null
            lastNotifiedRunId = null
            lastNotifiedGeneration = 0L
        }
        // H19-01/H19-02: clear success revokes an active (even independent scheduled) run's
        // permit and Job directly; never synchronously notify an observer that may be waiting for
        // the clear transaction to settle.
        revokedId?.takeIf { it.isNotBlank() }?.let { id ->
            runCatching { confirmationManager.cancelForTask(id) }
        }
        runCatching { jobToCancel?.cancel() }
        // H17-01: clear-specific invalidation never triggers normal dismissal/scheduling
        // callbacks (onDismissed would re-enter queue drain against still-alive old queues).
    }

    /**
     * H19-01: dedicated clear cancellation that revokes run permission + Job without entering the
     * synchronous observer callback path (which may be waiting on the clear transaction).
     */
    internal fun revokeForDataClear(expectedRunId: String? = null) {
        var revokedId: String? = null
        var jobToCancel: Job? = null
        synchronized(stateLock) {
            val current = _current.value ?: return
            if (expectedRunId != null && current.id != expectedRunId) return
            cancelRequested = true
            cancelReason = "data_cleared"
            revokedId = current.id
            jobToCancel = runJob
            stateGenerationCounter++
            _current.value = current.copy(
                progress = "正在终止…",
                cancelReason = "data_cleared",
                stateGeneration = stateGenerationCounter,
            )
        }
        revokedId?.takeIf { it.isNotBlank() }?.let { id ->
            runCatching { confirmationManager.cancelForTask(id) }
        }
        runCatching { jobToCancel?.cancel() }
    }

    fun confirmApprove(): Boolean = withPending { request ->
        confirmationManager.approve(ConfirmationChannel.PHONE_DIALOG, request.instanceId, request.requestId, request.sessionId)
    }

    fun confirmDeny(): Boolean = withPending { request ->
        confirmationManager.deny(ConfirmationChannel.PHONE_DIALOG, request.instanceId, request.requestId, request.sessionId)
    }

    fun confirmTakeOver(): Boolean = withPending { request ->
        confirmationManager.takeOver(ConfirmationChannel.PHONE_DIALOG, request.instanceId, request.requestId, request.sessionId)
    }

    private inline fun withPending(block: (dev.droidcue.app.task.ConfirmationRequest) -> Boolean): Boolean {
        val pending = confirmationManager.pending.value ?: return false
        return block(pending)
    }

    private data class TerminalOutcome(
        val status: TaskStatus,
        val summary: String?,
        val errorCode: String?,
        val cancelReason: String?,
        val pendingVerify: Boolean = false,
    )

    private fun budgetExpired(): Boolean = runBudget.expired()
    private fun budgetRemainingMs(): Long = runBudget.remainingMs()
    private fun budgetTimeoutMessage(): String = runBudget.timeoutMessage()
    private fun withPendingHint(message: String, pending: Boolean): String =
        if (pending && !message.contains("人工核实")) "$message；已派发的动作可能已生效，请人工核实" else message
    private fun timeoutFailure(pending: Boolean = false): ExecutionResult.Failed =
        ExecutionResult.Failed(withPendingHint(budgetTimeoutMessage(), pending), "timeout", pendingVerify = pending)
    private fun timeoutStep(dispatched: Boolean = false): StepOutcome.Failure =
        StepOutcome.Failure("timeout", budgetTimeoutMessage(), dispatched = dispatched, stage = if (dispatched) "post_dispatch" else "pre_dispatch")

    /** H5-07/M8-01: one earliest-absolute-deadline resolver shared by every deadline terminal path. */
    private fun deadlineOutcomeNow(
        blockDeadlineElapsedMs: Long?,
        blockTimeoutCode: String = "repeat_timeout",
        blockTimeoutMessage: String = "重复块超时",
        localDeadlineElapsedMs: Long? = null,
        localTimeoutCode: String = "local_timeout",
        localTimeoutMessage: String = "等待超时",
    ): WorkflowDeadlineOutcome? = WorkflowFallbackPolicy.resolveDeadlineOutcome(
        nowElapsedMs = elapsedClock(),
        taskDeadlineElapsedMs = runBudget.deadlineElapsedMs,
        taskTimeoutMessage = budgetTimeoutMessage(),
        blockDeadlineElapsedMs = blockDeadlineElapsedMs,
        blockTimeoutCode = blockTimeoutCode,
        blockTimeoutMessage = blockTimeoutMessage,
        repairDeadlineElapsedMs = postRepairDeadlineElapsedMs,
        repairTimeoutMessage = "AI 修复后超过剩余流程时长上限，已停止",
        localDeadlineElapsedMs = localDeadlineElapsedMs,
        localTimeoutCode = localTimeoutCode,
        localTimeoutMessage = localTimeoutMessage,
    )

    /** M8-01: true when the local wait deadline is strictly earlier than every outer source. */
    private fun isLocalDeadlineEarliest(localDeadlineElapsedMs: Long, blockDeadlineElapsedMs: Long?): Boolean {
        runBudget.deadlineElapsedMs?.let { if (localDeadlineElapsedMs >= it) return false }
        blockDeadlineElapsedMs?.let { if (localDeadlineElapsedMs >= it) return false }
        postRepairDeadlineElapsedMs?.let { if (localDeadlineElapsedMs >= it) return false }
        return true
    }

    /** H5-07: deadline failure preserving dispatched-but-unverified state on every exit path. */
    private fun deadlineFailureWithPending(
        pending: Boolean,
        blockDeadlineElapsedMs: Long?,
        blockTimeoutCode: String = "repeat_timeout",
        blockTimeoutMessage: String = "重复块超时",
    ): ExecutionResult.Failed? {
        val outcome = deadlineOutcomeNow(blockDeadlineElapsedMs, blockTimeoutCode, blockTimeoutMessage)
            ?: return null
        return ExecutionResult.Failed(
            withPendingHint(outcome.message, pending),
            outcome.code,
            pendingVerify = pending,
        )
    }

    private fun postRepairDeadlineExpired(): Boolean =
        postRepairDeadlineElapsedMs?.let { elapsedClock() >= it } == true

    /** H6/H8: combined remaining time of run budget, block deadline and post-repair policy deadline. */
    private fun deadlineRemainingMs(blockDeadlineElapsedMs: Long?): Long {
        val now = elapsedClock()
        val blockRemaining = blockDeadlineElapsedMs?.let { (it - now).coerceAtLeast(0L) } ?: Long.MAX_VALUE
        val postRepairRemaining = postRepairDeadlineElapsedMs
            ?.let { (it - now).coerceAtLeast(0L) }
            ?: Long.MAX_VALUE
        return minOf(runBudget.remainingMs(), blockRemaining, postRepairRemaining)
    }

    private fun deadlineExpired(blockDeadlineElapsedMs: Long?): Boolean =
        budgetExpired() ||
            (blockDeadlineElapsedMs != null && elapsedClock() >= blockDeadlineElapsedMs) ||
            postRepairDeadlineExpired()

    /** H-02: absolute monotonic deadline combining task, block and post-repair policy deadlines. */
    private fun effectiveDeadlineMs(blockDeadlineElapsedMs: Long?): Long? =
        WorkflowFallbackPolicy.effectiveDeadlineElapsedMs(
            taskDeadlineElapsedMs = runBudget.deadlineElapsedMs,
            blockDeadlineElapsedMs = blockDeadlineElapsedMs,
            repairDeadlineElapsedMs = postRepairDeadlineElapsedMs,
        )

    private fun boundedTimeoutMs(requestedMs: Long, blockDeadlineElapsedMs: Long?): Long =
        minOf(requestedMs.coerceAtLeast(0L), deadlineRemainingMs(blockDeadlineElapsedMs))

    private fun repairDeadlineElapsedMs(workflow: WorkflowDefinition): Long =
        WorkflowFallbackPolicy.repairDeadlineElapsedMs(
            runStartedElapsedMs = runStartedElapsed,
            policy = workflow.policy,
            taskMaxDurationMs = runBudget.maxDurationMs,
        )

    /** Delays within the remaining task budget; returns false when the budget expires. */
    private suspend fun delayWithinBudget(ms: Long): Boolean {
        if (ms <= 0L) return !budgetExpired()
        if (budgetExpired()) return false
        val bounded = runBudget.boundedTimeoutMs(ms)
        if (bounded > 0L) pause(bounded)
        return !budgetExpired()
    }

    /** H8: delays bounded by both the run budget and an enclosing repeat-block deadline. */
    private suspend fun delayWithinDeadline(ms: Long, deadlineElapsedMs: Long?): Boolean {
        if (ms <= 0L) return !deadlineExpired(deadlineElapsedMs)
        if (deadlineExpired(deadlineElapsedMs)) return false
        val bounded = boundedTimeoutMs(ms, deadlineElapsedMs)
        if (bounded > 0L) pause(bounded)
        return !deadlineExpired(deadlineElapsedMs)
    }

    private data class PendingCompletion(
        val id: String,
        val finalState: ActiveRunState,
        val callback: ((ActiveRunState) -> Unit)?,
    )

    private suspend fun executeRun(
        workflow: WorkflowDefinition,
        manual: ManualRepeatSpec,
        triggerType: String,
        wasLocked: Boolean,
        runId: String,
    ) {
        var unlockInjectionAccepted = false
        val service = DroidCueAccessibilityService.instance
        val wakeLock = if (service != null && service.isConnected()) acquireWakeLock() else null
        var terminal: TerminalOutcome? = null
        try {
            if (!workflowGenerationCurrent()) {
                terminal = TerminalOutcome(
                    TaskStatus.CANCELLED,
                    "数据已清除，流程未启动",
                    "data_cleared",
                    "data_cleared",
                )
                return
            }
            if (cancelRequested) {
                val reason = cancelReason ?: "cancelled_by_user"
                terminal = TerminalOutcome(
                    TaskStatus.CANCELLED,
                    TaskEngine.cancelReasonLabel(reason),
                    null,
                    reason,
                )
                return
            }
            if (service == null || !service.isConnected()) {
                terminal = TerminalOutcome(TaskStatus.FAILED, "无障碍服务已断开", "no_accessibility", null)
                return
            }
            if (budgetExpired()) {
                terminal = TerminalOutcome(TaskStatus.FAILED, budgetTimeoutMessage(), "timeout", null)
                return
            }
            if (wasLocked) {
                if (triggerType != "schedule" || !workflow.policy.allowLockedRun) {
                    terminal = TerminalOutcome(TaskStatus.FAILED, "锁屏状态不允许执行", "device_locked", null)
                    return
                }
                audit(workflow, "unlock", "security", "attempt", "systemui", "本地定时流程请求解锁")
                when (val unlocked = unlockExecutor.unlock(service) { unlockInjectionAccepted = true }) {
                    is UnlockOutcome.Unlocked -> {
                        if (wasLocked && unlocked.wasLocked) unlockInjectionAccepted = true
                        audit(workflow, "unlock", "security", "success", "systemui", "锁屏解锁成功")
                    }
                    is UnlockOutcome.Failed -> {
                        audit(workflow, "unlock", "security", unlocked.code, "systemui", unlocked.message)
                        terminal = TerminalOutcome(TaskStatus.FAILED, unlocked.message, unlocked.code, null)
                        return
                    }
                }
            }
            if (budgetExpired()) {
                terminal = TerminalOutcome(TaskStatus.FAILED, budgetTimeoutMessage(), "timeout", null)
                return
            }
            val settings = settingsStore.state.value
            val execution = runManualOuter(workflow, manual, settings, service, allowAiFallback = !wasLocked)
            terminal = when (execution) {
                is ExecutionResult.Success -> TerminalOutcome(
                    TaskStatus.SUCCEEDED,
                    withPendingHint(execution.summary, execution.pendingVerify),
                    null,
                    null,
                    execution.pendingVerify,
                )
                is ExecutionResult.Failed -> TerminalOutcome(
                    TaskStatus.FAILED, execution.message, execution.code, null, execution.pendingVerify,
                )
                is ExecutionResult.Blocked -> TerminalOutcome(
                    TaskStatus.FAILED, execution.message, execution.code, null, execution.pendingVerify,
                )
                is ExecutionResult.Cancelled -> TerminalOutcome(
                    TaskStatus.CANCELLED,
                    execution.summary?.takeIf { it.isNotBlank() } ?: TaskEngine.cancelReasonLabel(execution.reason),
                    null,
                    execution.reason,
                    execution.pendingVerify,
                )
            }
        } catch (e: CancellationException) {
            val reason = cancelReason ?: "cancelled_by_user"
            val pending = repairState.pendingSideEffect || pendingDispatches.anyPending()
            terminal = TerminalOutcome(
                TaskStatus.CANCELLED,
                TaskEngine.cancelReasonLabel(reason) +
                    if (pending) "；已派发的动作可能已生效，请人工核实" else "",
                null,
                reason,
                pending,
            )
        } catch (e: Throwable) {
            val pending = repairState.pendingSideEffect || pendingDispatches.anyPending()
            terminal = TerminalOutcome(
                TaskStatus.FAILED,
                (e.message ?: "流程执行异常") +
                    if (pending) "；已派发的动作可能已生效，请人工核实" else "",
                "internal_error",
                null,
                pending,
            )
        } finally {
            // B3/B4: the terminal state is persisted first, then a bounded non-cancellable cleanup
            // verifies/restores the lock, and only afterwards is the execution gate released and
            // observers/MCP queue notified. All outcomes (success/failure/cancel/exception) share it.
            val outcome = terminal ?: TerminalOutcome(TaskStatus.FAILED, "流程执行异常", "internal_error", null)
            try {
                completeRun(runId, workflow, wasLocked, unlockInjectionAccepted, outcome)
            } finally {
                releaseWakeLock(wakeLock)
            }
        }
    }

    private suspend fun completeRun(
        runId: String,
        workflow: WorkflowDefinition,
        wasLocked: Boolean,
        unlockInjectionAccepted: Boolean,
        terminal: TerminalOutcome,
    ) {
        val completion = finalizeState(
            terminal.status, terminal.summary, terminal.errorCode, terminal.cancelReason, terminal.pendingVerify,
        )
        beforeGateReleaseHook?.let { runCatching { it() } }
        withContext(NonCancellable) {
            finishRunAfterRelease(
                relock = { relockAfterRun(workflow, wasLocked, unlockInjectionAccepted) },
                releaseGate = { afterRelease ->
                    executionGate.release("run:${completion?.id ?: runId}", afterRelease)
                },
                onFinished = completion?.callback?.let { cb -> { cb(completion.finalState) } },
                onRunFinalized = onRunFinalized,
            )
        }
    }

    /**
     * B3 cleanup: runs inside completeRun's NonCancellable block. When this run's unlock injection
     * was accepted by the system (recorded immediately, including when cancelled during settle),
     * wait boundedly for the keyguard to settle, verify the device is actually unlocked, then
     * relock and audit. A user unlocking on their own never sets the injection fact, so no relock.
     */
    private suspend fun relockAfterRun(
        workflow: WorkflowDefinition,
        wasLocked: Boolean,
        autoUnlockInjectionAccepted: Boolean,
    ) {
        val outcome = WorkflowRelockPolicy.cleanupAfterRun(
            wasLocked = wasLocked,
            allowLockedRun = workflow.policy.allowLockedRun,
            restoreLockState = workflow.policy.restoreLockState,
            autoUnlockInjectionAccepted = autoUnlockInjectionAccepted,
            isLocked = { unlockExecutor.isLocked() },
            controller = relockController,
        ) ?: return
        audit(workflow, "relock", "security", outcome.decision, "systemui", outcome.summary)
    }

    private suspend fun runManualOuter(
        workflow: WorkflowDefinition,
        manual: ManualRepeatSpec,
        settings: AppSettings,
        service: DroidCueAccessibilityService,
        allowAiFallback: Boolean,
    ): ExecutionResult {
        // H5-07: outer exits merge every accumulated pending fact (including onFail=continue and
        // AI-fallback dispatches) and resolve the earliest absolute deadline source uniformly.
        fun anyPendingNow(): Boolean = pendingDispatches.anyPending() || repairState.pendingSideEffect
        fun outerDeadlineFailure(
            blockDeadline: Long? = null,
            blockCode: String = "repeat_timeout",
            blockMessage: String = "重复块超时",
        ): ExecutionResult.Failed {
            val pending = anyPendingNow()
            return deadlineFailureWithPending(pending, blockDeadline, blockCode, blockMessage)
                ?: failedRun(pending, budgetTimeoutMessage(), "timeout")
        }
        fun cancelledRun(reason: String): ExecutionResult.Cancelled {
            val pending = anyPendingNow()
            return ExecutionResult.Cancelled(
                reason,
                summary = if (pending) "已派发的动作可能已生效，请人工核实" else null,
                pendingVerify = pending,
            )
        }
        return when (manual.mode) {
            "count" -> {
                val total = manual.count.coerceIn(1, 50)
                for (round in 1..total) {
                    if (cancelRequested) return cancelledRun(cancelReason ?: "cancelled_by_user")
                    if (deadlineExpired(null)) return outerDeadlineFailure()
                    updateIteration(round, total, "第 $round/$total 轮")
                    val result = executeStepList(
                        workflow, workflow.steps, "run_repeat[$round].", settings, service, allowAiFallback,
                    )
                    if (result != null) return result
                    if (round < total && manual.intervalMs > 0) {
                        // H-06: manual fixed-round interval uses the same effective absolute deadline
                        // (run budget + post-repair policy deadline), never only the task budget.
                        if (!delayWithinDeadline(manual.intervalMs.coerceIn(0, 10_000), null)) {
                            return outerDeadlineFailure()
                        }
                    }
                }
                if (deadlineExpired(null)) return outerDeadlineFailure()
                val pending = anyPendingNow()
                ExecutionResult.Success(
                    withPendingHint("流程「${workflow.name}」已连续完成 $total 轮", pending),
                    pendingVerify = pending,
                )
            }
            "until" -> {
                val until = manual.until ?: return ExecutionResult.Failed("直到特征出现未设置特征", "repeat_condition_not_met")
                // H5-07: keep the configured local deadline absolute/independent; waits and checks
                // take the earliest of task/block/repair while the outcome resolver names the source.
                val configuredTimeoutMs = manual.timeoutMs.coerceIn(500, 300_000)
                val maxIterations = manual.maxIterations.coerceIn(1, 50)
                val started = elapsedClock()
                val outerDeadline = started + configuredTimeoutMs
                val outerTimeoutMessage = "等待特征「${until.display}」超时（${configuredTimeoutMs / 1000} 秒）"
                var iterations = 0
                while (true) {
                    if (cancelRequested) return cancelledRun(cancelReason ?: "cancelled_by_user")
                    if (deadlineExpired(outerDeadline)) {
                        return outerDeadlineFailure(outerDeadline, "repeat_timeout", outerTimeoutMessage)
                    }
                    when (val check = checkFeature(
                        service, until, deadlineElapsedMs = effectiveDeadlineMs(outerDeadline),
                    )) {
                        is FeatureCheck.Found -> {
                            // H8/高危8: a until check that finishes after the earliest deadline is
                            // a late hit, never a success that escapes the outer deadline.
                            val late = deadlineOutcomeNow(outerDeadline, "repeat_timeout", outerTimeoutMessage)
                            if (late != null) {
                                return outerDeadlineFailure(outerDeadline, "repeat_timeout", outerTimeoutMessage)
                            }
                            val pending = anyPendingNow()
                            return ExecutionResult.Success(
                                withPendingHint("已满足特征「${until.display}」，共执行 $iterations 轮", pending),
                                pendingVerify = pending,
                            )
                        }
                        is FeatureCheck.Blocked -> {
                            val hit = check.packageName.trim().ifBlank { AuditTargetPolicy.UNKNOWN }
                            audit(workflow, "wait_until", "protected", "blocked_${check.code}", hit, check.message)
                            val pending = anyPendingNow()
                            return ExecutionResult.Blocked(
                                check.code,
                                withPendingHint(check.message, pending),
                                pendingVerify = pending,
                                packageName = hit,
                            )
                        }
                        is FeatureCheck.NotFound -> Unit
                    }
                    if (deadlineExpired(outerDeadline)) {
                        return outerDeadlineFailure(outerDeadline, "repeat_timeout", outerTimeoutMessage)
                    }
                    if (iterations >= maxIterations) {
                        return failedRun(
                            anyPendingNow(),
                            "达到最大尝试次数 $maxIterations，特征仍未出现",
                            "repeat_condition_not_met",
                        )
                    }
                    iterations++
                    updateIteration(iterations, maxIterations, "第 $iterations/$maxIterations 轮")
                    val result = executeStepList(
                        workflow, workflow.steps, "run_repeat[$iterations].", settings, service, allowAiFallback,
                        blockDeadlineElapsedMs = outerDeadline,
                        blockTimeoutCode = "repeat_timeout",
                        blockTimeoutMessage = outerTimeoutMessage,
                    )
                    if (result != null) return result
                    if (deadlineExpired(outerDeadline)) {
                        return outerDeadlineFailure(outerDeadline, "repeat_timeout", outerTimeoutMessage)
                    }
                    if (manual.intervalMs > 0) {
                        if (!delayWithinDeadline(manual.intervalMs.coerceIn(100, 10_000), outerDeadline)) {
                            return outerDeadlineFailure(outerDeadline, "repeat_timeout", outerTimeoutMessage)
                        }
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                ExecutionResult.Failed("重复执行结束", "repeat_condition_not_met")
            }
            else -> {
                if (deadlineExpired(null)) return outerDeadlineFailure()
                updateIteration(1, 1, "执行流程")
                val result = executeStepList(
                    workflow, workflow.steps, "", settings, service, allowAiFallback,
                )
                if (result != null) return result
                if (deadlineExpired(null)) return outerDeadlineFailure()
                val pending = anyPendingNow()
                ExecutionResult.Success(
                    withPendingHint("流程「${workflow.name}」执行完成", pending),
                    pendingVerify = pending,
                )
            }
        }
    }

    private fun failedRun(pending: Boolean, message: String, code: String): ExecutionResult.Failed =
        ExecutionResult.Failed(withPendingHint(message, pending), code, pendingVerify = pending)

    /**
     * Executes a list of steps. Returns null on success, or a terminal outcome.
     * @param pathPrefix "" for once, or "run_repeat[n]." for manual outer repeat.
     */
    private suspend fun executeStepList(
        workflow: WorkflowDefinition,
        list: List<WorkflowStep>,
        pathPrefix: String,
        settings: AppSettings,
        service: DroidCueAccessibilityService,
        allowAiFallback: Boolean,
        blockDeadlineElapsedMs: Long? = null,
        blockTimeoutCode: String = "repeat_timeout",
        blockTimeoutMessage: String = "重复块超时",
    ): ExecutionResult? {
        // H-07/H5-07: every timeout/deadline exit in this list preserves any dispatched-but-unverified
        // fact accumulated in this step list or any nested repeat child (including onFail=continue).
        fun anyPendingHere(): Boolean = pendingDispatches.anyPending() || repairState.pendingSideEffect
        fun timeoutFailure(): ExecutionResult.Failed {
            val pending = anyPendingHere()
            val outcome = deadlineOutcomeNow(blockDeadlineElapsedMs, blockTimeoutCode, blockTimeoutMessage)
                ?: WorkflowDeadlineOutcome("timeout", budgetTimeoutMessage())
            return ExecutionResult.Failed(withPendingHint(outcome.message, pending), outcome.code, pendingVerify = pending)
        }
        fun failedHere(message: String, code: String, pending: Boolean = anyPendingHere()): ExecutionResult.Failed =
            ExecutionResult.Failed(withPendingHint(message, pending), code, pendingVerify = pending)
        fun cancelledHere(reason: String, pending: Boolean = anyPendingHere()): ExecutionResult.Cancelled =
            ExecutionResult.Cancelled(
                reason,
                summary = if (pending) "已派发的动作可能已生效，请人工核实" else null,
                pendingVerify = pending,
            )
        fun blockExpiredNow(): Boolean =
            blockDeadlineElapsedMs != null && elapsedClock() >= blockDeadlineElapsedMs
        fun blockTimeoutResult(pending: Boolean = anyPendingHere()): ExecutionResult {
            val outcome = deadlineOutcomeNow(blockDeadlineElapsedMs, blockTimeoutCode, blockTimeoutMessage)
                ?: WorkflowDeadlineOutcome(blockTimeoutCode, blockTimeoutMessage)
            return ExecutionResult.Failed(withPendingHint(outcome.message, pending), outcome.code, pendingVerify = pending)
        }
        fun deadlineHere(
            deadline: Long,
            code: String,
            message: String,
            pending: Boolean = anyPendingHere(),
        ): ExecutionResult.Failed? {
            val outcome = deadlineOutcomeNow(deadline, code, message) ?: return null
            return ExecutionResult.Failed(withPendingHint(outcome.message, pending), outcome.code, pendingVerify = pending)
        }
        fun blockedHere(
            targetStep: WorkflowStep,
            path: String,
            code: String,
            message: String,
            packageName: String,
            /** True only when THIS step dispatched a side effect (step path or structured result). */
            dispatched: Boolean = pendingDispatches.isPending(path),
            /** Run-level unverified side effect (including earlier steps) entering the terminal state. */
            pendingVerify: Boolean = dispatched || anyPendingHere(),
            recorded: Boolean = false,
        ): ExecutionResult.Blocked {
            val hit = packageName.trim().ifBlank { AuditTargetPolicy.UNKNOWN }
            if (!recorded) {
                recordFailure(
                    workflow, targetStep, path, message, code, elapsedClock(), "", 0, dispatched,
                    targetSummaryOverride = hit,
                )
                audit(workflow, targetStep.type, "protected", "blocked_${code}", hit, message)
            }
            return ExecutionResult.Blocked(
                code,
                withPendingHint(message, pendingVerify),
                pendingVerify = pendingVerify,
                packageName = hit,
            )
        }
        list.forEachIndexed { index, step ->
            if (!workflowGenerationCurrent()) return failedHere("数据已清除，流程未启动", "data_cleared")
            if (cancelRequested) return cancelledHere(cancelReason ?: "cancelled_by_user")
            // H5-07: one unified deadline check resolves the earliest absolute source (task/block/
            // repair) instead of short-circuiting to the task timeout.
            if (deadlineExpired(blockDeadlineElapsedMs)) return timeoutFailure()
            val basePath = "$pathPrefix${index + 1}"
            if (step.isRepeat) {
                val repeat = step.repeat ?: return failedHere("重复块缺少设置", "invalid_workflow")
                val repeatStarted = elapsedClock()
                // H5-07: retain the block's own absolute deadline independently; never clamp it to
                // task/repair remaining time (that made a tied repair deadline lose to repeat_timeout).
                val configuredTimeoutMs = repeat.timeoutMs.coerceIn(500, 300_000)
                val configuredDeadline = repeatStarted + configuredTimeoutMs
                val repeatLabel = step.label.ifBlank { basePath }
                val countTimeoutMessage = "重复块「$repeatLabel」超时"
                val untilTimeoutMessage = "重复块「$repeatLabel」等待特征超时（${configuredTimeoutMs / 1000} 秒）"
                val parentEarlier = blockDeadlineElapsedMs != null && blockDeadlineElapsedMs < configuredDeadline
                val repeatDeadline = if (parentEarlier) blockDeadlineElapsedMs!! else configuredDeadline
                val repeatBlockCode = if (parentEarlier) blockTimeoutCode else "repeat_timeout"
                val repeatCountMessage = if (parentEarlier) blockTimeoutMessage else countTimeoutMessage
                val repeatUntilMessage = if (parentEarlier) blockTimeoutMessage else untilTimeoutMessage
                if (repeat.mode == "count") {
                    val total = repeat.count.coerceIn(1, 50)
                    for (iteration in 1..total) {
                        if (cancelRequested) return cancelledHere(cancelReason ?: "cancelled_by_user")
                        if (deadlineExpired(repeatDeadline)) {
                            return deadlineHere(repeatDeadline, repeatBlockCode, repeatCountMessage)
                                ?: timeoutFailure()
                        }
                        updateProgress("$basePath 重复 $iteration/$total")
                        val childPrefix = "$basePath.repeat[$iteration]."
                        val childResult = executeStepList(
                            workflow, step.steps, childPrefix, settings, service, allowAiFallback,
                            blockDeadlineElapsedMs = repeatDeadline,
                            blockTimeoutCode = repeatBlockCode,
                            blockTimeoutMessage = repeatCountMessage,
                        )
                        if (childResult != null) return childResult
                        if (deadlineExpired(repeatDeadline)) {
                            return deadlineHere(repeatDeadline, repeatBlockCode, repeatCountMessage)
                                ?: timeoutFailure()
                        }
                        if (iteration < total && repeat.intervalMs > 0) {
                            if (!delayWithinDeadline(repeat.intervalMs.coerceIn(100, 10_000), repeatDeadline)) {
                                return deadlineHere(repeatDeadline, repeatBlockCode, repeatCountMessage)
                                    ?: timeoutFailure()
                            }
                        }
                    }
                } else {
                    val until = repeat.until
                        ?: return failedHere("重复块「$repeatLabel」缺少特征", "repeat_condition_not_met")
                    var iterations = 0
                    while (true) {
                        if (cancelRequested) return cancelledHere(cancelReason ?: "cancelled_by_user")
                        if (deadlineExpired(repeatDeadline)) {
                            return deadlineHere(repeatDeadline, repeatBlockCode, repeatUntilMessage)
                                ?: timeoutFailure()
                        }
                        when (val check = checkFeature(
                            service, until, deadlineElapsedMs = effectiveDeadlineMs(repeatDeadline),
                        )) {
                            is FeatureCheck.Found -> {
                                // H8/高危8: re-check the earliest deadline after a possibly slow
                                // capture/OCR hit; a late Found must fail instead of breaking out
                                // and executing the next step outside the block deadline.
                                val late = deadlineOutcomeNow(repeatDeadline, repeatBlockCode, repeatUntilMessage)
                                if (late != null) {
                                    val pending = anyPendingHere()
                                    return ExecutionResult.Failed(
                                        withPendingHint(late.message, pending),
                                        late.code,
                                        pendingVerify = pending,
                                    )
                                }
                                recordStep(
                                    workflow,
                                    TaskStepData(
                                        seq = 0,
                                        actor = "workflow",
                                        iterationPath = basePath,
                                        actionSummary = "重复块「${step.label.ifBlank { "直到特征出现" }}」",
                                        targetSummary = until.display,
                                        precheck = "先检查再执行",
                                        postcheck = "特征已出现，共执行 $iterations 轮",
                                        result = "skipped",
                                    ),
                                )
                                break
                            }
                            is FeatureCheck.Blocked -> {
                                val hit = check.packageName.trim().ifBlank { AuditTargetPolicy.UNKNOWN }
                                val pending = anyPendingHere()
                                // M-01: the repeat block itself dispatched nothing; only the
                                // run-level pendingVerify carries earlier steps' unverified facts.
                                return blockedHere(
                                    targetStep = step,
                                    path = basePath,
                                    code = check.code,
                                    message = check.message,
                                    packageName = hit,
                                    dispatched = false,
                                    pendingVerify = pending,
                                )
                            }
                            is FeatureCheck.NotFound -> Unit
                        }
                        if (deadlineExpired(repeatDeadline)) {
                            return deadlineHere(repeatDeadline, repeatBlockCode, repeatUntilMessage)
                                ?: timeoutFailure()
                        }
                        if (iterations >= repeat.maxIterations.coerceIn(1, 50)) {
                            return failedHere(
                                "重复块「$repeatLabel」达到最大尝试次数，特征仍未出现（${until.display}）",
                                "repeat_condition_not_met",
                            )
                        }
                        iterations++
                        updateProgress("$basePath 重复第 $iterations 轮")
                        val childPrefix = "$basePath.repeat[$iterations]."
                        val childResult = executeStepList(
                            workflow, step.steps, childPrefix, settings, service, allowAiFallback,
                            blockDeadlineElapsedMs = repeatDeadline,
                            blockTimeoutCode = repeatBlockCode,
                            blockTimeoutMessage = repeatUntilMessage,
                        )
                        if (childResult != null) return childResult
                        if (deadlineExpired(repeatDeadline)) {
                            return deadlineHere(repeatDeadline, repeatBlockCode, repeatUntilMessage)
                                ?: timeoutFailure()
                        }
                        if (repeat.intervalMs > 0) {
                            if (!delayWithinDeadline(repeat.intervalMs.coerceIn(100, 10_000), repeatDeadline)) {
                                return deadlineHere(repeatDeadline, repeatBlockCode, repeatUntilMessage)
                                    ?: timeoutFailure()
                            }
                        }
                    }
                    if (deadlineExpired(repeatDeadline)) {
                        return deadlineHere(repeatDeadline, repeatBlockCode, repeatUntilMessage)
                            ?: timeoutFailure()
                    }
                }
                if (deadlineExpired(repeatDeadline)) {
                    val finalMessage = if (repeat.mode == "count") repeatCountMessage else repeatUntilMessage
                    return deadlineHere(repeatDeadline, repeatBlockCode, finalMessage)
                        ?: timeoutFailure()
                }
            } else {
                val stepResult = executeSingleStep(
                    workflow, step, basePath, settings, service, blockDeadlineElapsedMs,
                    blockTimeoutCode = blockTimeoutCode,
                    blockTimeoutMessage = blockTimeoutMessage,
                    isLastStep = pathPrefix.isEmpty() && index == list.lastIndex,
                )
                when (stepResult) {
                    is StepOutcome.Success -> Unit
                    is StepOutcome.Failure -> {
                        if (stepResult.dispatched) pendingDispatches.mark(basePath)
                        val pending = stepResult.dispatched || anyPendingHere()
                        if (deadlineExpired(blockDeadlineElapsedMs)) {
                            val localDeadline = stepResult.localDeadlineElapsedMs
                            if (localDeadline != null) {
                                val resolved = deadlineOutcomeNow(
                                    blockDeadlineElapsedMs, blockTimeoutCode, blockTimeoutMessage,
                                    localDeadline, stepResult.code, stepResult.message,
                                )
                                if (resolved != null) {
                                    if (isLocalDeadlineEarliest(localDeadline, blockDeadlineElapsedMs) &&
                                        resolved.code == stepResult.code
                                    ) {
                                        return ExecutionResult.Failed(
                                            withPendingHint(stepResult.message, pending),
                                            stepResult.code,
                                            pendingVerify = pending,
                                        )
                                    }
                                    return ExecutionResult.Failed(
                                        withPendingHint(resolved.message, pending),
                                        resolved.code,
                                        pendingVerify = pending,
                                    )
                                }
                            }
                            return timeoutFailure()
                        }
                        // M8: every failure exit records the exact attempt/error code (dedup compares
                        // postcheck+error, so a retry that changes error never reuses an old record).
                        ensureWorkflowFailureRecorded(
                            workflow, step, basePath, stepResult.code, stepResult.message,
                            attempt = stepResult.attempt,
                            dispatched = stepResult.dispatched,
                            alreadyRecorded = stepResult.recorded,
                        )
                        if (step.onFail == "continue") {
                            // Explicit on_fail=continue (used by wait_for probing); keep going and
                            // never triggers AI fallback.
                        } else {
                            val fallbackCandidate = workflow.policy.aiFallback &&
                                allowAiFallback &&
                                !step.isRepeat &&
                                !deadlineExpired(blockDeadlineElapsedMs) &&
                                WorkflowFallbackPolicy.classifyFailure(step, stepResult.code, stepResult.message) != null &&
                                !runCatching { service.isDeviceLocked() }.getOrDefault(true)
                            val resolution = if (fallbackCandidate) {
                                handleAiFallback(
                                    workflow = workflow,
                                    step = step,
                                    path = basePath,
                                    failureCode = stepResult.code,
                                    failureMessage = stepResult.message,
                                    allowAiFallback = allowAiFallback,
                                    service = service,
                                    failureDispatched = stepResult.dispatched,
                                    failureStage = stepResult.stage,
                                    failureTargetPackage = stepResult.targetPackage.ifBlank { step.packageName.orEmpty() },
                                    blockDeadlineElapsedMs = blockDeadlineElapsedMs,
                                    blockTimeoutCode = blockTimeoutCode,
                                    blockTimeoutMessage = blockTimeoutMessage,
                                    originalRisk = stepOriginalRiskForFallback,
                                    failureScenePackage = stepResult.scenePackage,
                                    failureWindowIdentity = stepResult.sceneWindowIdentity,
                                    failureInputTarget = stepResult.inputTarget,
                                    observedFailurePackage = stepResult.observedScenePackage,
                                    observedFailureWindowIdentity = stepResult.observedSceneWindowIdentity,
                                )
                            } else {
                                WorkflowFallbackResolution.NotTriggered
                            }
                            when (resolution) {
                                WorkflowFallbackResolution.NotTriggered -> {
                                    if (deadlineExpired(blockDeadlineElapsedMs)) {
                                        return blockTimeoutResult(pending)
                                    }
                                    return ExecutionResult.Failed(
                                        withPendingHint(stepResult.message, pending),
                                        stepResult.code,
                                        pendingVerify = pending,
                                    )
                                }
                                is WorkflowFallbackResolution.Repaired -> {
                                    // H-07③: verification succeeded for THIS step; clear only its pending
                                    // fact so a later non-dispatched cancel/failure never inherits it.
                                    pendingDispatches.clear(basePath)
                                    // H6/H8/M7-01: a repair that completed right before/after the earliest
                                    // absolute deadline must not resume deterministic steps. Reuse the one
                                    // earliest-source resolver over raw task/block/repair deadlines.
                                    val policyDeadline = repairDeadlineElapsedMs(workflow)
                                    postRepairDeadlineElapsedMs = policyDeadline
                                    val late = deadlineOutcomeNow(
                                        blockDeadlineElapsedMs,
                                        blockTimeoutCode,
                                        blockTimeoutMessage,
                                    )
                                    if (late != null) {
                                        val latePending = anyPendingHere()
                                        return ExecutionResult.Failed(
                                            withPendingHint(late.message, latePending),
                                            late.code,
                                            pendingVerify = latePending,
                                        )
                                    }
                                }
                                is WorkflowFallbackResolution.Failed -> {
                                    // H-02: the fallback session already resolved the EARLIEST absolute
                                    // deadline source (task timeout > repeat block > repair timeout when
                                    // tied). Never overwrite that resolved code/message with a co-expired
                                    // repeat-block deadline; only the pendingVerify semantic survives.
                                    if (resolution.pendingSideEffect) pendingDispatches.mark(basePath)
                                    val finalPending = resolution.pendingSideEffect || anyPendingHere()
                                    return ExecutionResult.Failed(
                                        withPendingHint(
                                            WorkflowFallbackMessages.failed(
                                                path = basePath,
                                                stepTitle = step.displayTitle,
                                                originalCode = stepResult.code,
                                                originalMessage = stepResult.message,
                                                repairCode = resolution.code,
                                                repairMessage = resolution.message,
                                            ),
                                            finalPending,
                                        ),
                                        resolution.code,
                                        pendingVerify = finalPending,
                                    )
                                }
                                is WorkflowFallbackResolution.Blocked -> {
                                    if (resolution.pendingSideEffect) pendingDispatches.mark(basePath)
                                    val finalPending = resolution.pendingSideEffect || anyPendingHere()
                                    val hit = resolution.packageName.ifBlank { stepResult.targetPackage }
                                        .ifBlank { step.packageName.orEmpty() }
                                        .trim().ifBlank { AuditTargetPolicy.UNKNOWN }
                                    return ExecutionResult.Blocked(
                                        resolution.code,
                                        withPendingHint(
                                            WorkflowFallbackMessages.blocked(
                                                path = basePath,
                                                stepTitle = step.displayTitle,
                                                originalCode = stepResult.code,
                                                originalMessage = stepResult.message,
                                                repairCode = resolution.code,
                                                repairMessage = resolution.message,
                                            ),
                                            finalPending,
                                        ),
                                        pendingVerify = finalPending,
                                        packageName = hit,
                                    )
                                }
                                is WorkflowFallbackResolution.Cancelled -> {
                                    if (resolution.pendingSideEffect) pendingDispatches.mark(basePath)
                                    val finalPending = resolution.pendingSideEffect || anyPendingHere()
                                    return ExecutionResult.Cancelled(
                                        resolution.reason,
                                        resolution.detail.takeIf { it.isNotBlank() }?.let { withPendingHint(it, finalPending) },
                                        pendingVerify = finalPending,
                                    )
                                }
                            }
                        }
                    }
                    is StepOutcome.Blocked -> {
                        val stepDispatched = stepResult.pendingVerify
                        if (stepDispatched) pendingDispatches.mark(basePath)
                        val pending = stepDispatched || anyPendingHere()
                        return blockedHere(
                            step,
                            basePath,
                            stepResult.code,
                            stepResult.message,
                            stepResult.packageName,
                            dispatched = stepDispatched,
                            pendingVerify = pending,
                            recorded = stepResult.recorded,
                        )
                    }
                    is StepOutcome.Cancelled -> {
                        if (stepResult.pendingVerify) pendingDispatches.mark(basePath)
                        val pending = stepResult.pendingVerify || anyPendingHere()
                        return cancelledHere(stepResult.reason, pending)
                    }
                }
            }
        }
        return null
    }

    private sealed class StepOutcome {
        data object Success : StepOutcome()
        data class Failure(
            val code: String,
            val message: String,
            val dispatched: Boolean = false,
            val attempt: Int = 0,
            val targetPackage: String = "",
            /** True when the failure record for this exact attempt/code/message was already written. */
            val recorded: Boolean = false,
            val stage: String = "pre_dispatch",
            /** B-02: original authorized scene (package/window/input receiver constraints). */
            val scenePackage: String = "",
            val sceneWindowIdentity: String = "",
            val inputTarget: ElementTargetSpec? = null,
            /** B-02②: failure-time observed foreground kept separate, never used as authorization. */
            val observedScenePackage: String = "",
            val observedSceneWindowIdentity: String = "",
            /** M8-01: step-local wait deadline carried to the final earliest-source resolver. */
            val localDeadlineElapsedMs: Long? = null,
        ) : StepOutcome()
        data class Blocked(
            val code: String,
            val message: String,
            /** M-08/M5-07: actual hit package when the block came from a concrete scene/capture. */
            val packageName: String = "",
            /** H-07: an already-accepted side effect remains unverified; pause for human check. */
            val pendingVerify: Boolean = false,
            /** M5-07: true when this block already recorded its failed step + audit entry. */
            val recorded: Boolean = false,
        ) : StepOutcome()
        data class Cancelled(val reason: String, val pendingVerify: Boolean = false) : StepOutcome()
    }

    // H5/高危7: EVERY automation collection point treats an explicit FLAG_SECURE signal as a
    // hard stop (a plain screenshot API failure stays UNPROBED and is not mislabelled).
    private fun snapshotSafetyError(snap: UiSnapshot): Pair<String, String>? =
        ScreenAccessPolicy.explicitSecurityBlock(
            hasSensitiveField = snap.hasSensitiveField,
            sensitiveScanIncomplete = snap.sensitiveScanIncomplete,
            secureBlocked = snap.secureState == dev.droidcue.app.safety.SecureScreenState.SECURE_BLOCKED,
        )?.let { block -> block.code to block.message }

    private data class StepRisk(
        val riskText: String,
        val assessment: RiskAssessment,
        val signature: String,
        val approvedTargets: List<ElementTargetSpec>,
        val gestureApproved: Boolean,
        val treeTargetResolved: Boolean = false,
        val ocrTarget: ScreenElement? = null,
        val weakBoundsFallback: Boolean = false,
        val pointUnidentified: Boolean = false,
        /** B-03: deterministic gesture trajectory constraint from the full live node range. */
        val swipeExpectedTargets: List<SwipeTargetIdentity>? = null,
        val swipeRequireUnidentifiedPath: Boolean = false,
    )

    private fun stepRiskSignature(
        step: WorkflowStep,
        snapshot: UiSnapshot,
        targetPackage: String,
        riskText: String,
        assessment: RiskAssessment,
        risk: WorkflowRisk,
    ): String = listOf(
        step.id, step.type, step.label, step.packageName.orEmpty(), step.target?.display.orEmpty(),
        step.text.orEmpty(), step.direction.orEmpty(), step.key.orEmpty(), step.url.orEmpty(),
        step.value?.toString().orEmpty(), step.expect?.display.orEmpty(), step.precondition?.display.orEmpty(),
        step.displayTitle, riskText, assessment.riskSignature, assessment.mustConfirm.toString(),
        targetPackage, risk.targetIdentity, risk.treeTargetResolved.toString(),
        risk.pointUnidentified.toString(),         risk.ocrTarget?.let { "${it.label}|${it.boundsText}" }.orEmpty(),
        risk.swipeExpectedTargets?.joinToString(",") { "${it.label}@${it.left},${it.top},${it.right},${it.bottom}" }.orEmpty(),
        risk.swipeRequireUnidentifiedPath.toString(),
        step.riskFloorText.orEmpty(), step.riskFloorLevel.orEmpty(), step.riskFloorRisks.joinToString(","),
        step.riskFloorMustConfirm.toString(), step.riskFloorUncertain.toString(),
        snapshot.packageName, snapshot.windowIdentity, snapshot.fingerprint,
    ).joinToString("|")

    private fun toStepRisk(
        step: WorkflowStep,
        snapshot: UiSnapshot,
        targetPackage: String,
        risk: WorkflowRisk,
        workflow: WorkflowDefinition,
        settings: AppSettings,
        safetyGate: SafetyGate,
    ): StepRisk {
        // B-01: merge any persisted risk floor (AI repair draft metadata) into the live assessment
        // BEFORE confirmation/signature, re-evaluated under the CURRENT workflow policy/settings so
        // a draft reset can never keep a source policy's mustConfirm=false grant.
        val floor = WorkflowRepairOriginalRisk.floorOf(step)
        val mergedText = if (floor != null) {
            listOf(floor.riskText, risk.riskText).filter { it.isNotBlank() }.distinct().joinToString(" ")
        } else {
            risk.riskText
        }
        val mergedAssessment = if (floor != null) {
            WorkflowRepairRiskPolicy.withOriginal(
                risk.assessment, floor, workflow.policy, settings, safetyGate,
            )
        } else {
            risk.assessment
        }
        return StepRisk(
        riskText = mergedText,
        assessment = mergedAssessment,
        signature = stepRiskSignature(step, snapshot, targetPackage, mergedText, mergedAssessment, risk),
        approvedTargets = risk.approvedTargets,
        gestureApproved = risk.gestureApproved,
        treeTargetResolved = risk.treeTargetResolved,
        ocrTarget = risk.ocrTarget,
        weakBoundsFallback = risk.weakBoundsFallback,
        pointUnidentified = risk.pointUnidentified,
        swipeExpectedTargets = risk.swipeExpectedTargets,
        swipeRequireUnidentifiedPath = risk.swipeRequireUnidentifiedPath,
        )
    }

    /**
     * H7/B2: resolves the risk assessment against the SAME full live node range used by execution
     * (`collectNodes`), so a target outside the 120-element snapshot can never produce an empty
     * approval set that execution treats as unrestricted. Tree, OCR and weak-bounds targets all
     * bind their real acceptor identity before any click.
     */
    private suspend fun resolveStepRisk(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        snapshot: UiSnapshot,
        settings: AppSettings,
        targetPackage: String,
        service: DroidCueAccessibilityService,
        deadlineElapsedMs: Long? = null,
    ): Pair<StepRisk?, StepOutcome?> {
        val selector = step.target
        val targetStep = step.type in setOf("tap", "long_press", "set_toggle")
        val coordinateGestureStep = step.type == "swipe" ||
            (step.type == "scroll" && selector == null)
        if (!targetStep || selector == null || selector.isEmpty) {
            if (coordinateGestureStep) {
                // B-03: targetless scroll/swipe must be evaluated on the FULL live node range and
                // carry the exact touched-control constraint into the dispatch guard, both for
                // deterministic runs, retries and post-repair continuation.
                val scope = service.resolveLiveTargetScope(null)
                when (scope.status) {
                    TargetLookupStatus.NO_WINDOW -> return null to StepOutcome.Failure(
                        "element_not_found", "snapshot_stale：当前没有可操作窗口，未执行动作",
                    )
                    TargetLookupStatus.INCOMPLETE -> return null to StepOutcome.Failure(
                        "element_not_found", "snapshot_stale：无法完整枚举滑动路径节点，未执行动作",
                    )
                    else -> Unit
                }
                if (scope.packageName != snapshot.packageName ||
                    scope.windowVersion != snapshot.windowVersion ||
                    scope.contentVersion != snapshot.contentVersion
                ) {
                    return null to StepOutcome.Failure(
                        "element_not_found", "snapshot_stale：界面在滑动路径评估期间已变化，未执行动作",
                    )
                }
                val risk = WorkflowTargetPolicy.assessNonTargetStep(
                    workflow, step, snapshot, settings, targetPackage, safetyGate,
                    liveElements = scope.elements,
                )
                return toStepRisk(step, snapshot, targetPackage, risk, workflow, settings, safetyGate) to null
            }
            val risk = WorkflowTargetPolicy.assessNonTargetStep(
                workflow, step, snapshot, settings, targetPackage, safetyGate,
            )
            return toStepRisk(step, snapshot, targetPackage, risk, workflow, settings, safetyGate) to null
        }
        val scope = service.resolveLiveTargetScope(selector)
        if (scope.packageName != snapshot.packageName ||
            scope.windowVersion != snapshot.windowVersion ||
            scope.contentVersion != snapshot.contentVersion
        ) {
            return null to StepOutcome.Failure(
                "element_not_found", "snapshot_stale：界面在目标解析期间已变化，未执行动作",
            )
        }
        when (scope.status) {
            TargetLookupStatus.NO_WINDOW -> return null to StepOutcome.Failure(
                "element_not_found", "snapshot_stale：当前没有可操作窗口，未执行动作",
            )
            TargetLookupStatus.INCOMPLETE -> return null to StepOutcome.Failure(
                "element_not_found", "snapshot_stale：无法完整枚举界面节点，未执行动作",
            )
            TargetLookupStatus.AMBIGUOUS -> return null to StepOutcome.Failure(
                "element_not_found", "snapshot_stale：目标元素无法唯一确定，未执行动作",
            )
            TargetLookupStatus.FOUND -> {
                val target = scope.target ?: return null to StepOutcome.Failure(
                    "element_not_found", "snapshot_stale：目标元素无法解析，未执行动作",
                )
                val risk = WorkflowTargetPolicy.assessTreeTarget(
                    workflow, step, snapshot, scope.elements, target, settings, targetPackage, safetyGate,
                )
                if (risk.approvedTargets.isEmpty()) {
                    return null to StepOutcome.Failure(
                        "element_not_found", "snapshot_stale：无法绑定目标批准范围，未执行动作",
                    )
                }
                return toStepRisk(step, snapshot, targetPackage, risk, workflow, settings, safetyGate) to null
            }
            TargetLookupStatus.NOT_FOUND -> {
                if (step.type !in setOf("tap", "long_press")) {
                    return null to StepOutcome.Failure(
                        "element_not_found", "目标元素不存在或已消失，未执行动作",
                    )
                }
                if (selector.isWeak) {
                    val center = boundsCenter(selector.bounds)
                        ?: return null to StepOutcome.Failure(
                            "element_not_found", "只坐标目标缺少合法 bounds，未执行动作",
                        )
                    val risk = WorkflowTargetPolicy.assessPointFallback(
                        workflow, step, snapshot, scope.elements, center,
                        settings, targetPackage, safetyGate,
                    )
                    return toStepRisk(step, snapshot, targetPackage, risk, workflow, settings, safetyGate) to null
                }
                val ocr = snapshotOcr
                if (!selector.text.isNullOrBlank() && ocr != null && ocr.available() &&
                    snapshot.secureState == SecureScreenState.ALLOWED &&
                    !snapshot.screenshotBase64.isNullOrBlank()
                ) {
                    val enriched = ocr.enrich(snapshot, force = true, deadlineElapsedMs = deadlineElapsedMs)
                    val ocrHit = enriched.find(selector)
                        ?.takeIf { it.source == "ocr" && it.bounds != null }
                        ?: return null to StepOutcome.Failure(
                            "element_not_found",
                            "目标元素不存在或无法在界面树中定位，OCR 未识别到「${selector.text}」，未执行动作",
                        )
                    return when (val result = WorkflowTargetPolicy.assessOcrTarget(
                        workflow, step, snapshot, scope.elements, ocrHit,
                        settings, targetPackage, safetyGate,
                    )) {
                        is WorkflowRiskResult.Stale ->
                            null to StepOutcome.Failure("element_not_found", result.message)
                        is WorkflowRiskResult.Ready ->
                            toStepRisk(step, snapshot, targetPackage, result.risk, workflow, settings, safetyGate) to null
                    }
                }
                return null to StepOutcome.Failure(
                    "element_not_found", "目标元素不存在或无法唯一确定，未执行动作",
                )
            }
        }
    }

    private suspend fun probeForStep(
        service: DroidCueAccessibilityService,
        step: WorkflowStep,
        snapshot: UiSnapshot,
        deadlineElapsedMs: Long? = null,
        expectedPackage: String = "",
    ): Pair<UiSnapshot?, StepOutcome?> {
        if (step.type == "launch_app") return snapshot to null
        val canUseCoordinates = step.type in setOf("swipe", "tap", "long_press", "set_toggle") ||
            (step.type == "scroll" && step.target == null)
        if (snapshot.secureState != SecureScreenState.UNPROBED || !canUseCoordinates) {
            return snapshot to null
        }
        // M8: when an OCR fallback may be needed, probe once at OCR resolution and reuse that exact
        // screenshot instead of requesting a 64px probe followed immediately by a large screenshot.
        val mayNeedOcr = snapshotOcr?.available() == true &&
            step.type in setOf("tap", "long_press") && !step.target?.text.isNullOrBlank()
        val maxSide = if (mayNeedOcr) 1024 else 64
        if (budgetExpired()) return null to timeoutStep()
        return when (val probe = service.captureSnapshot(
            includeScreenshot = true,
            screenshotMaxSide = maxSide,
            blockSelfPackage = service.packageName,
            deadlineElapsedMs = deadlineElapsedMs,
        )) {
            is CaptureResult.Blocked -> null to StepOutcome.Blocked(
                probe.code, probe.message, probe.packageName,
            )
            is CaptureResult.Error -> null to StepOutcome.Failure(
                "perception_error",
                "无法探测页面截屏能力：${probe.message}",
            )
            is CaptureResult.Ok -> {
                snapshotSafetyError(probe.snapshot)?.let { (code, message) ->
                    return null to StepOutcome.Blocked(code, message, probe.snapshot.packageName)
                }
                ScreenAccessPolicy.systemDialogPackage(probe.snapshot.packageName, probe.snapshot.windowPackages)?.let { pkg ->
                    return null to StepOutcome.Blocked(
                        "needs_user",
                        "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，流程已暂停",
                        pkg,
                    )
                }
                if (expectedPackage.isNotEmpty() && probe.snapshot.packageName != expectedPackage) {
                    return null to StepOutcome.Failure(
                        "wrong_package",
                        "当前前台 App 不是期望的 $expectedPackage（实际：${probe.snapshot.packageName.ifBlank { "未知" }}），未执行动作",
                        targetPackage = expectedPackage,
                        stage = "precondition",
                        // B-02②: keep the pre-probe authorized scene separate from the observed one.
                        scenePackage = snapshot.packageName,
                        sceneWindowIdentity = snapshot.windowIdentity,
                        observedScenePackage = probe.snapshot.packageName,
                        observedSceneWindowIdentity = probe.snapshot.windowIdentity,
                    )
                }
                if (budgetExpired()) return null to timeoutStep()
                if (probe.snapshot.packageName != snapshot.packageName ||
                    probe.snapshot.fingerprint != snapshot.fingerprint
                ) {
                    null to StepOutcome.Failure(
                        "element_not_found",
                        "snapshot_stale：界面在探测期间已变化，未执行动作",
                        scenePackage = snapshot.packageName,
                        sceneWindowIdentity = snapshot.windowIdentity,
                        observedScenePackage = probe.snapshot.packageName,
                        observedSceneWindowIdentity = probe.snapshot.windowIdentity,
                    )
                } else {
                    probe.snapshot to null
                }
            }
        }
    }

    private suspend fun confirmStepIfNeeded(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        path: String,
        risk: StepRisk,
        snapshot: UiSnapshot,
        targetPackage: String,
        approvedSignatures: MutableSet<String>,
        service: DroidCueAccessibilityService,
        blockDeadlineElapsedMs: Long? = null,
        deadlineCode: String = "timeout",
        deadlineMessage: String = "超出剩余时长",
        blockTimeoutCode: String = "repeat_timeout",
        blockTimeoutMessage: String = "重复块超时",
    ): StepOutcome? {
        val actionSummary = step.displayTitle
        val assessment = risk.assessment
        if (assessment.hardProtected) {
            recordFailure(
                workflow, step, path, assessment.reason, "protected_app", elapsedClock(), "", 0, false,
                targetSummaryOverride = targetPackage,
            )
            audit(workflow, step.type, assessment.level.label, "blocked_protected_app", targetPackage, assessment.reason)
            return StepOutcome.Blocked(
                "protected_app", "微信（com.tencent.mm）在硬保护名单中，禁止执行",
                targetPackage, recorded = true,
            )
        }
        if (assessment.level == RiskLevel.SECURITY && ProtectedApps.isSensitive(targetPackage)) {
            recordFailure(
                workflow, step, path, assessment.reason, "sensitive_app", elapsedClock(), "", 0, false,
                targetSummaryOverride = targetPackage,
            )
            audit(workflow, step.type, assessment.level.label, "blocked_sensitive_app", targetPackage, assessment.reason)
            return StepOutcome.Blocked("sensitive_app", assessment.reason, targetPackage, recorded = true)
        }
        if (!assessment.mustConfirm || risk.signature in approvedSignatures) return null
        // (dynamic deadlineFailure is defined below, after the confirmation plan is available)
        // H5-07: resolve the earliest absolute source (task/block/repair) consistently.
        fun deadlineFailure(): StepOutcome.Failure {
            val outcome = deadlineOutcomeNow(
                blockDeadlineElapsedMs,
                blockTimeoutCode,
                blockTimeoutMessage,
            )
            return if (outcome != null) {
                StepOutcome.Failure(outcome.code, outcome.message, targetPackage = targetPackage)
            } else {
                StepOutcome.Failure(deadlineCode, deadlineMessage, targetPackage = targetPackage)
            }
        }
        if (deadlineExpired(blockDeadlineElapsedMs)) return deadlineFailure()
        val baseRequest = buildConfirmation(step, actionSummary, risk.riskText, snapshot, targetPackage, assessment)
        val confirmNow = elapsedClock()
        // M-01: task/block/POST-AI-REPAIR deadlines are all part of the effective confirmation
        // deadline; a run with 1s left after repair must not wait a fresh 60s.
        val confirmPlan = WorkflowFallbackPolicy.confirmationPlan(
            nowElapsedMs = confirmNow,
            requestedTimeoutMs = baseRequest.timeoutMs,
            taskDeadlineElapsedMs = runBudget.deadlineElapsedMs,
            blockDeadlineElapsedMs = blockDeadlineElapsedMs,
            postRepairDeadlineElapsedMs = postRepairDeadlineElapsedMs,
        )
        val request = baseRequest.copy(
            timeoutMs = confirmPlan.timeoutMs,
            deadlineAtMs = confirmPlan.deadlineElapsedMs,
            taskId = _current.value?.id.orEmpty(),
        )
        if (deadlineExpired(blockDeadlineElapsedMs) || request.timeoutMs <= 0L) return deadlineFailure()
        audit(workflow, step.type, assessment.level.label, "confirmation_requested", targetPackage, actionSummary)
        updateProgress("等待确认：$actionSummary")
        val choice = confirmationManager.request(request, cancelCheck = { cancelRequested })
        updateProgress("$path $actionSummary")
        if (!workflowGenerationCurrent()) return StepOutcome.Cancelled("data_cleared")
        if (deadlineExpired(blockDeadlineElapsedMs) && choice == ConfirmationChoice.TIMEOUT) {
            val failure = deadlineFailure()
            audit(workflow, step.type, assessment.level.label, "timeout", targetPackage, failure.message)
            recordDenied(workflow, step, path, failure.message)
            return failure
        }
        return when (choice) {
            ConfirmationChoice.APPROVED -> {
                audit(workflow, step.type, assessment.level.label, "approved_by_user", targetPackage, actionSummary)
                approvedSignatures += risk.signature
                // Return to the confirmed app when the dialog brought DroidCue to the foreground.
                // M-01: the restore wait is clipped by the remaining task/block budget.
                if (step.type != "launch_app" && targetPackage.isNotBlank()) {
                    val resumeRemaining = deadlineRemainingMs(blockDeadlineElapsedMs)
                    val resumeDeadline = effectiveDeadlineMs(blockDeadlineElapsedMs)
                    if (resumeRemaining > 0L) {
                        service.returnToForeground(
                            targetPackage,
                            timeoutMs = ForegroundRestorePolicy.boundedWaitMs(resumeRemaining),
                            guard = ActionDispatchGuard(
                                isCancelled = { cancelRequested || !workflowGenerationCurrent() },
                                isBudgetExpired = { deadlineExpired(blockDeadlineElapsedMs) },
                                deadlineElapsedMs = resumeDeadline,
                                budgetMaxDurationMs = runBudget.maxDurationMs ?: AgentLoopPolicy.TASK_MAX_DURATION_MS,
                            ),
                            deadlineElapsedMs = resumeDeadline,
                        )
                    }
                }
                if (deadlineExpired(blockDeadlineElapsedMs)) return deadlineFailure()
                null
            }
            ConfirmationChoice.DENIED -> {
                audit(workflow, step.type, assessment.level.label, "denied_by_user", targetPackage, actionSummary)
                recordDenied(workflow, step, path, "用户拒绝确认，未执行该动作")
                StepOutcome.Cancelled("confirmation_rejected")
            }
            ConfirmationChoice.TIMEOUT -> {
                if (budgetExpired()) {
                    audit(workflow, step.type, assessment.level.label, "timeout", targetPackage, budgetTimeoutMessage())
                    recordDenied(workflow, step, path, budgetTimeoutMessage())
                    return StepOutcome.Failure("timeout", budgetTimeoutMessage(), targetPackage = targetPackage)
                }
                if (deadlineExpired(blockDeadlineElapsedMs)) return deadlineFailure()
                audit(workflow, step.type, assessment.level.label, "confirmation_timeout", targetPackage, actionSummary)
                recordDenied(
                    workflow,
                    step,
                    path,
                    "${AgentLoopPolicy.durationLimitLabel(request.timeoutMs)}未确认，已自动拒绝",
                )
                StepOutcome.Cancelled("confirmation_timeout")
            }
            ConfirmationChoice.TAKE_OVER -> {
                audit(workflow, step.type, assessment.level.label, "take_over", targetPackage, actionSummary)
                recordDenied(workflow, step, path, "已交给你自己操作，任务暂停")
                StepOutcome.Cancelled("take_over")
            }
            ConfirmationChoice.CANCELLED -> StepOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
        }
    }

    private suspend fun executeSingleStep(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        path: String,
        settings: AppSettings,
        service: DroidCueAccessibilityService,
        blockDeadlineElapsedMs: Long? = null,
        blockTimeoutCode: String = "repeat_timeout",
        blockTimeoutMessage: String = "重复块超时",
        isLastStep: Boolean = false,
    ): StepOutcome {
        val earlyTargetPackage = step.packageName.orEmpty()
        // B2/阻断3: establish the original step intent risk BEFORE any target resolution; it is
        // accumulated with every live-scene observation below and passed structured to AI repair.
        stepOriginalRiskForFallback = WorkflowFallbackPolicy.originalStepRisk(
            step = step,
            targetPackage = earlyTargetPackage,
            policy = workflow.policy,
            settings = settings,
            safetyGate = safetyGate,
        )
        fun deadlineOutcomeNowHere(): WorkflowDeadlineOutcome =
            deadlineOutcomeNow(blockDeadlineElapsedMs, blockTimeoutCode, blockTimeoutMessage)
                ?: WorkflowDeadlineOutcome("timeout", budgetTimeoutMessage())
        fun deadlineCodeNow(): String = deadlineOutcomeNowHere().code
        fun deadlineMessageNow(): String = deadlineOutcomeNowHere().message
        if (!workflowGenerationCurrent()) return StepOutcome.Cancelled("data_cleared")
        if (cancelRequested) return StepOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
        if (deadlineExpired(blockDeadlineElapsedMs)) {
            return StepOutcome.Failure(deadlineCodeNow(), deadlineMessageNow(), targetPackage = earlyTargetPackage)
        }
        if (step.waitBeforeMs > 0) {
            val wait = boundedTimeoutMs(step.waitBeforeMs.coerceIn(0, 10_000), blockDeadlineElapsedMs)
            if (wait > 0L) pause(wait)
            // H19-02: re-check the run's fixed data epoch after every wait before continuing.
            if (!workflowGenerationCurrent()) return StepOutcome.Cancelled("data_cleared")
            if (cancelRequested) return StepOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
            if (deadlineExpired(blockDeadlineElapsedMs)) {
                return StepOutcome.Failure(deadlineCodeNow(), deadlineMessageNow(), targetPackage = earlyTargetPackage)
            }
        }
        updateProgress("$path ${step.displayTitle}")
        val started = elapsedClock()
        var attempt = 0
        var lastError = ""
        var lastCode = "action_failed"
        var lastStage = "pre_dispatch"
        var lastDispatched = false
        var lastRecorded = false
        var lastLocalWaitDeadline: Long? = null
        // B-02: independent actual execution-scene constraints captured for the repair request.
        var failureScenePackage = ""
        var failureSceneWindow = ""
        var failureInputTarget: ElementTargetSpec? = null
        // B-02/H-02: first resolved input receiver pins package/window/full receiver identity for
        // every retry of this step; a stale retry can never rebind to another app/window/field.
        var boundInputSpec: ElementTargetSpec? = null
        var boundInputPackage = ""
        var boundInputWindow = ""
        // B-02②: original authorized scene (package/window/target) is kept separate from any
        // failure-time observed foreground; observed facts are diagnostic only.
        var authorizedScenePackage = ""
        var authorizedSceneWindow = ""
        var observedScenePackage = ""
        var observedSceneWindow = ""
        var verifiedPreconditionScene: VerifiedPreconditionScene? = null
        val selfPackage = runCatching { service.packageName }.getOrDefault("")
        val screenlessGlobalKey = step.type == "press_key" &&
            (step.key ?: "").trim().lowercase() in WORKFLOW_GLOBAL_KEYS
        val foregroundIsSelf = selfPackage.isNotEmpty() &&
            runCatching { service.currentForegroundPackage() }.getOrNull() == selfPackage
        // Global system keys never read or depend on the current UI; allow them from DroidCue's
        // own screen (e.g. a saved "return home" automation triggered from the app).
        val screenlessFromSelf = screenlessGlobalKey && (
            step.packageName.isNullOrBlank() || step.packageName == selfPackage || foregroundIsSelf
        )

        fun failureNow(
            code: String,
            message: String,
            dispatched: Boolean = false,
            targetPkg: String = earlyTargetPackage,
            stage: String = if (dispatched) "post_dispatch" else "pre_dispatch",
            record: Boolean = true,
            recordedAt: Long = started,
            precheck: String = "",
            atAttempt: Int = attempt,
            localDeadlineElapsedMs: Long? = null,
        ): StepOutcome.Failure {
            if (record) {
                recordFailure(workflow, step, path, message, code, recordedAt, precheck, atAttempt, dispatched)
            }
            return StepOutcome.Failure(
                code, message, dispatched, atAttempt, targetPkg, record, stage,
                scenePackage = failureScenePackage,
                sceneWindowIdentity = failureSceneWindow,
                inputTarget = failureInputTarget,
                observedScenePackage = observedScenePackage,
                observedSceneWindowIdentity = observedSceneWindow,
                localDeadlineElapsedMs = localDeadlineElapsedMs,
            )
        }
        fun deadlineFailureNow(
            dispatched: Boolean,
            atAttempt: Int,
            precheck: String,
            targetPkg: String,
            recordedAt: Long,
            localDeadlineElapsedMs: Long? = null,
            localTimeoutCode: String = "local_timeout",
            localTimeoutMessage: String = "等待超时",
        ): StepOutcome.Failure {
            val localOutcome = if (localDeadlineElapsedMs != null) {
                deadlineOutcomeNow(
                    blockDeadlineElapsedMs, blockTimeoutCode, blockTimeoutMessage,
                    localDeadlineElapsedMs, localTimeoutCode, localTimeoutMessage,
                )
            } else {
                null
            }
            return failureNow(
                code = localOutcome?.code ?: deadlineCodeNow(),
                message = localOutcome?.message ?: deadlineMessageNow(),
                dispatched = dispatched,
                targetPkg = targetPkg,
                stage = if (dispatched) "post_dispatch" else "pre_dispatch",
                record = true,
                recordedAt = recordedAt,
                precheck = precheck,
                atAttempt = atAttempt,
                localDeadlineElapsedMs = localDeadlineElapsedMs,
            )
        }
        fun withAttempt(
            failure: StepOutcome.Failure,
            targetPkg: String,
            atAttempt: Int,
            stage: String = if (failure.dispatched) "post_dispatch" else "pre_dispatch",
        ): StepOutcome.Failure = failure.copy(
            attempt = if (failure.attempt > 0) failure.attempt else atAttempt,
            targetPackage = failure.targetPackage.ifBlank { targetPkg },
            stage = if (failure.stage != "pre_dispatch") failure.stage else stage,
        )
        fun declaredPackageMismatch(
            snap: UiSnapshot,
            atAttempt: Int = attempt,
            precheck: String = "",
        ): StepOutcome.Failure? {
            if (step.type == "launch_app") return null
            val expected = step.packageName?.trim().orEmpty()
            if (expected.isEmpty()) return null
            val wrongPackage = snap.packageName != expected
            val wrongWindow = snap.packageName == expected && snap.windowPackages.isNotEmpty() &&
                expected !in snap.windowPackages
            if (!wrongPackage && !wrongWindow) return null
            // B-02②: keep the observed wrong foreground separate from any authorized scene.
            observedScenePackage = snap.packageName
            observedSceneWindow = snap.windowIdentity
            val actual = snap.packageName.ifBlank { "未知" }
            val message = if (wrongWindow) {
                "当前窗口上下文不包含期望应用 $expected（实际：$actual），未执行动作"
            } else {
                "当前前台 App 不是期望的 $expected（实际：$actual），未执行动作"
            }
            return failureNow(
                "wrong_package", message,
                targetPkg = earlyTargetPackage, stage = "precondition",
                recordedAt = started, precheck = precheck, atAttempt = atAttempt,
            )
        }
        fun authorizeScene(snap: UiSnapshot) {
            if (authorizedScenePackage.isBlank()) {
                authorizedScenePackage = verifiedPreconditionScene?.packageName?.takeIf { it.isNotBlank() }
                    ?: snap.packageName
            }
            if (authorizedSceneWindow.isBlank()) {
                authorizedSceneWindow = verifiedPreconditionScene?.windowIdentity?.takeIf { it.isNotBlank() }
                    ?: snap.windowIdentity
            }
            if (failureScenePackage.isBlank()) failureScenePackage = authorizedScenePackage
            if (failureSceneWindow.isBlank()) failureSceneWindow = authorizedSceneWindow
            if (failureInputTarget == null) failureInputTarget = verifiedPreconditionScene?.inputReceiver
        }
        fun authorizedSceneMismatch(
            snap: UiSnapshot,
            atAttempt: Int,
            precheck: String = "",
        ): StepOutcome.Failure? {
            if (step.type == "launch_app") return null
            val scenePkg = authorizedScenePackage.ifBlank { verifiedPreconditionScene?.packageName.orEmpty() }
            val sceneWin = authorizedSceneWindow.ifBlank { verifiedPreconditionScene?.windowIdentity.orEmpty() }
            val pkgChanged = scenePkg.isNotEmpty() && snap.packageName != scenePkg
            val winChanged = !pkgChanged && sceneWin.isNotEmpty() &&
                snap.windowIdentity.isNotEmpty() && snap.windowIdentity != sceneWin
            if (!pkgChanged && !winChanged) return null
            observedScenePackage = snap.packageName
            observedSceneWindow = snap.windowIdentity
            if (scenePkg.isNotEmpty()) failureScenePackage = scenePkg
            if (sceneWin.isNotEmpty()) failureSceneWindow = sceneWin
            if (failureInputTarget == null) failureInputTarget = verifiedPreconditionScene?.inputReceiver
            val detail = if (pkgChanged) {
                "当前前台应用为 ${snap.packageName.ifBlank { "未知" }}，原授权应用为 $scenePkg"
            } else {
                "当前窗口为 ${snap.windowIdentity}，原授权窗口为 $sceneWin"
            }
            return failureNow(
                "wrong_package",
                "snapshot_stale：执行现场已变化（$detail），未执行动作",
                targetPkg = earlyTargetPackage, stage = "precondition",
                recordedAt = started, precheck = precheck, atAttempt = atAttempt,
            )
        }
        fun authorizedTypeTargetFrom(snap: UiSnapshot, sceneWindow: String): ElementTargetSpec? {
            if (step.type != "type") return null
            val selector = step.target ?: return null
            val element = snap.find(selector)?.takeIf { it.source != "ocr" && it.editable } ?: return null
            val spec = ElementTargetResolver.specOf(element)
            return if (spec.windowIdentity.isBlank() && sceneWindow.isNotBlank()) {
                spec.copy(windowIdentity = sceneWindow)
            } else {
                spec
            }
        }

        if (step.precondition != null) {
            // M7-01: keep the step's own raw timeout as the local deadline; task/repair/block
            // deadlines stay independent absolute sources inside waitForFeature.
            val preconditionTimeout = step.timeoutMs
            if (deadlineExpired(blockDeadlineElapsedMs)) {
                return StepOutcome.Failure(deadlineCodeNow(), deadlineMessageNow(), targetPackage = earlyTargetPackage)
            }
            when (
                val pre = waitForFeature(
                    service, step.precondition, preconditionTimeout, "precondition_timeout",
                    deadlineElapsedMs = blockDeadlineElapsedMs,
                )
            ) {
                is FeatureWait.Found -> {
                    // B-02①: pin the verified precondition scene (package/window/input receiver) so
                    // a foreground/window or same-window field switch can never bind a new receiver.
                    val snap = pre.snapshot
                    val selector = step.precondition.selector
                        ?: step.precondition.text?.takeIf { it.isNotBlank() }?.let { Selector(text = it) }
                    val matched = selector?.let { snap.find(it) }?.takeIf { it.source != "ocr" }
                    val targetSpec = matched?.let { el ->
                        ElementTargetResolver.specOf(el).let { spec ->
                            if (spec.windowIdentity.isBlank() && snap.windowIdentity.isNotBlank()) {
                                spec.copy(windowIdentity = snap.windowIdentity)
                            } else {
                                spec
                            }
                        }
                    }
                    val stepTarget = step.target
                    // Only a unique editable element that is ALSO the original step's target is an
                    // input receiver binding; a title/non-input precondition stays a scene constraint.
                    val inputReceiver = if (step.type == "type" && matched != null && matched.editable &&
                        stepTarget != null && !stepTarget.isEmpty && targetSpec != null
                    ) {
                        val original = snap.find(stepTarget)?.takeIf { it.source != "ocr" && it.editable }
                        if (original?.id == matched.id) targetSpec else null
                    } else {
                        null
                    }
                    verifiedPreconditionScene = VerifiedPreconditionScene(
                        packageName = snap.packageName,
                        windowIdentity = snap.windowIdentity,
                        inputReceiver = inputReceiver,
                    )
                }
                is FeatureWait.Blocked -> return StepOutcome.Blocked(
                    pre.code, pre.message, pre.packageName, pendingVerify = false,
                )
                is FeatureWait.Timeout -> {
                    val localDeadline = pre.localDeadlineElapsedMs
                    if (localDeadline != null && elapsedClock() >= localDeadline &&
                        isLocalDeadlineEarliest(localDeadline, blockDeadlineElapsedMs)
                    ) {
                        recordFailure(
                            workflow, step, path, "前置等待超时：${step.precondition.display}",
                            "precondition_timeout", started, attempt = 0,
                        )
                        return StepOutcome.Failure(
                            "precondition_timeout", pre.message, attempt = 0,
                            targetPackage = earlyTargetPackage, recorded = true, stage = "precondition",
                            localDeadlineElapsedMs = localDeadline,
                        )
                    }
                    if (deadlineExpired(blockDeadlineElapsedMs)) {
                        val resolved = deadlineOutcomeNow(
                            blockDeadlineElapsedMs, blockTimeoutCode, blockTimeoutMessage,
                            localDeadline, "precondition_timeout", pre.message,
                        )
                        return StepOutcome.Failure(
                            resolved?.code ?: deadlineCodeNow(),
                            resolved?.message ?: deadlineMessageNow(),
                            targetPackage = earlyTargetPackage,
                            localDeadlineElapsedMs = localDeadline,
                        )
                    }
                    recordFailure(
                        workflow, step, path, "前置等待超时：${step.precondition.display}",
                        "precondition_timeout", started, attempt = 0,
                    )
                    return StepOutcome.Failure(
                        "precondition_timeout", pre.message, attempt = 0,
                        targetPackage = earlyTargetPackage, recorded = true, stage = "precondition",
                        localDeadlineElapsedMs = localDeadline,
                    )
                }
            }
        }

        // Verify foreground package when the step is bound to a package (launch_app is the transition itself).
        if (step.type != "launch_app" && !step.packageName.isNullOrBlank() && !screenlessFromSelf) {
            val expectedPkg = step.packageName!!
            if (ProtectedApps.isHardProtected(expectedPkg)) {
                return StepOutcome.Blocked("protected_app", "步骤指向微信硬保护名单，拒绝执行", expectedPkg)
            }
            if (deadlineExpired(blockDeadlineElapsedMs)) {
                return StepOutcome.Failure(deadlineCodeNow(), deadlineMessageNow(), targetPackage = earlyTargetPackage)
            }
            // A saved workflow may start with screen actions bound to the target app (e.g. a Live
            // clip converted to automation without a leading launch_app). When it is triggered
            // from DroidCue's own screen, self-app protection must not block the launch: bring the
            // bound app to the foreground before the existing package verification.
            if (foregroundIsSelf && selfPackage.isNotEmpty() && expectedPkg != selfPackage) {
                val launchGuard = ActionDispatchGuard(
                    isCancelled = { cancelRequested || !workflowGenerationCurrent() },
                    isBudgetExpired = { deadlineExpired(blockDeadlineElapsedMs) },
                    deadlineElapsedMs = effectiveDeadlineMs(blockDeadlineElapsedMs),
                    budgetMaxDurationMs = runBudget.maxDurationMs ?: AgentLoopPolicy.TASK_MAX_DURATION_MS,
                )
                when (val launched = service.launchApp(expectedPkg, launchGuard)) {
                    is ActionResult.Success -> Unit
                    is ActionResult.Blocked -> return StepOutcome.Blocked(
                        launched.packageName.ifBlank { expectedPkg }, launched.code, launched.message,
                    )
                    is ActionResult.TakeOver -> return StepOutcome.Blocked(
                        "take_over", launched.message, launched.packageName.ifBlank { expectedPkg },
                    )
                    is ActionResult.Failure -> return failureNow(
                        "launch_failed", launched.message, targetPkg = expectedPkg, stage = "precondition",
                    )
                }
                if (!workflowGenerationCurrent()) return StepOutcome.Cancelled("data_cleared")
                if (cancelRequested) return StepOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
                if (deadlineExpired(blockDeadlineElapsedMs)) {
                    return StepOutcome.Failure(deadlineCodeNow(), deadlineMessageNow(), targetPackage = earlyTargetPackage)
                }
            }
            // M7-01: raw local package wait; outer deadlines stay independent absolute sources.
            val packageTimeout = 2000L
            val packageOutcome = awaitPackage(service, expectedPkg, packageTimeout, blockDeadlineElapsedMs)
            // H19-02: a clear that succeeded while waiting for the foreground app revokes this run.
            if (!workflowGenerationCurrent()) return StepOutcome.Cancelled("data_cleared")
            if (cancelRequested) return StepOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
            when (packageOutcome) {
                is PackageCheck.Blocked -> return StepOutcome.Blocked(
                    packageOutcome.code, packageOutcome.message, packageOutcome.packageName.ifBlank { expectedPkg },
                )
                is PackageCheck.Match -> Unit
                is PackageCheck.Mismatch -> {
                    val localDeadline = packageOutcome.localDeadlineElapsedMs
                    // Outer task/repeat/repair deadline is a hard boundary: if it already expired
                    // when the package wait returned, report that timeout source rather than
                    // mislabelling the same expired wait as a wrong foreground package.
                    if (deadlineExpired(blockDeadlineElapsedMs)) {
                        val resolved = deadlineOutcomeNow(
                            blockDeadlineElapsedMs, blockTimeoutCode, blockTimeoutMessage,
                        )
                        return StepOutcome.Failure(
                            resolved?.code ?: deadlineCodeNow(),
                            resolved?.message ?: deadlineMessageNow(),
                            targetPackage = earlyTargetPackage,
                        )
                    }
                    if (localDeadline != null && elapsedClock() >= localDeadline &&
                        isLocalDeadlineEarliest(localDeadline, blockDeadlineElapsedMs)
                    ) {
                        observedScenePackage = packageOutcome.actualPackage
                        return failureNow(
                            "wrong_package", packageOutcome.message,
                            targetPkg = earlyTargetPackage, stage = "precondition", atAttempt = 0,
                            localDeadlineElapsedMs = localDeadline,
                        )
                    }
                    observedScenePackage = packageOutcome.actualPackage
                    return failureNow(
                        "wrong_package", packageOutcome.message,
                        targetPkg = earlyTargetPackage, stage = "precondition", atAttempt = 0,
                        localDeadlineElapsedMs = localDeadline,
                    )
                }
            }
        }

        val initialCapture = if (step.type == "launch_app" || screenlessFromSelf) {
            // Navigation does not read the current screen, so it stays usable from DroidCue's own UI.
            UiSnapshot(
                id = "workflow-nav",
                packageName = "",
                windowPackages = emptyList(),
                width = 0,
                height = 0,
                rotation = 0,
                timestamp = System.currentTimeMillis(),
                elements = emptyList(),
                pageText = "",
                fingerprint = "",
                busy = false,
                hasSensitiveField = false,
                windowIdentity = "",
            )
        } else {
            when (val cap = service.captureSnapshot(
                includeScreenshot = false,
                blockSelfPackage = service.packageName,
                deadlineElapsedMs = effectiveDeadlineMs(blockDeadlineElapsedMs),
            )) {
                is CaptureResult.Blocked -> return StepOutcome.Blocked(cap.code, cap.message, cap.packageName)
                is CaptureResult.Error -> {
                    recordFailure(workflow, step, path, cap.message, "perception_error", started, attempt = 0)
                    return StepOutcome.Failure(
                        "perception_error", cap.message, attempt = 0,
                        targetPackage = earlyTargetPackage, recorded = true,
                    )
                }
                is CaptureResult.Ok -> {
                    snapshotSafetyError(cap.snapshot)?.let { (code, message) ->
                        return StepOutcome.Blocked(code, message, cap.snapshot.packageName)
                    }
                    // H17: a system permission/install dialog is never automated (needs_user).
                    ScreenAccessPolicy.systemDialogPackage(cap.snapshot.packageName, cap.snapshot.windowPackages)?.let { pkg ->
                        return StepOutcome.Blocked(
                            "needs_user",
                            "当前是系统权限/安装弹窗（$pkg），不会代替用户授权，流程已暂停",
                            pkg,
                        )
                    }
                    // B-02: waiting for package A then re-capturing must still verify the ACTUAL
                    // foreground package is A (a switch to B during capture must fail closed).
                    declaredPackageMismatch(cap.snapshot)?.let { return it }
                    if (step.type != "launch_app" && !screenlessFromSelf) {
                        authorizedSceneMismatch(
                            cap.snapshot, atAttempt = 0,
                            precheck = "snapshot ${cap.snapshot.id} · ${cap.snapshot.fingerprint}",
                        )?.let { return it }
                        authorizeScene(cap.snapshot)
                    }
                    cap.snapshot
                }
            }
        }
        if (deadlineExpired(blockDeadlineElapsedMs)) {
            return StepOutcome.Failure(deadlineCodeNow(), deadlineMessageNow(), targetPackage = earlyTargetPackage)
        }

        val actionSummary = step.displayTitle
        val targetPackage = when {
            screenlessFromSelf -> step.packageName ?: selfPackage
            step.type == "launch_app" -> step.packageName.orEmpty()
            else -> step.packageName ?: initialCapture.packageName
        }

        // Probe screenshot capability once before the initial assessment so the assessed snapshot
        // and the first attempt use the exact same observation (no duplicate confirmation).
        val (initialProbed, initialProbeFailure) = probeForStep(
            service, step, initialCapture, deadlineElapsedMs = effectiveDeadlineMs(blockDeadlineElapsedMs),
            expectedPackage = step.packageName?.trim().orEmpty(),
        )
        if (initialProbeFailure != null) {
            return when (initialProbeFailure) {
                is StepOutcome.Failure -> withAttempt(initialProbeFailure, targetPackage, 0)
                else -> initialProbeFailure
            }
        }
        val initialActionSnap = initialProbed!!
        if (step.type != "launch_app" && !screenlessFromSelf) {
            snapshotSafetyError(initialActionSnap)?.let { (code, message) ->
                return StepOutcome.Blocked(code, message, initialActionSnap.packageName)
            }
            ScreenAccessPolicy.systemDialogPackage(initialActionSnap.packageName, initialActionSnap.windowPackages)?.let { pkg ->
                return StepOutcome.Blocked(
                    "needs_user",
                    "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，流程已暂停",
                    pkg,
                )
            }
            declaredPackageMismatch(initialActionSnap)?.let { return it }
            authorizedSceneMismatch(
                initialActionSnap, atAttempt = attempt,
                precheck = "snapshot ${initialActionSnap.id} · ${initialActionSnap.fingerprint}",
            )?.let { return it }
            authorizeScene(initialActionSnap)
        }
        if (deadlineExpired(blockDeadlineElapsedMs)) {
            return StepOutcome.Failure(deadlineCodeNow(), deadlineMessageNow(), targetPackage = targetPackage)
        }
        val approvedSignatures = mutableSetOf<String>()
        val (initialRisk, initialRiskFailure) = resolveStepRisk(
            workflow, step, initialActionSnap, settings, targetPackage, service,
            deadlineElapsedMs = effectiveDeadlineMs(blockDeadlineElapsedMs),
        )
        if (deadlineExpired(blockDeadlineElapsedMs)) {
            return StepOutcome.Failure(deadlineCodeNow(), deadlineMessageNow(), targetPackage = targetPackage)
        }
        if (initialRiskFailure != null) {
            return when (initialRiskFailure) {
                is StepOutcome.Failure -> withAttempt(initialRiskFailure, targetPackage, 0)
                else -> initialRiskFailure
            }
        }
        val initialRiskSafe = initialRisk!!
        stepOriginalRiskForFallback = WorkflowRepairRiskPolicy.accumulate(
            base = stepOriginalRiskForFallback,
            liveRiskText = initialRiskSafe.riskText,
            liveAssessment = initialRiskSafe.assessment,
            uncertain = initialRiskSafe.pointUnidentified || initialRiskSafe.weakBoundsFallback ||
                initialRiskSafe.ocrTarget?.let { initialRiskSafe.pointUnidentified } == true,
        )
        confirmStepIfNeeded(
            workflow, step, path, initialRiskSafe, initialActionSnap, targetPackage, approvedSignatures, service,
            blockDeadlineElapsedMs = blockDeadlineElapsedMs,
            deadlineCode = deadlineCodeNow(),
            deadlineMessage = deadlineMessageNow(),
            blockTimeoutCode = blockTimeoutCode,
            blockTimeoutMessage = blockTimeoutMessage,
        )?.let { outcome ->
            return when (outcome) {
                is StepOutcome.Failure -> withAttempt(outcome, targetPackage, 0)
                else -> outcome
            }
        }
        // H19-02: confirmation may have waited across a successful clear; never dispatch old work.
        if (!workflowGenerationCurrent()) return StepOutcome.Cancelled("data_cleared")
        if (cancelRequested) return StepOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
        if (deadlineExpired(blockDeadlineElapsedMs)) {
            return StepOutcome.Failure(deadlineCodeNow(), deadlineMessageNow(), targetPackage = targetPackage)
        }

        val maxAttempts = if (initialRiskSafe.assessment.level != RiskLevel.NONE) 1 else (step.retry.coerceIn(0, 5) + 1)
        while (attempt < maxAttempts) {
            if (!workflowGenerationCurrent()) return StepOutcome.Cancelled("data_cleared")
            if (cancelRequested) return StepOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
            if (deadlineExpired(blockDeadlineElapsedMs)) {
                return deadlineFailureNow(false, attempt, "", targetPackage, elapsedClock())
            }
            attempt++
            val attemptStart = elapsedClock()
            val snapshot = if (attempt == 1) {
                initialActionSnap
            } else {
                when (val cap = service.captureSnapshot(
                    false,
                    blockSelfPackage = service.packageName,
                    deadlineElapsedMs = effectiveDeadlineMs(blockDeadlineElapsedMs),
                )) {
                    is CaptureResult.Blocked -> return StepOutcome.Blocked(cap.code, cap.message, cap.packageName)
                    is CaptureResult.Error -> {
                        if (deadlineExpired(blockDeadlineElapsedMs)) {
                            return deadlineFailureNow(false, attempt, "", targetPackage, attemptStart)
                        }
                        lastError = cap.message
                        lastCode = "perception_error"
                        lastStage = "pre_dispatch"
                        lastDispatched = false
                        lastRecorded = false
                        if (!delayWithinDeadline(step.backoffMs.coerceIn(0, 5000), blockDeadlineElapsedMs)) {
                            return deadlineFailureNow(false, attempt, "", targetPackage, attemptStart)
                        }
                        continue
                    }
                    is CaptureResult.Ok -> cap.snapshot
                }
            }
            if (step.type != "launch_app" && !screenlessFromSelf) {
                snapshotSafetyError(snapshot)?.let { (code, message) ->
                    return StepOutcome.Blocked(code, message, snapshot.packageName)
                }
                ScreenAccessPolicy.systemDialogPackage(snapshot.packageName, snapshot.windowPackages)?.let { pkg ->
                    return StepOutcome.Blocked(
                        "needs_user",
                        "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，流程已暂停",
                        pkg,
                    )
                }
                declaredPackageMismatch(snapshot)?.let { return it }
                authorizedSceneMismatch(
                    snapshot, atAttempt = attempt,
                    precheck = "snapshot ${snapshot.id} · ${snapshot.fingerprint}",
                )?.let { return it }
            }
            if (deadlineExpired(blockDeadlineElapsedMs)) {
                return deadlineFailureNow(false, attempt, "", targetPackage, attemptStart)
            }
            val precheckText = "snapshot ${snapshot.id} · ${snapshot.fingerprint}"
            val (probed, probeFailure) = probeForStep(
                service, step, snapshot, deadlineElapsedMs = effectiveDeadlineMs(blockDeadlineElapsedMs),
                expectedPackage = step.packageName?.trim().orEmpty(),
            )
            if (probeFailure != null) {
                return when (probeFailure) {
                    is StepOutcome.Failure -> withAttempt(probeFailure, targetPackage, attempt)
                    else -> probeFailure
                }
            }
            val actionSnapshot = probed!!
            if (deadlineExpired(blockDeadlineElapsedMs)) {
                return deadlineFailureNow(false, attempt, precheckText, targetPackage, attemptStart)
            }
            if (step.type != "launch_app" && !screenlessFromSelf) {
                snapshotSafetyError(actionSnapshot)?.let { (code, message) ->
                    return StepOutcome.Blocked(code, message, actionSnapshot.packageName)
                }
                ScreenAccessPolicy.systemDialogPackage(actionSnapshot.packageName, actionSnapshot.windowPackages)?.let { pkg ->
                    return StepOutcome.Blocked(
                        "needs_user",
                        "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，流程已暂停",
                        pkg,
                    )
                }
                declaredPackageMismatch(actionSnapshot)?.let { return it }
                authorizedSceneMismatch(
                    actionSnapshot, atAttempt = attempt, precheck = precheckText,
                )?.let { return it }
            }
            // H7: the first attempt reuses the assessment already confirmed for the exact same
            // snapshot (dispatch guards re-verify screen identity); retries re-assess the ACTUAL
            // target over the full live node range and require a fresh confirmation on upgrade.
            val riskNow = if (attempt == 1) {
                initialRiskSafe
            } else {
                val (freshRisk, freshFailure) = resolveStepRisk(
                    workflow, step, actionSnapshot, settings, targetPackage, service,
                    deadlineElapsedMs = effectiveDeadlineMs(blockDeadlineElapsedMs),
                )
                if (deadlineExpired(blockDeadlineElapsedMs)) {
                    return deadlineFailureNow(false, attempt, precheckText, targetPackage, elapsedClock())
                }
                if (freshFailure != null) {
                    return when (freshFailure) {
                        is StepOutcome.Failure -> withAttempt(freshFailure, targetPackage, attempt)
                        else -> freshFailure
                    }
                }
                stepOriginalRiskForFallback = WorkflowRepairRiskPolicy.accumulate(
                    base = stepOriginalRiskForFallback,
                    liveRiskText = freshRisk!!.riskText,
                    liveAssessment = freshRisk.assessment,
                    uncertain = freshRisk.pointUnidentified || freshRisk.weakBoundsFallback ||
                        freshRisk.ocrTarget?.let { freshRisk.pointUnidentified } == true,
                )
                freshRisk
            }
            if (deadlineExpired(blockDeadlineElapsedMs)) {
                return deadlineFailureNow(false, attempt, precheckText, targetPackage, attemptStart)
            }
            confirmStepIfNeeded(
                workflow, step, path, riskNow, actionSnapshot, targetPackage, approvedSignatures, service,
                blockDeadlineElapsedMs = blockDeadlineElapsedMs,
                deadlineCode = deadlineCodeNow(),
                deadlineMessage = deadlineMessageNow(),
                blockTimeoutCode = blockTimeoutCode,
                blockTimeoutMessage = blockTimeoutMessage,
            )?.let { outcome ->
                return when (outcome) {
                    is StepOutcome.Failure -> withAttempt(outcome, targetPackage, attempt)
                    else -> outcome
                }
            }
            // H19-02: confirmation result is re-validated against this run's fixed epoch before
            // input binding/dispatch; a confirmed action must never run after a successful clear.
            if (!workflowGenerationCurrent()) return StepOutcome.Cancelled("data_cleared")
            if (cancelRequested) return StepOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
            if (deadlineExpired(blockDeadlineElapsedMs)) {
                return deadlineFailureNow(false, attempt, precheckText, targetPackage, attemptStart)
            }
            // B-02/H-02: capture the REAL input receiver identity before dispatch (bound to the
            // package/window and target element selected from the full live node range). Once the
            // first receiver is resolved, all retries must keep that exact package/window/form/
            // bounds identity; a foreground switch to another app/window is refused, never rebound.
            var inputTargetSpec: ElementTargetSpec? = null
            var inputReceiverForAttempt: ScreenElement? = null
            val scenePkg = authorizedScenePackage.ifBlank { actionSnapshot.packageName }
            val sceneWin = authorizedSceneWindow.ifBlank { actionSnapshot.windowIdentity }
            if (step.type == "type" && step.target != null) {
                if (boundInputSpec == null) {
                    verifiedPreconditionScene?.inputReceiver?.let { preBound ->
                        boundInputSpec = preBound
                        boundInputPackage = verifiedPreconditionScene.packageName.ifBlank { scenePkg }
                        boundInputWindow = preBound.windowIdentity.ifBlank {
                            verifiedPreconditionScene.windowIdentity.ifBlank { sceneWin }
                        }
                        if (failureInputTarget == null) failureInputTarget = preBound
                    }
                }
                val bound = boundInputSpec
                if (bound != null) {
                    if (actionSnapshot.packageName != boundInputPackage ||
                        (boundInputWindow.isNotEmpty() &&
                            (actionSnapshot.windowIdentity.isEmpty() || actionSnapshot.windowIdentity != boundInputWindow))
                    ) {
                        observedScenePackage = actionSnapshot.packageName
                        observedSceneWindow = actionSnapshot.windowIdentity
                        failureScenePackage = boundInputPackage
                        failureSceneWindow = boundInputWindow
                        failureInputTarget = bound
                        return failureNow(
                            "wrong_package",
                            "snapshot_stale：原输入接收者所在应用/窗口已变化（当前 ${actionSnapshot.packageName.ifBlank { "未知" }}），拒绝写入其他应用/窗口，未执行动作",
                            targetPkg = earlyTargetPackage, stage = "precondition",
                            recordedAt = attemptStart, precheck = precheckText, atAttempt = attempt,
                        )
                    }
                }
                val scope = service.resolveLiveTargetScope(step.target)
                val scopePkg = scope.packageName.ifBlank { actionSnapshot.packageName }
                val scopeWindow = scope.windowIdentity.ifBlank { actionSnapshot.windowIdentity }
                if (scopePkg != scenePkg || (scopeWindow.isNotEmpty() && sceneWin.isNotEmpty() && scopeWindow != sceneWin)) {
                    observedScenePackage = scopePkg
                    observedSceneWindow = scopeWindow
                }
                if (scopePkg != actionSnapshot.packageName ||
                    scope.windowVersion != actionSnapshot.windowVersion ||
                    scope.contentVersion != actionSnapshot.contentVersion ||
                    (scopePkg.isNotBlank() && scopePkg != scenePkg) ||
                    (scopeWindow.isNotBlank() && sceneWin.isNotBlank() && scopeWindow != sceneWin)
                ) {
                    // B-02②: scope discontinuity must NEVER bind the newly observed target/window
                    // as the original authorization; keep the pre-action authorized scene.
                    failureScenePackage = scenePkg
                    failureSceneWindow = sceneWin
                    failureInputTarget = bound ?: authorizedTypeTargetFrom(actionSnapshot, sceneWin)
                    return failureNow(
                        "element_not_found",
                        "snapshot_stale：界面在输入目标解析期间已变化，未执行动作",
                        targetPkg = targetPackage, stage = "pre_dispatch",
                        recordedAt = attemptStart, precheck = precheckText, atAttempt = attempt,
                    )
                }
                val receiver = if (scope.status == TargetLookupStatus.FOUND) scope.target else null
                if (receiver == null || receiver.source == "ocr" || !receiver.editable) {
                    failureScenePackage = scenePkg
                    failureSceneWindow = sceneWin
                    failureInputTarget = bound
                        ?: authorizedTypeTargetFrom(actionSnapshot, sceneWin)
                        ?: scope.target?.takeIf { it.source != "ocr" && it.editable }?.let {
                            ElementTargetResolver.specOf(it).let { spec ->
                                if (spec.windowIdentity.isBlank()) spec.copy(windowIdentity = sceneWin) else spec
                            }
                        }
                    return failureNow(
                        "element_not_found",
                        "snapshot_stale：原输入接收者不存在或不可唯一编辑，未执行动作",
                        targetPkg = targetPackage, stage = "pre_dispatch",
                        recordedAt = attemptStart, precheck = precheckText, atAttempt = attempt,
                    )
                }
                if (bound != null) {
                    if (scopePkg.isNotBlank() && scopePkg != boundInputPackage ||
                        (boundInputWindow.isNotEmpty() && scopeWindow.isNotEmpty() &&
                            scopeWindow != boundInputWindow)
                    ) {
                        failureScenePackage = boundInputPackage
                        failureSceneWindow = boundInputWindow
                        failureInputTarget = bound
                        return failureNow(
                            "wrong_package",
                            "snapshot_stale：原输入接收者所在应用/窗口已变化，拒绝写入其他应用/窗口，未执行动作",
                            targetPkg = earlyTargetPackage, stage = "precondition",
                            recordedAt = attemptStart, precheck = precheckText, atAttempt = attempt,
                        )
                    }
                    val receiverSpec = ElementTargetResolver.specOf(receiver).let {
                        if (it.windowIdentity.isBlank()) it.copy(windowIdentity = scopeWindow) else it
                    }
                    if (!InputActionPolicy.inputReceiverMatches(bound, receiverSpec)) {
                        failureScenePackage = boundInputPackage
                        failureSceneWindow = boundInputWindow
                        failureInputTarget = bound
                        return failureNow(
                            "element_not_found",
                            "snapshot_stale：原输入接收者位置/窗口/字段身份已变化，拒绝写入其他字段，未执行动作",
                            targetPkg = targetPackage, stage = "pre_dispatch",
                            recordedAt = attemptStart, precheck = precheckText, atAttempt = attempt,
                        )
                    }
                    failureInputTarget = bound
                    inputTargetSpec = InputActionPolicy.inputIdentitySpec(bound)
                    inputReceiverForAttempt = receiver
                } else {
                    val expectedPkg = step.packageName?.trim().orEmpty()
                    if (expectedPkg.isNotEmpty() && receiver.packageName.isNotBlank() && receiver.packageName != expectedPkg) {
                        observedScenePackage = receiver.packageName
                        observedSceneWindow = scopeWindow
                        failureScenePackage = scenePkg
                        failureSceneWindow = sceneWin
                        failureInputTarget = authorizedTypeTargetFrom(actionSnapshot, sceneWin)
                        return failureNow(
                            "wrong_package",
                            "原输入接收者不属于期望应用 $expectedPkg，未执行动作",
                            targetPkg = earlyTargetPackage, stage = "precondition",
                            recordedAt = attemptStart, precheck = precheckText, atAttempt = attempt,
                        )
                    }
                    val fullSpec = ElementTargetResolver.specOf(receiver).let {
                        if (it.windowIdentity.isBlank()) it.copy(windowIdentity = sceneWin) else it
                    }
                    boundInputSpec = fullSpec
                    boundInputPackage = scenePkg
                    boundInputWindow = sceneWin
                    failureScenePackage = scenePkg
                    failureSceneWindow = sceneWin
                    failureInputTarget = fullSpec
                    inputTargetSpec = InputActionPolicy.inputIdentitySpec(fullSpec)
                    inputReceiverForAttempt = receiver
                }
            }
            if (step.type != "type") {
                if (failureScenePackage.isBlank()) failureScenePackage = scenePkg
                if (failureSceneWindow.isBlank()) failureSceneWindow = sceneWin
                failureInputTarget = inputTargetSpec ?: failureInputTarget
            } else if (failureInputTarget == null) {
                failureInputTarget = inputTargetSpec
            }

            // H19-02: final pre-dispatch epoch check for the fixed run instance.
            if (!workflowGenerationCurrent()) return StepOutcome.Cancelled("data_cleared")
            if (cancelRequested) return StepOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
            val actionOutcome: ActionResult = performAction(
                service, step, actionSnapshot, riskNow, blockDeadlineElapsedMs, inputTargetSpec,
                inputReceiver = inputReceiverForAttempt,
                onDispatched = { pendingDispatches.mark(path) },
            )
            // H-07/记录事实: timeout is NOT a dispatch proof; no-op and read-only successes stay
            // undispatched, and only real structured service/tracker facts count.
            val dispatchedMaybe = when (actionOutcome) {
                is ActionResult.Success -> actionOutcome.dispatched && !actionOutcome.noOp
                is ActionResult.Failure -> actionOutcome.sideEffectStarted
                is ActionResult.Blocked -> actionOutcome.dispatched
                else -> false
            }
            if (dispatchedMaybe) pendingDispatches.mark(path)
            val stepPending = pendingDispatches.isPending(path)
            var localReadOnlyWaitWins = false
            if (deadlineExpired(blockDeadlineElapsedMs)) {
                when (val ao = actionOutcome) {
                    is ActionResult.Blocked -> Unit // safety block takes precedence over timeout wording
                    is ActionResult.Success ->
                        return deadlineFailureNow(dispatchedMaybe, attempt, precheckText, targetPackage, attemptStart)
                    is ActionResult.Failure -> {
                        val localDeadline = ao.localDeadlineElapsedMs
                        if (localDeadline != null && elapsedClock() >= localDeadline &&
                            isLocalDeadlineEarliest(localDeadline, blockDeadlineElapsedMs)
                        ) {
                            // M8-01: the read-only wait's local deadline is strictly earliest; let
                            // the normal failure path record/report it instead of the outer source.
                            localReadOnlyWaitWins = true
                            lastLocalWaitDeadline = localDeadline
                        } else {
                            return deadlineFailureNow(
                                ao.sideEffectStarted || stepPending, attempt, precheckText, targetPackage, attemptStart,
                                localDeadlineElapsedMs = localDeadline,
                                localTimeoutCode = if (ao.sideEffectStarted || stepPending) "action_uncertain" else "action_failed",
                                localTimeoutMessage = ao.message,
                            )
                        }
                    }
                    else -> return deadlineFailureNow(stepPending, attempt, precheckText, targetPackage, attemptStart)
                }
            }
            when (actionOutcome) {
                is ActionResult.TakeOver -> {
                    if (stepPending) pendingDispatches.mark(path)
                    return StepOutcome.Blocked(
                        "take_over",
                        actionOutcome.message,
                        actionOutcome.packageName.trim().ifBlank { AuditTargetPolicy.UNKNOWN },
                        pendingVerify = stepPending,
                    )
                }
                is ActionResult.Blocked -> {
                    val hitPackage = actionOutcome.packageName.trim().ifBlank { AuditTargetPolicy.UNKNOWN }
                    val blockedDispatched = actionOutcome.dispatched || stepPending
                    if (blockedDispatched) pendingDispatches.mark(path)
                    recordFailure(
                        workflow, step, path, actionOutcome.message, actionOutcome.code, attemptStart, precheckText,
                        attempt, blockedDispatched,
                        targetSummaryOverride = hitPackage,
                    )
                    audit(workflow, step.type, "protected", "blocked_${actionOutcome.code}", hitPackage, actionOutcome.message)
                    val code = if (actionOutcome.code == ScreenAccessPolicy.CODE_SYSTEM_DIALOG) "needs_user" else actionOutcome.code
                    return StepOutcome.Blocked(
                        code, actionOutcome.message, hitPackage,
                        pendingVerify = blockedDispatched, recorded = true,
                    )
                }
                is ActionResult.Failure -> {
                    // H1: an accepted side effect is an explicit uncertain outcome — never reported
                    // as not executed and never replayed by generic retries.
                    val dispatchedUncertain = DispatchOutcomePolicy.isUncertainFailure(actionOutcome) || stepPending
                    if (dispatchedUncertain) pendingDispatches.mark(path)
                    lastError = actionOutcome.message
                    lastCode = when {
                        // M2: explicit readback mismatch is a structured postcheck failure, not
                        // "no input accepted" and never derived from wording alone.
                        actionOutcome.postcheckMismatch -> "postcheck_mismatch"
                        dispatchedUncertain -> "action_uncertain"
                        actionOutcome.stale -> "element_not_found"
                        else -> "action_failed"
                    }
                    lastDispatched = dispatchedUncertain
                    lastStage = when {
                        actionOutcome.postcheckMismatch -> "post_dispatch_verify"
                        dispatchedUncertain -> "action_uncertain"
                        else -> "pre_dispatch"
                    }
                    lastRecorded = true
                    recordFailure(
                        workflow, step, path, actionOutcome.message, lastCode, attemptStart, precheckText,
                        attempt, dispatchedUncertain,
                    )
                    if (WorkflowRetryPolicy.shouldStopAfterFailure(actionOutcome) || dispatchedUncertain) {
                        return StepOutcome.Failure(
                            lastCode, actionOutcome.message, dispatchedUncertain, attempt, targetPackage,
                            recorded = true,
                            stage = lastStage,
                            scenePackage = failureScenePackage,
                            sceneWindowIdentity = failureSceneWindow,
                            inputTarget = failureInputTarget,
                            localDeadlineElapsedMs = if (localReadOnlyWaitWins) actionOutcome.localDeadlineElapsedMs else null,
                        )
                    }
                    // Only clearly unaccepted, non-risky actions may retry.
                    if (attempt < maxAttempts && riskNow.assessment.level == RiskLevel.NONE) {
                        if (!delayWithinDeadline(step.backoffMs.coerceIn(0, 5000), blockDeadlineElapsedMs)) {
                            return deadlineFailureNow(
                                false, attempt, precheckText, targetPackage, attemptStart,
                                localDeadlineElapsedMs = lastLocalWaitDeadline,
                                localTimeoutCode = "action_failed",
                                localTimeoutMessage = lastError,
                            )
                        }
                        // H19-02: every retry re-validates the fixed run epoch after its backoff.
                        if (!workflowGenerationCurrent()) return StepOutcome.Cancelled("data_cleared")
                        if (cancelRequested) return StepOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
                    } else {
                        break
                    }
                    continue
                }
                is ActionResult.Success -> {
                    // H-09/H-07: the real dispatch fact comes from the service result; wait_for
                    // success and set_toggle no-op are structured read-only/no-op outcomes and must
                    // never be recorded as a side-effect dispatch.
                    val dispatchedFact = !actionOutcome.noOp && (actionOutcome.dispatched || stepPending)
                    if (dispatchedFact) pendingDispatches.mark(path)
                    val postDelay = when (step.type) {
                        "launch_app" -> 900L
                        "type" -> 250L
                        "scroll", "swipe" -> 400L
                        else -> step.waitAfterMs.coerceIn(0, 10_000)
                    }
                    if (postDelay > 0) {
                        if (deadlineExpired(blockDeadlineElapsedMs)) {
                            return deadlineFailureNow(dispatchedFact, attempt, precheckText, targetPackage, attemptStart)
                        }
                        if (!delayWithinDeadline(postDelay, blockDeadlineElapsedMs)) {
                            return deadlineFailureNow(dispatchedFact, attempt, precheckText, targetPackage, attemptStart)
                        }
                        if (deadlineExpired(blockDeadlineElapsedMs)) {
                            return deadlineFailureNow(dispatchedFact, attempt, precheckText, targetPackage, attemptStart)
                        }
                    }
                    if (cancelRequested) return StepOutcome.Cancelled(
                        cancelReason ?: "cancelled_by_user",
                        pendingVerify = dispatchedFact,
                    )
                    if (!workflowGenerationCurrent()) return StepOutcome.Cancelled(
                        "data_cleared",
                        pendingVerify = dispatchedFact,
                    )

                    var postText = actionOutcome.message
                    if (step.type == "set_toggle" && step.value != null) {
                        val checkedCheck = expectChecked(
                            service,
                            step.target?.let { dev.droidcue.app.data.Feature(type = "checked", selector = it) },
                            step.timeoutMs,
                            step.value,
                            blockDeadlineElapsedMs,
                        )
                        when (checkedCheck) {
                            is FeatureWait.Found -> postText = "开关状态已确认：${if (step.value) "开启" else "关闭"}"
                            is FeatureWait.Blocked -> return StepOutcome.Blocked(
                                checkedCheck.code, checkedCheck.message, checkedCheck.packageName,
                                pendingVerify = dispatchedFact,
                            )
                            is FeatureWait.Timeout -> {
                                // H8: post-action verification failure re-observes instead of
                                // replaying the click (which could flip the switch back).
                                lastError = if (dispatchedFact) {
                                    "动作已派发但开关状态未变为 ${if (step.value) "开启" else "关闭"}（结果不确定，已重新观察，未重复点击）"
                                } else {
                                    "开关状态未变为 ${if (step.value) "开启" else "关闭"}（未派发点击，结果不确定，未重复点击）"
                                }
                                lastCode = "action_uncertain"
                                val localDeadline = checkedCheck.localDeadlineElapsedMs
                                if (localDeadline != null && elapsedClock() >= localDeadline &&
                                    isLocalDeadlineEarliest(localDeadline, blockDeadlineElapsedMs)
                                ) {
                                    return failureNow(
                                        lastCode, lastError, dispatched = dispatchedFact, targetPkg = targetPackage,
                                        stage = if (dispatchedFact) "action_uncertain" else "pre_dispatch",
                                        recordedAt = attemptStart, precheck = precheckText,
                                        atAttempt = attempt, localDeadlineElapsedMs = localDeadline,
                                    )
                                }
                                if (deadlineExpired(blockDeadlineElapsedMs)) {
                                    return deadlineFailureNow(
                                        dispatchedFact, attempt, precheckText, targetPackage, attemptStart,
                                        localDeadlineElapsedMs = localDeadline,
                                        localTimeoutCode = lastCode,
                                        localTimeoutMessage = lastError,
                                    )
                                }
                                return failureNow(
                                    lastCode, lastError, dispatched = dispatchedFact, targetPkg = targetPackage,
                                    stage = if (dispatchedFact) "action_uncertain" else "pre_dispatch",
                                    recordedAt = attemptStart, precheck = precheckText,
                                    atAttempt = attempt, localDeadlineElapsedMs = localDeadline,
                                )
                            }
                        }
                    }
                    if (step.expect != null) {
                        when (
                            val post = waitForFeature(
                                service, step.expect, step.timeoutMs,
                                "postcheck_failed", deadlineElapsedMs = blockDeadlineElapsedMs,
                            )
                        ) {
                            is FeatureWait.Found -> postText = "后置校验通过：${step.expect.display} · 前台 ${post.snapshot.packageName}"
                            is FeatureWait.Blocked -> return StepOutcome.Blocked(
                                post.code, post.message, post.packageName,
                                pendingVerify = dispatchedFact,
                            )
                            is FeatureWait.Timeout -> {
                                // H1: only an accepted side effect is an uncertain dispatched
                                // outcome; a read-only wait/no-op timeout stays undispatched.
                                lastError = if (dispatchedFact) {
                                    "动作已派发但后置校验未通过（结果不确定，未重试）：${post.message}"
                                } else {
                                    "只读等待后后置校验未通过（未派发动作，重试安全）：${post.message}"
                                }
                                lastCode = if (dispatchedFact) "action_uncertain" else "postcheck_failed"
                                val localDeadline = post.localDeadlineElapsedMs
                                if (localDeadline != null && elapsedClock() >= localDeadline &&
                                    isLocalDeadlineEarliest(localDeadline, blockDeadlineElapsedMs)
                                ) {
                                    return failureNow(
                                        lastCode, lastError, dispatched = dispatchedFact, targetPkg = targetPackage,
                                        stage = if (dispatchedFact) "post_dispatch_verify" else "pre_dispatch",
                                        recordedAt = attemptStart, precheck = precheckText,
                                        atAttempt = attempt, localDeadlineElapsedMs = localDeadline,
                                    )
                                }
                                if (deadlineExpired(blockDeadlineElapsedMs)) {
                                    return deadlineFailureNow(
                                        dispatchedFact, attempt, precheckText, targetPackage, attemptStart,
                                        localDeadlineElapsedMs = localDeadline,
                                        localTimeoutCode = lastCode,
                                        localTimeoutMessage = lastError,
                                    )
                                }
                                return failureNow(
                                    lastCode, lastError, dispatched = dispatchedFact, targetPkg = targetPackage,
                                    stage = if (dispatchedFact) "post_dispatch_verify" else "pre_dispatch",
                                    recordedAt = attemptStart, precheck = precheckText,
                                    atAttempt = attempt, localDeadlineElapsedMs = localDeadline,
                                )
                            }
                        }
                    } else {
                        if (deadlineExpired(blockDeadlineElapsedMs)) {
                            return deadlineFailureNow(dispatchedFact, attempt, precheckText, targetPackage, attemptStart)
                        }
                        // The post-action readback only enriches the step log. It is not a
                        // verification contract (explicit step.expect is); once the action was
                        // dispatched, a transient/incomplete/dynamic screen must never turn a
                        // completed step into a failure (e.g. a browser home feed mid-load).
                        // The next step performs its own fail-closed pre-action capture, and the
                        // last step needs no readback at all unless step.expect is configured.
                        if (isLastStep) {
                            postText = "${actionOutcome.message} · 末尾步骤已执行（无需回读验证）"
                        } else {
                            when (val cap = service.captureSnapshot(
                                false,
                                blockSelfPackage = service.packageName,
                                deadlineElapsedMs = effectiveDeadlineMs(blockDeadlineElapsedMs),
                            )) {
                                is CaptureResult.Blocked -> {
                                    postText = "${actionOutcome.message} · 动作已执行（界面回读跳过：${cap.code}）"
                                }
                                is CaptureResult.Ok -> {
                                    val safety = snapshotSafetyError(cap.snapshot)
                                    postText = if (safety != null) {
                                        "${actionOutcome.message} · 动作已执行（界面回读未完成：${safety.first}）"
                                    } else {
                                        "${actionOutcome.message} · 前台 ${cap.snapshot.packageName} · 指纹 ${cap.snapshot.fingerprint}"
                                    }
                                }
                                is CaptureResult.Error -> Unit
                            }
                        }
                    }
                    if (deadlineExpired(blockDeadlineElapsedMs)) {
                        return deadlineFailureNow(dispatchedFact, attempt, precheckText, targetPackage, attemptStart)
                    }
                    recordStep(
                        workflow,
                        TaskStepData(
                            seq = 0,
                            actor = "workflow",
                            iterationPath = path,
                            actionSummary = actionSummary,
                            targetSummary = step.target?.display ?: step.packageName ?: initialCapture.packageName,
                            precheck = precheckText,
                            postcheck = postText,
                            result = "success",
                            error = null,
                            elapsedMs = elapsedClock() - attemptStart,
                        )
                    )
                    pendingDispatches.clear(path)
                    return StepOutcome.Success
                }
            }
        }
        val finalDispatched = lastDispatched || pendingDispatches.isPending(path)
        if (finalDispatched) pendingDispatches.mark(path)
        return StepOutcome.Failure(
            lastCode, lastError.ifBlank { "步骤执行失败" },
            dispatched = finalDispatched, attempt = attempt.coerceAtLeast(1),
            targetPackage = targetPackage, recorded = lastRecorded, stage = lastStage,
            scenePackage = failureScenePackage,
            sceneWindowIdentity = failureSceneWindow,
            inputTarget = failureInputTarget,
            localDeadlineElapsedMs = lastLocalWaitDeadline,
        )
    }

    private suspend fun performAction(
        service: DroidCueAccessibilityService,
        step: WorkflowStep,
        snapshot: UiSnapshot,
        risk: StepRisk,
        blockDeadlineElapsedMs: Long? = null,
        inputTarget: ElementTargetSpec? = null,
        inputReceiver: ScreenElement? = null,
        onDispatched: () -> Unit = {},
    ): ActionResult {
        val screenlessGlobalKey = step.type == "press_key" &&
            (step.key ?: "").trim().lowercase() in WORKFLOW_GLOBAL_KEYS
        val screenScoped = step.type != "launch_app" && !screenlessGlobalKey
        val declaredPackage = step.packageName?.trim().orEmpty()
        if (screenScoped && declaredPackage.isNotEmpty() && snapshot.packageName != declaredPackage) {
            return ActionResult.Failure(
                "当前前台 App 不是期望的 $declaredPackage（实际：${snapshot.packageName.ifBlank { "未知" }}），未执行动作",
                stale = false,
            )
        }
        val contextTarget = if (screenScoped && step.type in setOf("type", "clear_text")) {
            inputTarget ?: step.target?.let { snapshot.find(it) }
                ?.takeIf { it.source != "ocr" && it.editable }
                ?.let { InputActionPolicy.inputIdentitySpec(ElementTargetResolver.specOf(it)) }
        } else {
            null
        }
        // B3: page-context evidence comes from the full-range scan (same collectNodes range as
        // execution), never from the 120-element snapshot summary cap; truncated scans are
        // marked incomplete so POST_DISPATCH fails closed.
        val contextEvidence = if (screenScoped) {
            service.observePageContextEvidence(snapshot.packageName, contextTarget)
        } else {
            null
        }
        // H6 (fourth review): bound launch_app navigation re-reads the live source window at
        // dispatch, rejecting a window switch that happened during/after confirmation; unbound
        // navigation (blank window identity) keeps working.
        if (step.type == "launch_app") {
            val navigationWindow = NavigationWindowGate(service::observeLiveWindowIdentity)
                .evaluate("launch_app", snapshot.packageName, snapshot.windowIdentity)
            if (navigationWindow is NavigationWindowResult.Denied) {
                return ActionResult.Failure("snapshot_stale：${navigationWindow.message}", stale = true)
            }
        }
        if (deadlineExpired(blockDeadlineElapsedMs)) {
            val message = if (blockDeadlineElapsedMs != null && elapsedClock() >= blockDeadlineElapsedMs) {
                "重复块超时"
            } else {
                budgetTimeoutMessage()
            }
            return ActionResult.Failure(message, cancelled = true)
        }
        val boundNavigation = step.type == "launch_app" && snapshot.windowIdentity.isNotBlank()
        val guard = ActionDispatchGuard(
            // H19-02: the final dispatch guard verifies the same fixed epoch as the run instance.
            isCancelled = { cancelRequested || !workflowGenerationCurrent() },
            isBudgetExpired = { deadlineExpired(blockDeadlineElapsedMs) },
            deadlineElapsedMs = effectiveDeadlineMs(blockDeadlineElapsedMs),
            budgetMaxDurationMs = runBudget.maxDurationMs ?: AgentLoopPolicy.TASK_MAX_DURATION_MS,
            expectedPackage = when {
                screenScoped -> declaredPackage.takeIf { it.isNotEmpty() }
                    ?: snapshot.packageName.ifBlank { null }
                boundNavigation -> snapshot.packageName.takeIf { it.isNotBlank() }
                screenlessGlobalKey -> {
                    val selfPkg = runCatching { service.packageName }.getOrNull().orEmpty()
                    val ownForeground = selfPkg.isNotEmpty() &&
                        runCatching { service.currentForegroundPackage() }.getOrNull() == selfPkg
                    if (declaredPackage.isEmpty() || declaredPackage == selfPkg || ownForeground) {
                        null
                    } else {
                        declaredPackage
                    }
                }
                else -> null
            },
            expectedContentVersion = if (screenScoped) snapshot.contentVersion else null,
            expectedFingerprint = if (screenScoped) snapshot.fingerprint else null,
            expectedContextFingerprint = contextEvidence?.fingerprint,
            expectedContextComplete = if (screenScoped) contextEvidence?.complete == true else true,
            expectedWindowIdentity = when {
                screenScoped -> snapshot.windowIdentity.takeIf { it.isNotBlank() }
                boundNavigation -> snapshot.windowIdentity.trim().takeIf { it.isNotBlank() }
                else -> null
            },
            expectedContextTarget = contextTarget,
            onDispatched = onDispatched,
        )
        return when (step.type) {
            "launch_app" -> service.launchApp(step.packageName.orEmpty(), guard)
            "tap", "set_toggle", "long_press" ->
                dispatchTargetAction(service, step, snapshot, risk, guard)
            "type" -> {
                val receiver = inputReceiver
                if (receiver != null) {
                    service.performTypeText(receiver, step.text.orEmpty(), guard)
                } else {
                    service.performTypeText(
                        step.target ?: return ActionResult.Failure("缺少目标选择器"),
                        step.text.orEmpty(),
                        guard,
                    )
                }
            }
            "scroll" -> service.performScroll(
                step.direction ?: "down",
                step.target,
                guard = guard,
                secureState = snapshot.secureState,
                expectedSwipeTargets = risk.swipeExpectedTargets,
                requireUnidentifiedPath = risk.swipeRequireUnidentifiedPath,
            )
            "swipe" -> service.performScroll(
                step.direction ?: "down",
                step.target,
                guard = guard,
                secureState = snapshot.secureState,
                expectedSwipeTargets = risk.swipeExpectedTargets,
                requireUnidentifiedPath = risk.swipeRequireUnidentifiedPath,
            )
            "press_key" -> service.performGlobalAction(step.key ?: "back", guard)
            "wait_for" -> {
                val feature = step.expect ?: step.precondition ?: return ActionResult.Failure("等待步骤缺少特征")
                when (
                    val wait = waitForFeature(
                        service, feature, step.timeoutMs,
                        "wait_timeout", deadlineElapsedMs = blockDeadlineElapsedMs,
                    )
                ) {
                    is FeatureWait.Found -> ActionResult.Success("已看到特征：${feature.display}")
                    is FeatureWait.Blocked -> ActionResult.Blocked(
                        wait.packageName.ifBlank { AuditTargetPolicy.UNKNOWN },
                        wait.code,
                        wait.message,
                    )
                    is FeatureWait.Timeout -> ActionResult.Failure(
                        wait.message,
                        localDeadlineElapsedMs = wait.localDeadlineElapsedMs,
                    )
                }
            }
            else -> ActionResult.Failure("不支持的步骤类型：${step.type}")
        }
    }

    /**
     * Dispatches a Workflow tap/long-press/set_toggle strictly on the target assessed and approved
     * in [StepRisk] (B2/H7): tree node chain, weak-bounds coordinate fallback or OCR landing point
     * all re-verify against the same target set; unresolved/unapproved targets never click.
     */
    private suspend fun dispatchTargetAction(
        service: DroidCueAccessibilityService,
        step: WorkflowStep,
        snapshot: UiSnapshot,
        risk: StepRisk,
        guard: ActionDispatchGuard,
    ): ActionResult {
        val selector = step.target ?: return ActionResult.Failure("缺少目标选择器")
        val longPress = step.type == "long_press"
        if (step.type == "set_toggle") {
            val scope = service.resolveLiveTargetScope(selector)
            if (scope.packageName != snapshot.packageName ||
                scope.windowVersion != snapshot.windowVersion ||
                scope.contentVersion != snapshot.contentVersion
            ) {
                return ActionResult.Failure("snapshot_stale：开关回读期间界面已变化，未执行动作", stale = true)
            }
            val liveTarget = if (scope.status == TargetLookupStatus.FOUND) scope.target else null
            if (liveTarget == null) {
                return ActionResult.Failure("snapshot_stale：目标开关不存在或无法唯一确定，未执行动作", stale = true)
            }
            when (WorkflowToggleReplayPolicy.decide(liveTarget.checked, liveTarget.checkable, step.value)) {
                ToggleReplayDecision.NOOP -> {
                    val state = if (step.value == true) "开启" else "关闭"
                    return ActionResult.Success(
                        "「${liveTarget.readableName}」已是${state}状态，无需点击",
                        dispatched = false,
                        noOp = true,
                    )
                }
                ToggleReplayDecision.REFUSE ->
                    return ActionResult.Failure("snapshot_stale：目标不是可切换开关，未执行动作", stale = true)
                ToggleReplayDecision.CLICK -> Unit
            }
        }
        val ocrTarget = risk.ocrTarget
        if (ocrTarget != null) {
            if (snapshot.secureState != SecureScreenState.ALLOWED) {
                return ActionResult.Failure(
                    if (snapshot.secureState == SecureScreenState.SECURE_BLOCKED) {
                        "FLAG_SECURE 页面禁止坐标手势，未执行动作"
                    } else {
                        "尚未确认页面是否禁止截屏，禁止坐标手势，未执行动作"
                    },
                )
            }
            val bounds = ocrTarget.bounds
                ?: return ActionResult.Failure("snapshot_stale：OCR 目标缺少落点，未执行动作", stale = true)
            val x = bounds.exactCenterX()
            val y = bounds.exactCenterY()
            return if (longPress) {
                service.performLongPressAt(
                    x, y, guard,
                    approvedTargets = if (risk.pointUnidentified) null else risk.approvedTargets,
                    requireUnidentifiedPoint = risk.pointUnidentified,
                    secureState = snapshot.secureState,
                )
            } else {
                service.performTapAt(
                    x, y, guard,
                    approvedTargets = if (risk.pointUnidentified) null else risk.approvedTargets,
                    requireUnidentifiedPoint = risk.pointUnidentified,
                    secureState = snapshot.secureState,
                )
            }
        }
        if (risk.weakBoundsFallback) {
            if (snapshot.secureState != SecureScreenState.ALLOWED) {
                return ActionResult.Failure(
                    if (snapshot.secureState == SecureScreenState.SECURE_BLOCKED) {
                        "FLAG_SECURE 页面禁止坐标手势，未执行动作"
                    } else {
                        "尚未确认页面是否禁止截屏，禁止坐标手势，未执行动作"
                    },
                )
            }
            val center = boundsCenter(selector.bounds)
                ?: return ActionResult.Failure("snapshot_stale：只坐标目标缺少合法 bounds，未执行动作", stale = true)
            val approved = if (risk.pointUnidentified) null else risk.approvedTargets.takeIf { it.isNotEmpty() }
            if (!risk.pointUnidentified && approved == null) {
                return ActionResult.Failure("snapshot_stale：未找到经评估的坐标批准对象，未执行动作", stale = true)
            }
            return if (longPress) {
                service.performLongPressAt(
                    center.first, center.second, guard,
                    approvedTargets = approved,
                    requireUnidentifiedPoint = risk.pointUnidentified,
                    secureState = snapshot.secureState,
                )
            } else {
                service.performTapAt(
                    center.first, center.second, guard,
                    approvedTargets = approved,
                    requireUnidentifiedPoint = risk.pointUnidentified,
                    secureState = snapshot.secureState,
                )
            }
        }
        if (!risk.treeTargetResolved || risk.approvedTargets.isEmpty()) {
            return ActionResult.Failure(
                "snapshot_stale：目标未经过风险评估或未绑定批准对象，未执行动作", stale = true,
            )
        }
        return if (longPress) {
            service.performLongPress(
                selector, guard, snapshot.secureState,
                approvedTargets = risk.approvedTargets,
                gestureApproved = risk.gestureApproved,
            )
        } else {
            service.performTapElement(
                selector,
                guard = guard,
                secureState = snapshot.secureState,
                approvedTargets = risk.approvedTargets,
                gestureApproved = risk.gestureApproved,
            )
        }
    }

    private suspend fun expectChecked(
        service: DroidCueAccessibilityService,
        feature: Feature?,
        timeoutMs: Long,
        expected: Boolean,
        blockDeadlineElapsedMs: Long? = null,
    ): FeatureWait {
        fun timeoutReason(): String = when {
            blockDeadlineElapsedMs != null && elapsedClock() >= blockDeadlineElapsedMs -> "重复块超时"
            budgetExpired() -> budgetTimeoutMessage()
            else -> "等待开关状态超时"
        }
        if (feature == null) return FeatureWait.Timeout("缺少开关目标")
        val waitNow = elapsedClock()
        // M7-01: raw local deadline independent from the outer task/block/repair deadline.
        val waitTimeout = timeoutMs.coerceIn(200, 30_000)
        val localDeadline = waitNow + waitTimeout
        if (deadlineExpired(blockDeadlineElapsedMs)) return FeatureWait.Timeout(timeoutReason(), localDeadline)
        val outerDeadline = effectiveDeadlineMs(blockDeadlineElapsedMs) ?: Long.MAX_VALUE
        // H-02: local wait deadline participates in every screenshot absolute deadline (earliest).
        val absoluteDeadline = WorkflowWaitDeadlinePolicy.effectiveDeadline(
            waitNow, waitTimeout, outerDeadline,
        )
        fun expiredNow(): Boolean = deadlineExpired(blockDeadlineElapsedMs) || elapsedClock() >= localDeadline
        while (true) {
            if (expiredNow()) return FeatureWait.Timeout(timeoutReason(), localDeadline)
            when (val cap = service.captureSnapshot(
                false,
                blockSelfPackage = service.packageName,
                deadlineElapsedMs = absoluteDeadline,
            )) {
                is CaptureResult.Blocked -> return FeatureWait.Blocked(cap.code, cap.message, cap.packageName)
                is CaptureResult.Ok -> {
                    // H-05: explicit safety blocks on an obtained snapshot win over local timeout.
                    snapshotSafetyError(cap.snapshot)?.let { (code, message) ->
                        return FeatureWait.Blocked(code, message, cap.snapshot.packageName)
                    }
                    ScreenAccessPolicy.systemDialogPackage(cap.snapshot.packageName, cap.snapshot.windowPackages)?.let { pkg ->
                        return FeatureWait.Blocked(
                            "needs_user",
                            "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，流程已暂停",
                            pkg,
                        )
                    }
                    if (expiredNow()) return FeatureWait.Timeout(timeoutReason(), localDeadline)
                    // H8: strict unique target resolver for switch readback (never another row).
                    val element = cap.snapshot.find(feature.selector ?: dev.droidcue.app.data.Selector(text = feature.text))
                        ?.takeIf { it.checkable && it.enabled }
                    if (element != null && element.checked == expected) {
                        // Re-check local/outer deadlines BEFORE accepting Found (late readback is timeout).
                        if (!WorkflowWaitDeadlinePolicy.foundAllowed(
                                elapsedClock(), localDeadline, deadlineExpired(blockDeadlineElapsedMs),
                            )
                        ) {
                            return FeatureWait.Timeout(timeoutReason(), localDeadline)
                        }
                        return FeatureWait.Found(cap.snapshot)
                    }
                }
                is CaptureResult.Error -> Unit
            }
            if (expiredNow()) return FeatureWait.Timeout(timeoutReason(), localDeadline)
            val remaining = absoluteDeadline - elapsedClock()
            if (remaining <= 0L) return FeatureWait.Timeout(timeoutReason(), localDeadline)
            pause(minOf(220L, remaining))
        }
    }

    private sealed class FeatureWait {
        data class Found(val snapshot: UiSnapshot) : FeatureWait()
        /** M-08: carry the actual hit package so wait_for blocks never report the code as targetApp. */
        data class Blocked(val code: String, val message: String, val packageName: String) : FeatureWait()
        /** M8-01: local absolute deadline so the caller resolves the earliest source error code. */
        data class Timeout(val message: String, val localDeadlineElapsedMs: Long? = null) : FeatureWait()
    }

    private suspend fun waitForFeature(
        service: DroidCueAccessibilityService,
        feature: Feature,
        timeoutMs: Long,
        failureCode: String,
        deadlineElapsedMs: Long? = null,
    ): FeatureWait {
        fun timeoutReason(): String {
            if (deadlineElapsedMs != null && elapsedClock() >= deadlineElapsedMs) return "重复块超时"
            if (budgetExpired()) return budgetTimeoutMessage()
            return "等待特征超时（$failureCode）：${feature.display}"
        }
        val waitNow = elapsedClock()
        // M7-01: raw local deadline independent from the outer task/block/repair deadline.
        val waitTimeout = timeoutMs.coerceIn(100, 60_000)
        val localDeadline = waitNow + waitTimeout
        if (deadlineExpired(deadlineElapsedMs)) {
            return FeatureWait.Timeout(timeoutReason(), localDeadline)
        }
        val outerDeadline = effectiveDeadlineMs(deadlineElapsedMs) ?: Long.MAX_VALUE
        // H-02: local wait deadline participates in every screenshot/OCR absolute deadline (earliest).
        val absoluteDeadline = WorkflowWaitDeadlinePolicy.effectiveDeadline(
            waitNow, waitTimeout, outerDeadline,
        )
        fun expiredNow(): Boolean = deadlineExpired(deadlineElapsedMs) || elapsedClock() >= localDeadline
        var lastOcrAt: Long? = null
        while (true) {
            if (cancelRequested) return FeatureWait.Timeout("已终止")
            if (expiredNow()) return FeatureWait.Timeout(timeoutReason(), localDeadline)
            when (val cap = service.captureSnapshot(
                false,
                blockSelfPackage = service.packageName,
                deadlineElapsedMs = absoluteDeadline,
            )) {
                is CaptureResult.Blocked -> return FeatureWait.Blocked(cap.code, cap.message, cap.packageName)
                is CaptureResult.Ok -> {
                    // H-05: explicit safety blocks on an obtained snapshot win over local timeout.
                    snapshotSafetyError(cap.snapshot)?.let { (code, message) ->
                        return FeatureWait.Blocked(code, message, cap.snapshot.packageName)
                    }
                    ScreenAccessPolicy.systemDialogPackage(cap.snapshot.packageName, cap.snapshot.windowPackages)?.let { pkg ->
                        return FeatureWait.Blocked(
                            "needs_user",
                            "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，流程已暂停",
                            pkg,
                        )
                    }
                    if (expiredNow()) return FeatureWait.Timeout(timeoutReason(), localDeadline)
                    if (matchesFeature(cap.snapshot, feature)) {
                        // Re-check local/outer deadlines BEFORE accepting Found (late hit is timeout).
                        if (!WorkflowWaitDeadlinePolicy.foundAllowed(
                                elapsedClock(), localDeadline, deadlineExpired(deadlineElapsedMs),
                            )
                        ) {
                            return FeatureWait.Timeout(timeoutReason(), localDeadline)
                        }
                        return FeatureWait.Found(cap.snapshot)
                    }
                }
                is CaptureResult.Error -> Unit
            }
            val enricher = snapshotOcr
            if (enricher != null && enricher.available() && feature.type != "checked" && !expiredNow()) {
                val now = elapsedClock()
                val last = lastOcrAt
                if (last == null || now - last >= OCR_RETRY_INTERVAL_MS) {
                    lastOcrAt = now
                    when (val cap = service.captureSnapshot(
                        includeScreenshot = true,
                        blockSelfPackage = service.packageName,
                        deadlineElapsedMs = absoluteDeadline,
                    )) {
                        is CaptureResult.Blocked -> return FeatureWait.Blocked(cap.code, cap.message, cap.packageName)
                        is CaptureResult.Ok -> {
                            // H-05: safety signals win over local timeout/OCR.
                            snapshotSafetyError(cap.snapshot)?.let { (code, message) ->
                                return FeatureWait.Blocked(code, message, cap.snapshot.packageName)
                            }
                            ScreenAccessPolicy.systemDialogPackage(cap.snapshot.packageName, cap.snapshot.windowPackages)?.let { pkg ->
                                return FeatureWait.Blocked(
                                    "needs_user",
                                    "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，流程已暂停",
                                    pkg,
                                )
                            }
                            if (cap.snapshot.secureState == dev.droidcue.app.safety.SecureScreenState.SECURE_BLOCKED) {
                                return FeatureWait.Blocked(
                                    "secure_blocked",
                                    "当前页面禁止截屏，无法使用 OCR 识别",
                                    cap.snapshot.packageName,
                                )
                            }
                            if (expiredNow()) return FeatureWait.Timeout(timeoutReason(), localDeadline)
                            val enriched = enricher.enrich(
                                cap.snapshot,
                                force = true,
                                deadlineElapsedMs = absoluteDeadline,
                            )
                            if (expiredNow()) return FeatureWait.Timeout(timeoutReason(), localDeadline)
                            if (matchesFeature(enriched, feature)) {
                                if (!WorkflowWaitDeadlinePolicy.foundAllowed(
                                        elapsedClock(), localDeadline, deadlineExpired(deadlineElapsedMs),
                                    )
                                ) {
                                    return FeatureWait.Timeout(timeoutReason(), localDeadline)
                                }
                                return FeatureWait.Found(enriched)
                            }
                        }
                        is CaptureResult.Error -> Unit
                    }
                }
            }
            if (expiredNow()) return FeatureWait.Timeout(timeoutReason(), localDeadline)
            val remaining = absoluteDeadline - elapsedClock()
            if (remaining <= 0L) return FeatureWait.Timeout(timeoutReason(), localDeadline)
            pause(minOf(200L, remaining))
        }
    }

    private fun matchesFeature(snapshot: UiSnapshot, feature: Feature): Boolean {
        return when (feature.type) {
            "checked" -> {
                val selector = feature.selector ?: feature.text?.let { dev.droidcue.app.data.Selector(text = it) }
                val element = snapshot.find(selector)
                element?.checked == true
            }
            "element_exists" -> snapshot.find(feature.selector ?: feature.text?.let { dev.droidcue.app.data.Selector(text = it) }) != null
            else -> snapshot.containsText(feature.text ?: feature.selector?.text)
        }
    }

    private sealed class FeatureCheck {
        data class Found(val snapshot: UiSnapshot) : FeatureCheck()
        data class NotFound(val snapshot: UiSnapshot?) : FeatureCheck()
        data class Blocked(
            val code: String,
            val message: String,
            val packageName: String = "",
        ) : FeatureCheck()
    }

    private suspend fun checkFeature(
        service: DroidCueAccessibilityService,
        feature: Feature,
        deadlineElapsedMs: Long? = null,
    ): FeatureCheck {
        if (deadlineExpired(deadlineElapsedMs)) {
            if (deadlineElapsedMs != null && elapsedClock() >= deadlineElapsedMs) {
                return FeatureCheck.NotFound(null)
            }
            return FeatureCheck.NotFound(null)
        }
        var treeSnapshot: UiSnapshot? = null
        val absoluteDeadline = effectiveDeadlineMs(deadlineElapsedMs)
        when (val cap = service.captureSnapshot(
            false,
            blockSelfPackage = service.packageName,
            deadlineElapsedMs = absoluteDeadline,
        )) {
            is CaptureResult.Blocked -> return FeatureCheck.Blocked(cap.code, cap.message, cap.packageName)
            is CaptureResult.Error -> Unit
            is CaptureResult.Ok -> {
                // H-05: explicit safety blocks win over a late/deadline NotFound result.
                snapshotSafetyError(cap.snapshot)?.let { (code, message) ->
                    return FeatureCheck.Blocked(code, message, cap.snapshot.packageName)
                }
                ScreenAccessPolicy.systemDialogPackage(cap.snapshot.packageName, cap.snapshot.windowPackages)?.let { pkg ->
                    return FeatureCheck.Blocked(
                        "needs_user",
                        "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，流程已暂停",
                        pkg,
                    )
                }
                if (deadlineExpired(deadlineElapsedMs)) return FeatureCheck.NotFound(null)
                if (matchesFeature(cap.snapshot, feature)) return FeatureCheck.Found(cap.snapshot)
                treeSnapshot = cap.snapshot
            }
        }
        val enricher = snapshotOcr
        if (enricher != null && enricher.available() && feature.type != "checked" && !deadlineExpired(deadlineElapsedMs)) {
            when (val cap = service.captureSnapshot(
                includeScreenshot = true,
                blockSelfPackage = service.packageName,
                deadlineElapsedMs = absoluteDeadline,
            )) {
                is CaptureResult.Blocked -> return FeatureCheck.Blocked(cap.code, cap.message, cap.packageName)
                is CaptureResult.Error -> Unit
                is CaptureResult.Ok -> {
                    // H-05: explicit safety blocks win over a late/deadline NotFound result.
                    snapshotSafetyError(cap.snapshot)?.let { (code, message) ->
                        return FeatureCheck.Blocked(code, message, cap.snapshot.packageName)
                    }
                    ScreenAccessPolicy.systemDialogPackage(cap.snapshot.packageName, cap.snapshot.windowPackages)?.let { pkg ->
                        return FeatureCheck.Blocked(
                            "needs_user",
                            "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，流程已暂停",
                            pkg,
                        )
                    }
                    if (deadlineExpired(deadlineElapsedMs)) return FeatureCheck.NotFound(null)
                    val enriched = enricher.enrich(
                        cap.snapshot,
                        force = true,
                        deadlineElapsedMs = absoluteDeadline,
                    )
                    if (deadlineExpired(deadlineElapsedMs)) return FeatureCheck.NotFound(null)
                    if (matchesFeature(enriched, feature)) return FeatureCheck.Found(enriched)
                }
            }
        }
        return FeatureCheck.NotFound(treeSnapshot)
    }

    private sealed class PackageCheck {
        data object Match : PackageCheck()
        data class Mismatch(
            val message: String,
            val actualPackage: String = "",
            /** M8-01: step-local package wait deadline for earliest-source resolution. */
            val localDeadlineElapsedMs: Long? = null,
        ) : PackageCheck()
        data class Blocked(
            val code: String,
            val message: String,
            val packageName: String = "",
        ) : PackageCheck()
    }

    private suspend fun awaitPackage(
        service: DroidCueAccessibilityService,
        expected: String,
        timeoutMs: Long,
        blockDeadlineElapsedMs: Long? = null,
    ): PackageCheck {
        fun timeoutMismatch(localDeadlineElapsedMs: Long? = null): PackageCheck.Mismatch =
            if (budgetExpired()) PackageCheck.Mismatch(budgetTimeoutMessage(), localDeadlineElapsedMs = localDeadlineElapsedMs)
            else PackageCheck.Mismatch("重复块超时", localDeadlineElapsedMs = localDeadlineElapsedMs)
        val waitNow = elapsedClock()
        // M7-01: raw local deadline independent from the outer task/block/repair deadline.
        val waitTimeout = timeoutMs.coerceAtLeast(0L)
        val localDeadline = waitNow + waitTimeout
        if (deadlineExpired(blockDeadlineElapsedMs)) return timeoutMismatch(localDeadline)
        val outerDeadline = effectiveDeadlineMs(blockDeadlineElapsedMs) ?: Long.MAX_VALUE
        val absoluteDeadline = WorkflowWaitDeadlinePolicy.effectiveDeadline(
            waitNow, waitTimeout, outerDeadline,
        )
        var lastPkg = ""
        while (elapsedClock() < localDeadline && elapsedClock() < outerDeadline) {
            if (deadlineExpired(blockDeadlineElapsedMs)) return timeoutMismatch(localDeadline)
            when (val cap = service.captureSnapshot(
                false,
                blockSelfPackage = service.packageName,
                deadlineElapsedMs = absoluteDeadline,
            )) {
                is CaptureResult.Blocked -> return PackageCheck.Blocked(cap.code, cap.message, cap.packageName)
                is CaptureResult.Ok -> {
                    snapshotSafetyError(cap.snapshot)?.let { (code, message) ->
                        return PackageCheck.Blocked(code, message, cap.snapshot.packageName)
                    }
                    ScreenAccessPolicy.systemDialogPackage(cap.snapshot.packageName, cap.snapshot.windowPackages)?.let { pkg ->
                        return PackageCheck.Blocked(
                            "needs_user",
                            "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，流程已暂停",
                            pkg,
                        )
                    }
                    if (deadlineExpired(blockDeadlineElapsedMs) ||
                        elapsedClock() >= localDeadline || elapsedClock() >= outerDeadline
                    ) {
                        return timeoutMismatch(localDeadline)
                    }
                    lastPkg = cap.snapshot.packageName
                    if (lastPkg == expected) {
                        if (!WorkflowWaitDeadlinePolicy.foundAllowed(
                                elapsedClock(), localDeadline,
                                deadlineExpired(blockDeadlineElapsedMs) || elapsedClock() >= outerDeadline,
                            )
                        ) {
                            return timeoutMismatch(localDeadline)
                        }
                        return PackageCheck.Match
                    }
                }
                is CaptureResult.Error -> Unit
            }
            if (deadlineExpired(blockDeadlineElapsedMs)) return timeoutMismatch(localDeadline)
            val remaining = minOf(localDeadline, outerDeadline) - elapsedClock()
            if (remaining <= 0L) break
            pause(minOf(250L, remaining))
        }
        if (deadlineExpired(blockDeadlineElapsedMs)) return timeoutMismatch(localDeadline)
        if (ProtectedApps.isSystemDialog(lastPkg)) {
            return PackageCheck.Blocked(
                "needs_user", "当前是系统权限/安装确认弹窗（$lastPkg），不会代替用户授权，流程已暂停", lastPkg,
            )
        }
        return PackageCheck.Mismatch(
            "当前前台 App 不是期望的 $expected（实际：${lastPkg.ifBlank { "未知" }}），该步骤未执行",
            actualPackage = lastPkg,
            localDeadlineElapsedMs = localDeadline,
        )
    }

    private fun buildConfirmation(
        step: WorkflowStep,
        actionSummary: String,
        riskText: String,
        snap: UiSnapshot,
        targetPackage: String,
        assessment: RiskAssessment,
    ): ConfirmationRequest {
        val title = when (assessment.level) {
            RiskLevel.MONEY -> "要执行支付相关操作吗？"
            RiskLevel.DELETE -> "要删除这项内容吗？"
            RiskLevel.SEND -> "要发送这条内容吗？"
            RiskLevel.SECURITY -> "要修改安全相关设置吗？"
            RiskLevel.CHANGE -> "要修改这项设置吗？"
            RiskLevel.CAUTION, RiskLevel.NONE -> "要继续这个操作吗？"
        }
        return ConfirmationRequest(
            title = title,
            targetApp = ProtectedApps.displayName(targetPackage.ifBlank { snap.packageName }),
            action = actionSummary,
            objectText = riskText.take(140).ifBlank { "（无文本对象）" },
            riskLabel = assessment.level.label,
            riskNote = assessment.reason + "。也可点击按钮，或直接说/输入「允许」或「拒绝」；MCP 不能代确认。",
            source = ConfirmationSource.WORKFLOW,
        )
    }

    private fun ensureWorkflowFailureRecorded(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        path: String,
        code: String,
        message: String,
        attempt: Int = 0,
        dispatched: Boolean = false,
        alreadyRecorded: Boolean = false,
    ) {
        if (alreadyRecorded) return
        val already = synchronized(stepsLock) {
            WorkflowRunStepRecords.isDuplicateFailure(
                steps.lastOrNull(), path, code, message, attempt, dispatched,
            )
        }
        if (already) return
        recordStep(
            workflow,
            WorkflowRunStepRecords.workflowFailure(
                step, path, code, message, attempt = attempt, dispatched = dispatched,
            ),
        )
    }

    private suspend fun handleAiFallback(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        path: String,
        failureCode: String,
        failureMessage: String,
        allowAiFallback: Boolean,
        service: DroidCueAccessibilityService,
        failureDispatched: Boolean = false,
        failureStage: String = "pre_dispatch",
        failureTargetPackage: String = "",
        blockDeadlineElapsedMs: Long? = null,
        blockTimeoutCode: String = "repeat_timeout",
        blockTimeoutMessage: String = "重复块超时",
        originalRisk: dev.droidcue.app.safety.WorkflowRepairOriginalRisk? = null,
        failureScenePackage: String = "",
        failureWindowIdentity: String = "",
        failureInputTarget: ElementTargetSpec? = null,
        observedFailurePackage: String = "",
        observedFailureWindowIdentity: String = "",
    ): WorkflowFallbackResolution {
        if (!workflow.policy.aiFallback || !allowAiFallback) return WorkflowFallbackResolution.NotTriggered
        val now = elapsedClock()
        if (budgetExpired()) {
            return WorkflowFallbackResolution.Failed(
                "timeout",
                withPendingHint(budgetTimeoutMessage(), failureDispatched),
                failureDispatched,
            )
        }
        val taskDeadline = runBudget.deadlineElapsedMs
        val repairDeadline = repairDeadlineElapsedMs(workflow)
        val effectiveDeadline = WorkflowFallbackPolicy.effectiveDeadlineElapsedMs(
            taskDeadlineElapsedMs = taskDeadline,
            blockDeadlineElapsedMs = blockDeadlineElapsedMs,
            repairDeadlineElapsedMs = repairDeadline,
        ) ?: repairDeadline
        val repairTimeoutMessage = "AI 修复超过剩余时长上限，已停止"
        val deadlineResolver: (Long) -> WorkflowDeadlineOutcome? = { nowElapsed ->
            WorkflowFallbackPolicy.resolveDeadlineOutcome(
                nowElapsedMs = nowElapsed,
                taskDeadlineElapsedMs = taskDeadline,
                taskTimeoutMessage = budgetTimeoutMessage(),
                blockDeadlineElapsedMs = blockDeadlineElapsedMs,
                blockTimeoutCode = blockTimeoutCode,
                blockTimeoutMessage = blockTimeoutMessage,
                repairDeadlineElapsedMs = repairDeadline,
                repairTimeoutMessage = repairTimeoutMessage,
            )
        }
        val session = WorkflowFallbackSession(
            runner = repairRunner,
            state = repairState,
            recordStep = { data -> recordStep(workflow, data) },
            updateProgress = { text -> updateProgress("$path $text") },
            audit = { actionType, risk, decision, targetApp, summary ->
                audit(workflow, actionType, risk, decision, targetApp, summary)
            },
            isCancelled = { cancelRequested },
            awaitConfirmation = { request ->
                updateProgress("等待确认：${request.action}")
                val ownerId = _current.value?.id.orEmpty()
                val tagged = if (request.taskId.isBlank() && ownerId.isNotBlank()) {
                    request.copy(taskId = ownerId)
                } else {
                    request
                }
                val choice = confirmationManager.request(tagged, cancelCheck = { cancelRequested })
                updateProgress("$path AI 修复")
                choice
            },
            verify = { targetStep, failure, snapshot, evidence, explicitOnly, context ->
                verifyRepairStep(
                    targetStep, failure, snapshot, evidence, explicitOnly, context, service,
                    deadlineElapsedMs = effectiveDeadline,
                )
            },
            clock = elapsedClock,
            cancelSource = { cancelReason },
        )
        val elapsed = (now - runStartedElapsed).coerceAtLeast(0L)
        val deviceLocked = runCatching { service.isDeviceLocked() }.getOrDefault(true)
        return session.handleFailure(
            workflow = workflow,
            step = step,
            path = path,
            failureCode = failureCode,
            failureMessage = failureMessage,
            elapsedMs = elapsed,
            deviceLocked = deviceLocked,
            autoUnlockFlow = !allowAiFallback,
            remainingBudgetMs = if (runBudget.limited) budgetRemainingMs() else null,
            budgetTimeoutMessage = budgetTimeoutMessage(),
            deadlineElapsedMs = effectiveDeadline,
            deadlineCode = "ai_repair_timeout",
            deadlineMessage = repairTimeoutMessage,
            deadlineResolver = deadlineResolver,
            failureDispatched = failureDispatched,
            failureStage = failureStage,
            targetPackage = failureTargetPackage.ifBlank { step.packageName.orEmpty() },
            originalRisk = originalRisk,
            failureScenePackage = failureScenePackage,
            failureWindowIdentity = failureWindowIdentity,
            failureInputTarget = failureInputTarget,
            observedFailurePackage = observedFailurePackage,
            observedFailureWindowIdentity = observedFailureWindowIdentity,
        )
    }

    private suspend fun verifyRepairStep(
        step: WorkflowStep,
        failure: RepairableFailureKind,
        snapshot: UiSnapshot,
        evidence: String?,
        explicitOnly: Boolean,
        context: WorkflowRepairVerifyContext,
        service: DroidCueAccessibilityService,
        deadlineElapsedMs: Long? = null,
    ): WorkflowRepairVerification {
        val enricher = snapshotOcr
        val selfPackage = runCatching { service.packageName }.getOrNull()
        val ocrEnrich: (suspend (UiSnapshot) -> UiSnapshot?)? = if (enricher != null && enricher.available()) {
            { snap ->
                try {
                    enricher.enrich(snap, force = true, deadlineElapsedMs = deadlineElapsedMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        } else {
            null
        }
        return WorkflowRepairVerifyPolicy.verify(
            step = step,
            failure = failure,
            snapshot = snapshot,
            evidence = evidence,
            explicitOnly = explicitOnly,
            context = context.copy(selfPackageName = context.selfPackageName ?: selfPackage),
            ocrEnrich = ocrEnrich,
        )
    }

    private fun recordStep(workflow: WorkflowDefinition, step: TaskStepData) {
        synchronized(stepsLock) {
            steps += step.copy(seq = steps.size + 1)
        }
        updateStateSteps()
        audit(workflow, "step", "none", step.result, step.targetSummary, "${step.actionSummary} ${step.error.orEmpty()}".trim().take(200))
    }

    private fun recordFailure(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        path: String,
        message: String,
        code: String,
        startedAt: Long,
        precheck: String = "",
        attempt: Int = 0,
        dispatched: Boolean = false,
        targetSummaryOverride: String? = null,
    ) {
        recordStep(
            workflow,
            TaskStepData(
                seq = 0,
                actor = "workflow",
                iterationPath = path,
                actionSummary = step.displayTitle,
                targetSummary = targetSummaryOverride?.takeIf { it.isNotBlank() }
                    ?: step.target?.display ?: step.packageName ?: "",
                precheck = precheck,
                postcheck = WorkflowRunStepRecords.failurePostcheck(code, attempt, dispatched),
                result = "failed",
                error = message,
                elapsedMs = elapsedClock() - startedAt,
            )
        )
    }

    private fun recordDenied(workflow: WorkflowDefinition, step: WorkflowStep, path: String, message: String) {
        recordStep(
            workflow,
            TaskStepData(
                seq = 0,
                actor = "user",
                iterationPath = path,
                actionSummary = "${step.displayTitle}（等待确认）",
                targetSummary = step.target?.display ?: step.packageName ?: "",
                precheck = "需要用户确认",
                postcheck = "用户决策",
                result = "denied",
                error = message,
                elapsedMs = 0,
            )
        )
    }

    private fun publishState(state: ActiveRunState) {
        // M16-02: a late publish from a cleared generation must never recreate old run state.
        if (!workflowGenerationCurrent()) return
        val genState: ActiveRunState
        val observer: ((ActiveRunState) -> Unit)?
        synchronized(stateLock) {
            stateGenerationCounter++
            genState = state.copy(stateGeneration = stateGenerationCounter)
            _current.value = genState
            observer = stateObserver
        }
        notifyStateObserver(observer, genState)
    }

    /** H5-05: serialized, generation-checked observer delivery; stale snapshots are dropped. */
    private fun notifyStateObserver(observer: ((ActiveRunState) -> Unit)?, state: ActiveRunState) {
        if (observer == null) return
        synchronized(observerNotifyLock) {
            val latest = synchronized(stateLock) { _current.value }
            if (latest == null || latest.id != state.id ||
                latest.stateGeneration != state.stateGeneration
            ) {
                return
            }
            if (lastNotifiedRunId == state.id && state.stateGeneration <= lastNotifiedGeneration) return
            lastNotifiedRunId = state.id
            lastNotifiedGeneration = state.stateGeneration
        }
        // H19-01: observer ordering/generation control stays under observerNotifyLock, but the
        // external callback runs outside it. A callback may wait for clear-all-data settlement
        // while the clear thread cancels this run; holding the lock across the callback deadlocks.
        afterStateObserverOrderingLockHook?.let { runCatching { it() } }
        runCatching { observer(state) }
    }

    private fun updateStateSteps() {
        if (!workflowGenerationCurrent()) return
        val current = _current.value ?: return
        publishState(current.copy(steps = synchronized(stepsLock) { steps.toList() }))
    }

    private fun updateProgress(text: String) {
        if (!workflowGenerationCurrent()) return
        val current = _current.value ?: return
        if (!current.isActive) return
        publishState(current.copy(progress = text))
        TaskForegroundService.update(
            appContext, "DroidCue · 流程 ${current.workflowName}", text.take(64), ownerId = current.id,
        )
    }

    private fun updateIteration(iteration: Int, total: Int, label: String) {
        if (!workflowGenerationCurrent()) return
        val current = _current.value ?: return
        publishState(current.copy(outerIteration = iteration, outerTotal = total, progress = label))
        TaskForegroundService.update(
            appContext, "DroidCue · 流程 ${current.workflowName}", label, ownerId = current.id,
        )
    }

    private fun audit(workflow: WorkflowDefinition, actionType: String, risk: String, decision: String, targetApp: String, summary: String) {
        beforeAuditWriteHook?.let { runCatching { it() } }
        runCatching {
            writeWorkflowData {
                db.addAudit(
                    AuditEntry(
                        source = "workflow:${workflow.id}",
                        actionType = actionType,
                        riskLevel = risk,
                        decision = decision,
                        targetApp = targetApp,
                        summary = summary.take(300),
                    )
                )
            }
        }
    }

    /** M7: WakeLock ownership is instance-local, so an old run can never release a newer run's lock. */
    private fun acquireWakeLock(): PowerManager.WakeLock? = runCatching {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "DroidCue:workflow").also {
            it.setReferenceCounted(false)
            it.acquire(10 * 60 * 1000L)
        }
    }.getOrNull()

    private fun releaseWakeLock(lock: PowerManager.WakeLock?) {
        runCatching { lock?.release() }
    }

    /** Persists terminal state/record/notification only; gate release and callbacks follow relock (B4). */
    private fun finalizeState(
        status: TaskStatus,
        summary: String?,
        errorCode: String?,
        cancel: String?,
        pendingVerify: Boolean = false,
    ): PendingCompletion? {
        val finished = System.currentTimeMillis()
        var recordToSave: RunRecord? = null
        var stateObserverToNotify: ((ActiveRunState) -> Unit)? = null
        // H17-03: publish-time protection must happen BEFORE terminal CANCELLED becomes visible.
        // Invoked outside stateLock because the TaskEngine callback takes dataWriteLock.
        var preparedCancelId: String? = null
        if (status == TaskStatus.CANCELLED) {
            val activeId = synchronized(stateLock) { _current.value?.takeIf { it.isActive }?.id }
            val preparedObserver = synchronized(stateLock) { cancelledPublishObserver }
            if (activeId != null && preparedObserver != null) {
                runCatching { preparedObserver(activeId, cancel ?: cancelReason ?: "cancelled_by_user") }
                preparedCancelId = activeId
            }
        }
        var abortObserver: ((String) -> Unit)? = null
        val completion = synchronized(stateLock) {
            abortObserver = cancelledPublishAbortObserver
            val current = _current.value
            if (current == null || !current.isActive) {
                null
            } else {
                val stepList = synchronized(stepsLock) { steps.toList() }
                stateGenerationCounter++
                val finalState = current.copy(
                    status = status,
                    progress = when (status) {
                        TaskStatus.SUCCEEDED -> "已完成"
                        TaskStatus.CANCELLED -> "已终止"
                        TaskStatus.FAILED -> "执行失败"
                        else -> current.progress
                    },
                    steps = stepList,
                    // L1: cancelled terminal summaries carry CANCELLED + original source + step path,
                    // original failure and stop reason through to active state / task records / UI.
                    resultSummary = if (status == TaskStatus.SUCCEEDED || status == TaskStatus.CANCELLED) summary else null,
                    error = if (status == TaskStatus.FAILED) summary else null,
                    errorCode = errorCode,
                    cancelReason = cancel,
                    pendingVerify = pendingVerify,
                    finishedAt = finished,
                    stateGeneration = stateGenerationCounter,
                )
                _current.value = finalState
                stateObserverToNotify = stateObserver
                val record = runRecord?.copy(
                    status = status,
                    cancelReason = cancel,
                    finishedAt = finished,
                    error = if (status == TaskStatus.FAILED) summary else null,
                    errorCode = errorCode,
                    summary = summary,
                    totalElapsedMs = finished - current.startedAt,
                    steps = stepList,
                )
                if (record != null) {
                    runRecord = record
                    recordToSave = record
                }
                // M7/N3-M02: clear all run-owned hooks/Job identity in the same lock that verifies this
                // is still the active run, so a stale completion/cancel can never touch a newer run.
                val callback = finishedObserver
                runJob = null
                stateObserver = null
                finishedObserver = null
                cancelledPublishObserver = null
                cancelledPublishAbortObserver = null
                PendingCompletion(
                    id = current.id,
                    finalState = finalState,
                    callback = callback,
                )
            }
        }
        if (completion == null) {
            if (preparedCancelId != null) {
                abortObserver?.let { runCatching { it(preparedCancelId!!) } }
            }
            return null
        }
        notifyStateObserver(stateObserverToNotify, completion.finalState)
        val recordSaveOutcome = if (recordToSave != null) {
            val record = recordToSave!!
            beforeFinalizeSaveHook?.let { runCatching { it() } }
            // H19-03/L-01: check the terminal run write outcome; a failed clear leaves the epoch
            // unchanged and the record is written after the freeze settles, while a confirmed
            // clear drops the old-generation record. UNAVAILABLE keeps a pending terminal save
            // that is retried against this run's frozen epoch (never silently left RUNNING).
            val outcome = runCatching {
                writeWorkflowDataOutcome(runDataEpoch) { db.saveRun(record) }
            }.getOrElse { EpochWriteOutcome.UNAVAILABLE }
            when (outcome) {
                EpochWriteOutcome.WRITTEN, EpochWriteOutcome.STALE -> {
                    clearPendingTerminalSave(record.id)
                    outcome
                }
                EpochWriteOutcome.UNAVAILABLE -> {
                    registerPendingTerminalSave(record, runDataEpoch)
                    EpochWriteOutcome.UNAVAILABLE
                }
                EpochWriteOutcome.RETRY -> {
                    registerPendingTerminalSave(record, runDataEpoch)
                    EpochWriteOutcome.UNAVAILABLE
                }
            }
        } else {
            EpochWriteOutcome.WRITTEN
        }
        val terminalRecordPersisted =
            recordSaveOutcome == EpochWriteOutcome.WRITTEN || recordSaveOutcome == EpochWriteOutcome.STALE
        // M10-01: preliminary generation read is exposed to tests, but the decision is never based
        // on it: the generation check and finish() notification publish run atomically under the
        // shared dataWriteLock barrier (same lock order as TaskEngine.finalize: dataWriteLock ->
        // service ownerLock, verified no reverse acquisition exists).
        val preliminaryGenerationValid = workflowGenerationCurrent()
        afterWorkflowGenerationReadHook?.let { runCatching { it() } }
        val resultTitle = when (status) {
            TaskStatus.SUCCEEDED -> "DroidCue · 流程完成"
            TaskStatus.CANCELLED -> "DroidCue · 流程已终止"
            TaskStatus.FAILED -> "DroidCue · 流程失败"
            else -> "DroidCue"
        }
        val resultText = (summary ?: "流程结束").take(180)
        val completionId = completion?.id
        if (dataWriteBarrier != null) {
            val publishOutcome = if (!terminalRecordPersisted) {
                EpochWriteOutcome.UNAVAILABLE
            } else {
                runCatching {
                    writeWorkflowDataOutcome {
                        TaskForegroundService.finish(appContext, resultTitle, resultText, ownerId = completionId)
                    }
                }.getOrDefault(EpochWriteOutcome.UNAVAILABLE)
            }
            if (publishOutcome != EpochWriteOutcome.WRITTEN) {
                // Old generation / unavailable: always stop the foreground service without a result notification.
                TaskForegroundService.finish(
                    appContext, "DroidCue · 已终止", "流程已终止",
                    ownerId = completionId, postResult = false,
                )
            }
        } else {
            runCatching {
                if (!preliminaryGenerationValid) {
                    TaskForegroundService.finish(
                        appContext, "DroidCue · 已终止", "流程已终止",
                        ownerId = completionId, postResult = false,
                    )
                } else {
                    TaskForegroundService.finish(appContext, resultTitle, resultText, ownerId = completionId)
                }
            }
        }
        return completion
    }
}

/**
 * B4 completion order: relock/audit first, then release the execution gate (which notifies the
 * unified idle listener), with the finished observer invoked before that listener and the optional
 * external finalize hook afterwards. Hook failures must never break run finalization.
 */
internal suspend fun finishRunAfterRelease(
    relock: suspend () -> Unit,
    releaseGate: (afterRelease: () -> Unit) -> Unit,
    onFinished: (() -> Unit)?,
    onRunFinalized: (() -> Unit)?,
) {
    try {
        relock()
    } catch (_: Throwable) {
        // Relock failures must never strand the execution gate.
    }
    releaseGate {
        onFinished?.let { runCatching { it() } }
    }
    onRunFinalized?.let { runCatching { it() } }
}

private val WORKFLOW_GLOBAL_KEYS = setOf("back", "home", "recents", "notifications")

private const val OCR_RETRY_INTERVAL_MS = 700L

/** H-07: per-run dispatched-but-unverified facts keyed by step path (nested lists share one run). */
private class PendingDispatchState {
    private val paths = LinkedHashSet<String>()

    @Synchronized
    fun reset() {
        paths.clear()
    }

    @Synchronized
    fun mark(path: String) {
        if (path.isNotBlank()) paths += path
    }

    @Synchronized
    fun clear(path: String) {
        paths -= path
    }

    @Synchronized
    fun isPending(path: String): Boolean = path in paths

    @Synchronized
    fun anyPending(): Boolean = paths.isNotEmpty()
}

/**
 * B-02①: scene that satisfied the step precondition. [inputReceiver] is only set when the
 * precondition uniquely confirmed the original type step's editable receiver; title/non-input
 * preconditions keep their package/window constraint without being treated as an input receiver.
 */
private data class VerifiedPreconditionScene(
    val packageName: String,
    val windowIdentity: String,
    val inputReceiver: ElementTargetSpec? = null,
)

/** Pure retry/fallback gates shared by WorkflowRunner (H28/H5). */
internal object WorkflowRetryPolicy {
    /** Unknown outcomes and actions accepted/interrupted after start must never be auto-replayed. */
    fun shouldStopAfterFailure(failure: ActionResult.Failure): Boolean =
        failure.uncertain || failure.sideEffectStarted

    /**
     * Coordinate/OCR fallback is allowed only for a genuine first tree miss: never for ambiguous,
     * changed or truncated trees, cancellations, stale targets or side effects already started.
     */
    fun mayFallbackToCoordinateOrOcr(failure: ActionResult.Failure): Boolean =
        failure.notFound && !failure.cancelled && !failure.uncertain && !failure.stale &&
            !failure.sideEffectStarted && !failure.message.contains("snapshot_stale")
}

    private sealed class ExecutionResult {
        data class Success(val summary: String, val pendingVerify: Boolean = false) : ExecutionResult()
        data class Failed(
            val message: String,
            val code: String,
            val pendingVerify: Boolean = false,
        ) : ExecutionResult()
        data class Blocked(
            val code: String,
            val message: String,
            val pendingVerify: Boolean = false,
            /** M5-07: immutable actual hit package carried through the terminal result. */
            val packageName: String = "",
        ) : ExecutionResult()
        data class Cancelled(
            val reason: String,
            val summary: String? = null,
            val pendingVerify: Boolean = false,
        ) : ExecutionResult()
    }
