package dev.droidcue.app.task

import android.content.Context
import android.os.SystemClock
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentLoopPolicy
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.TaskMemoryPolicy
import dev.droidcue.app.context.ContextIntent
import dev.droidcue.app.context.ContextScreenBridge
import dev.droidcue.app.context.ContextScreenSnapshot
import dev.droidcue.app.context.ContextStateRepository
import dev.droidcue.app.context.DbContextStatePersistence
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AuditEntry
import dev.droidcue.app.data.RecordItem
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskCompensationReceipt
import dev.droidcue.app.data.TaskCompensationRecord
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.newId
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.record.RecordedStepEvent
import dev.droidcue.app.safety.AuditTargetPolicy
import dev.droidcue.app.service.NotificationHelper
import dev.droidcue.app.service.TaskForegroundService
import dev.droidcue.app.workflow.ActiveRunState
import dev.droidcue.app.workflow.AutomationCommandResolver
import dev.droidcue.app.workflow.AutomationResolution
import dev.droidcue.app.workflow.RunStart
import dev.droidcue.app.workflow.WorkflowRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

data class ActiveTaskState(
    val id: String,
    val instruction: String,
    val source: TaskSource,
    val clientName: String? = null,
    val status: TaskStatus = TaskStatus.RUNNING,
    val progress: String = "准备执行",
    val planCurrent: Int? = null,
    val planTotal: Int? = null,
    val steps: List<TaskStepData> = emptyList(),
    val voiceTranscripts: List<VoiceLine> = emptyList(),
    val resultSummary: String? = null,
    val error: String? = null,
    val errorCode: String? = null,
    val cancelReason: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val pendingUserType: String? = null,
    val pendingUserMessage: String? = null,
    /** Paused at a safe boundary: still active and holding the execution lock; same taskId resumes. */
    val paused: Boolean = false,
    val workflowId: String? = null,
    val workflowVersion: Int? = null,
    val sessionId: String? = null,
    /** H2: per-task duration override (MCP max_duration_ms); null = App default 10 minutes. */
    val maxDurationMs: Long? = null,
    /** H-07: dispatched side effect remains unverified; keep MCP paused for human check. */
    val pendingVerify: Boolean = false,
    /** H14-03: data generation frozen when this task started; UI repair drafts carry it. */
    val dataEpoch: Long = 0L,
    /** Contextual follow-up task that continued/retried a previous task (null for new tasks). */
    val continuedFromTaskId: String? = null,
    /** Context route intent name for observability ("RETRY_TASK" etc.); null for independent tasks. */
    val contextIntent: String? = null,
) {
    val isActive: Boolean
        get() = status == TaskStatus.RUNNING || status == TaskStatus.QUEUED
}

sealed class SubmitResult {
    data class Started(val taskId: String) : SubmitResult()
    data class Busy(val activeTaskId: String) : SubmitResult()
    /** H8-02: cancellation was accepted before start; the stable external task id is preserved. */
    data class Cancelled(
        val taskId: String,
        val message: String = "任务已在启动前取消",
        val cancelReason: String = "cancelled_before_start",
    ) : SubmitResult()
    /** H19-03: retryable=true means the clear transaction was undecided; callers may retain work. */
    data class Error(val message: String, val retryable: Boolean = false) : SubmitResult()
    /**
     * H8-01 residual: admission/exit rollback failed; the pending start ticket stays visible and
     * compensation cleanup is required. Never disguise this as Busy/Error/Cancelled.
     */
    data class PersistenceUnavailable(
        val message: String,
        val taskId: String? = null,
        val cancelReason: String? = null,
    ) : SubmitResult()
}

/** MCP submission result: adds queue admission without changing non-MCP callers' Busy semantics. */
sealed class McpSubmitResult {
    data class Started(val taskId: String) : McpSubmitResult()
    data class Queued(val taskId: String, val position: Int) : McpSubmitResult()
    data class Busy(val activeTaskId: String, val blockerId: String = activeTaskId) : McpSubmitResult()
    data class QueueFull(val limit: Int) : McpSubmitResult()
    /** H8-02: accepted pre-start cancellation with the original external task id receipt. */
    data class Cancelled(
        val taskId: String,
        val message: String = "任务已在启动前取消",
        val cancelReason: String = "cancelled_before_start",
    ) : McpSubmitResult()
    data class Error(val message: String) : McpSubmitResult()
    /** H8-01 residual: explicit persistence-unavailable receipt with compensation pending. */
    data class PersistenceUnavailable(
        val taskId: String?,
        val message: String,
        val cancelReason: String? = null,
    ) : McpSubmitResult()
}

/** H16-02/M16-06: structured task cancellation outcome shared by MCP/voice/web callers. */
enum class TaskCancelStatus { NOT_FOUND, REQUESTED, PERSISTENCE_PENDING, CANCELLED }

data class TaskCancelReceipt(
    val status: TaskCancelStatus,
    val taskId: String? = null,
    val cancelReason: String? = null,
    val message: String? = null,
    val errorCode: String? = null,
    val retryable: Boolean = false,
    /** True only when this call durably accepted/performed the cancellation (legacy Boolean). */
    val accepted: Boolean = status == TaskCancelStatus.REQUESTED,
    /** H19/M19-03: canonical internal instance id (never an external alias display id). */
    val internalTaskId: String? = null,
) {
    val persistenceFailed: Boolean get() = status == TaskCancelStatus.PERSISTENCE_PENDING
    val terminal: Boolean get() = status == TaskCancelStatus.CANCELLED
}

/** H12-03: result of an atomic clear-all-data attempt (DB transaction + generation swap). */
data class DataClearReceipt(
    val cleared: Boolean,
    val error: String? = null,
    val cleanupPending: Boolean = false,
)

/** H3: tasks waiting for the user (password / take-over / needs_user) pause MCP auto-drain until dismissed. */
object McpAutoDrainPolicy {
    fun requiresUserHold(
        status: TaskStatus,
        pendingUserType: String? = null,
        cancelReason: String? = null,
        errorCode: String? = null,
        pendingVerify: Boolean = false,
    ): Boolean = status == TaskStatus.NEEDS_USER ||
        pendingUserType == "take_over" ||
        pendingUserType == "needs_user" ||
        cancelReason == "take_over" ||
        cancelReason == "needs_user" ||
        errorCode == "take_over" ||
        errorCode == "needs_user" ||
        errorCode == "pending_verify" ||
        pendingVerify
}

@Serializable
data class McpTaskStatus(
    val taskId: String,
    val status: String,
    val instruction: String = "",
    val progressStep: Int = 0,
    val lastAction: String? = null,
    val app: String? = null,
    val summary: String? = null,
    val error: String? = null,
    val errorCode: String? = null,
    val cancelReason: String? = null,
    val pendingUserActionType: String? = null,
    val pendingUserMessage: String? = null,
    val stepCount: Int = 0,
    val elapsedMs: Long = 0L,
    val createdAt: Long = 0L,
    val terminal: Boolean = false,
    /** M10-03: temporary compensation-pending receipt; never cached as a long-lived terminal. */
    val compensationPending: Boolean = false,
)

class TaskEngine(
    private val context: Context,
    private val db: AppDatabase,
    private val settingsStore: SettingsStore,
    val confirmationManager: ConfirmationManager,
    private val agentEngine: AgentEngine,
    private val executionGate: ExecutionGate,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val onStepRecorded: (RecordedStepEvent) -> Unit = {},
    private val workflowRunner: WorkflowRunner? = null,
    /** M-09: persistent external t_* <-> internal r_* alias store (defaults to the DB table). */
    private val mcpAliasStore: McpTaskAliasStore? = null,
    /** M-09/N3-H01: shared persistent idempotency ledger (same instance as McpServer). */
    private val mcpIdempotencyStore: McpIdempotencyStore? = null,
    /** H12-03: durable cancellation journal used when SQLite cancel writes all fail. */
    private val cancelMarkerJournal: CancelMarkerJournal = SharedPrefsCancelMarkerJournal(context),
    /** Optional context screen provider override (tests); default reads the accessibility service. */
    private val contextScreenProvider: () -> ContextScreenSnapshot? = { ContextScreenBridge.current() },
    /** Monotonic clock for the pause gate (same domain as AgentEngine.elapsedClock). */
    private val pauseGateClock: () -> Long = { SystemClock.elapsedRealtime() },
) : DataClearBarrier {
    private val _current = MutableStateFlow<ActiveTaskState?>(null)
    /** Cooperative pause gate checked by AgentEngine before model calls/action dispatch/waits. */
    private val pauseGate = TaskPauseGate(clock = pauseGateClock)
    /** Test hook: bounded wait for a superseded paused task to release the execution gate. */
    @Volatile internal var pausedSupersedeWaitMs: Long = 1800L
    /** Progress text to restore when a paused task resumes (guarded by instanceBinding lock). */
    private var progressBeforePause: String? = null
    /** Fused, overwrite-only context snapshot store (memory + single-row DB). */
    val contextState: ContextStateRepository = ContextStateRepository(
        persistence = DbContextStatePersistence(db),
        epochProvider = { currentDataEpoch() },
    )
    private fun currentContextScreen(): ContextScreenSnapshot? =
        runCatching { contextScreenProvider() }.getOrNull()
    private fun contextIntentOf(name: String?): ContextIntent? = name?.let { raw ->
        ContextIntent.entries.firstOrNull { it.name == raw }
    }
    private fun isContinuationIntent(intent: ContextIntent?): Boolean = intent != null &&
        intent in setOf(
            ContextIntent.RETRY_TASK,
            ContextIntent.CONTINUE_TASK,
            ContextIntent.ADJUST_ACTION,
            ContextIntent.MODIFY_INSTRUCTION,
        )
    val current: StateFlow<ActiveTaskState?> = _current.asStateFlow()
    /**
     * M19-03: observable cancellation-protection state version. It changes whenever a
     * cancellation token/protection entry is added, migrated, finished or cleared, so UI
     * watchers can re-check a bound task even when its visible status did not change again.
     */
    private val _cancelProtectionVersion = MutableStateFlow(0L)
    val cancelProtectionVersion: StateFlow<Long> = _cancelProtectionVersion
    private fun bumpCancelProtectionVersion() {
        _cancelProtectionVersion.value = _cancelProtectionVersion.value + 1L
    }

    private val deferredInstructions = ArrayDeque<QueuedInstruction>()
    /** N3-M01/N4-H03: failed/cancelled instance ids whose deferred appends must never run. */
    private val deferredTerminalOwners = LinkedHashSet<String>()
    /** H7-02/M5-03: owners whose already-dequeued appends are revoked (replacement/terminal/clear). */
    private val deferredRevokedOwners = LinkedHashSet<String>()
    private val deferredLock = Any()
    /**
     * H7-02/M5-03: data-clear generation. Captured when an append is enqueued and re-checked across
     * dequeue -> admission -> Busy requeue -> final commit so cleared/replaced work never resurrects.
     */
    /**
     * H17-04: persistent generation is a mandatory startup phase. Until the metadata loads (or
     * is confirmed absent after migration) recovery/new writes stay fail-closed and retryable.
     */
    @Volatile
    private var dataClearEpoch: Long = 0L
    @Volatile
    private var dataEpochLoaded: Boolean = false
    @Volatile
    private var dataEpochLoadError: Throwable? = null
    private val dataEpochLoadLock = Any()
    /**
     * H17-01: explicit scheduling freeze active for the whole clear-all-data transaction and
     * old-generation revocation. Queue drain, idle dispatch, admissions and pre-hook callbacks
     * must never start/persist an old-generation task while this is set.
     */
    @Volatile
    private var dataClearFrozen: Boolean = false
    /** H18-02: serializes freeze wait/unfreeze notifications and identifies the clear owner thread. */
    private val dataClearStateLock = Any()
    @Volatile
    private var dataClearOwnerThread: Thread? = null
    /** H18-02: drain requested while frozen is replayed after the clear attempt settles. */
    private var drainRequestedAfterFreeze = false
    /** H18-02 test hook: runs after dataClearFrozen is set and before the clear transaction lock. */
    @Volatile
    internal var beforeDataClearLockHook: (() -> Unit)? = null
    /**
     * H17-03: automation cancel-protection tokens bound to a run until its task row is saved or
     * compensation is registered. Guarded by dataWriteLock.
     */
    private val automationCancelTokens = HashMap<String, Long>()
    /**
     * H8-03: write barrier shared by admission, terminal save, delayed audit and clear-all-data.
     * Lock order: dataWriteLock -> queueLock / instanceBinding (never the reverse).
     */
    private val dataWriteLock = Any()
    /** H8-03: data generation captured when each instance's admission started (cleared on clear). */
    private val instanceEpochs = LinkedHashMap<String, Long>()
    private fun pruneRevokedOwnersLocked() {
        while (deferredRevokedOwners.size > DEFERRED_TERMINAL_OWNER_LIMIT) {
            val iterator = deferredRevokedOwners.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }
    /** M5-03: explicit replacement only removes appends owned by the replaced instance (incl. dequeued). */
    private fun clearDeferredForInstance(ownerId: String) {
        synchronized(deferredLock) {
            deferredRevokedOwners.add(ownerId)
            pruneRevokedOwnersLocked()
            val iterator = deferredInstructions.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().ownerInstanceId == ownerId) iterator.remove()
            }
            deferredTerminalOwners.remove(ownerId)
        }
    }
    private val mcpQueue = McpTaskQueue(aliasStore = mcpAliasStore ?: DbMcpTaskAliasStore(db))
    /** TaskEngine queue/alias lock. NEVER nest the idempotency store lock inside this lock. */
    private val queueLock = Any()
    private var drainingMcpQueue = false
    /** M5-02: true only while the drainer actually owns waiting/dequeued work (not an empty idle check). */
    private var drainWorkClaimed = false
    private var drainClaimedDeferred: DeferredWork? = null
    private var drainRequested = false
    /** N-M01: atomic hold/dismiss state machine shared by finalize/finalizeAutomation/dismiss. */
    private val attentionHold = TaskAttentionHoldGate()
    /** N-M02: per-task instance binding for append-instruction checks/buffers and state updates. */
    private val instanceBinding = TaskInstanceBinding()
    /** H5-05/M5-08: per-instance generation high-water mark and in-memory terminal statuses. */
    private val seenRunGenerations = HashMap<String, Long>()
    private val terminalInstances = LinkedHashMap<String, TaskStatus>()
    /** H5-03/H6-01/H6-02: per-instance start admission shared by direct and queued starts. */
    private data class PendingStart(
        val internalId: String,
        val externalId: String?,
        val queueId: String?,
        val token: Long,
        val instruction: String = "",
        /** H8-03: data generation of this admission; stale generations may never persist. */
        val epoch: Long = 0L,
        var cancelled: Boolean = false,
        var cancelSource: String? = null,
        var committed: Boolean = false,
        /** H8-01: Busy/Error exit in progress; stays visible until rollback/decision completes. */
        var exiting: Boolean = false,
        /** H8-01 residual: rollback failed; ticket stays visible until compensation succeeds. */
        var compensationPending: Boolean = false,
        var compensationError: String? = null,
    )
    private enum class CompensationMode { ROLLBACK_PRE_START, FINALIZE_CANCEL }
    private data class PendingCompensation(
        val internalId: String,
        val externalId: String?,
        val queueId: String?,
        val instruction: String,
        val receipt: TaskStartAdmission.Receipt?,
        val touchIdempotency: Boolean,
        val mode: CompensationMode,
        val epoch: Long,
        val cancelSource: String? = null,
        var lastError: String? = null,
        /** H18-07: keep the cancelled pending-start ticket until its submit settles. */
        val retainPendingStart: Boolean = false,
    )
    private val pendingStarts = HashMap<String, PendingStart>()
    private val pendingStartAliases = HashMap<String, String>()
    private val pendingCompensations = LinkedHashMap<String, PendingCompensation>()
    /** H7-02/H6-01: tickets revoked by clear-all-data etc. after being removed from the map. */
    private val revokedPendingStarts = LinkedHashMap<String, String>()
    private var pendingStartCounter = 0L
    private val stepsLock = Any()
    private val steps = mutableListOf<TaskStepData>()
    private val voiceLines = mutableListOf<VoiceLine>()
    /** M5-08 test hook: runs after terminal state publish and before the DB terminal save. */
    @Volatile
    internal var beforeFinalizeSaveHook: (() -> Unit)? = null
    /**
     * M10-02 test hook: runs right after a compensation intent was durably persisted and before
     * any destructive cleanup; throwing simulates a process crash in that exact window.
     */
    @Volatile
    internal var afterCompensationIntentPersistHook: ((String) -> Unit)? = null
    /** M5-09: explicit startup recovery state; never report persisted RUNNING as live when failed. */
    private val startupRecoveryLock = Any()
    @Volatile private var startupRecoveryDone = false
    @Volatile private var startupRecoveryError: Throwable? = null
    /** M6-01: fixed old-process instance set captured once at construction. */
    private var startupRecoveryTaskIds: List<String>? = null
    private var startupRecoveryRunIds: List<String>? = null
    private var startupRecoverySnapshotCaptured = false
    /**
     * H12-02: compensation-table restoration is a retryable phase of startup recovery. A failed
     * read must never be treated as an empty table (which would let ordinary recovery turn a
     * FINALIZE_CANCEL RUNNING row into FAILED(interrupted)).
     */
    private val compensationRestoreLock = Any()
    @Volatile private var compensationRestoreDone = false
    @Volatile private var compensationRestoreError: Throwable? = null
    /**
     * M12-01: true while clear-all-data is running post-barrier scheduler cleanup; new-generation
     * scheduler operations wait here so old trigger/alarm/retry snapshots cannot race cleanup.
     */
    private val dataClearCleanupLock = Any()
    @Volatile private var dataClearCleanupPending = false
    /** H12-03: serializes complete clear-all-data attempts so retries cannot interleave. */
    private val dataClearOperationLock = Any()
    /** H12-03: invoked under dataWriteLock after the DB clear succeeded and BEFORE epoch advance. */
    private val preDataClearHooks = CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var dataClearFailure: Throwable? = null
    @Volatile private var dataClearListenerError: String? = null
    /** H10-02/M10-02: listeners invoked after the shared data-clear barrier finished (e.g. scheduler prefs). */
    private val dataClearListeners = CopyOnWriteArrayList<() -> Boolean>()
    /** M12-01 test hook: runs after the write barrier released and before clear listeners clean up. */
    @Volatile internal var beforeDataClearListenersHook: (() -> Unit)? = null
    /**
     * H19-03 test hook: runs after awaiting clear settlement and before acquiring dataWriteLock,
     * exposing the exact window where a clear freeze can begin before the in-lock epoch check.
     */
    @Volatile internal var afterSettleBeforeWriteLockHook: (() -> Unit)? = null

    /**
     * H12-03: accepted-cancel protection for in-memory/DB-fallback instances whose DB cancel marker
     * or terminal save failed. Kept fail-closed and retried until durable in DB or journal.
     */
    private data class PendingCancelProtection(
        val internalId: String,
        var source: String,
        var externalId: String?,
        var instruction: String,
        var taskSaved: Boolean,
        var allowTerminalCancel: Boolean,
        var memoryTerminal: Boolean,
        var dbMarkerPersisted: Boolean,
        var journalPersisted: Boolean,
        var lastError: String?,
        var cleanupPending: Boolean = false,
        var epoch: Long = 0L,
        /** H18-07: complete cancel closure (alias/idempotency/intent) is still pending. */
        var closurePending: Boolean = false,
    )

    /**
     * H16-02/H17-02: cancellation accepted but its durable fact is still being persisted. Queries
     * must observe a non-terminal in-progress state (never a cacheable terminal CANCELLED) until
     * the DB/journal write succeeds; on failure the fail-closed PendingCancelProtection takes
     * over. Overlapping operations for one instance are tracked by token so a shorter operation
     * can never remove protection still needed by another.
     */
    private data class CancellingToken(
        val token: Long,
        val source: String,
        val aliases: Set<String>,
    )

    private data class CancellingProtection(
        val internalId: String,
        val tokens: LinkedHashMap<Long, CancellingToken> = LinkedHashMap(),
    ) {
        val active: Boolean get() = tokens.isNotEmpty()
        val source: String
            get() = tokens.values.firstOrNull()?.source ?: "cancelled_before_start"
        val aliases: Set<String>
            get() = buildSet {
                tokens.values.forEach { addAll(it.aliases) }
                add(internalId)
            }
    }

    private data class CancelProtectionSnapshot(
        val fault: PendingCancelProtection?,
        val cancelling: CancellingProtection?,
    )

    private data class CancelPersistOutcome(
        val durable: Boolean,
        val dbMarkerPersisted: Boolean,
        val journalPersisted: Boolean,
        val error: Throwable?,
    )

    private val cancelProtectionLock = Any()
    private val pendingCancelProtections = LinkedHashMap<String, PendingCancelProtection>()
    /** H16-02/H17-02: active cancellation-persistence tokens keyed by canonical internal id. */
    private val cancellingProtections = LinkedHashMap<String, CancellingProtection>()
    private var cancellingTokenCounter = 0L
    /** H17-02 test hook: old two-read query boundary (must observe one atomic snapshot now). */
    @Volatile
    internal var beforeCancelProtectionSnapshotHook: ((String) -> Unit)? = null
    /** H17-03 test hook: runs after a terminal cancel state was published and before task save. */
    @Volatile
    internal var beforeAutomationCancelFinalizeHook: (() -> Unit)? = null
    /** H14-04: journal cleanup faults are queryable and retried instead of swallowed. */
    private val journalCleanupLock = Any()
    /** H16-03: taskId -> frozen generation the pending removal is allowed to touch. */
    private val pendingJournalRemovals = LinkedHashMap<String, Long>()
    @Volatile private var pendingJournalClear = false
    @Volatile private var cancelJournalCleanupError: String? = null
    /**
     * H14-01 residual: persisted journal markers whose task key is empty/blank cannot be mapped to
     * a task row. They are kept protected and exposed as a queryable diagnostic instead of being
     * silently skipped or deleted during startup recovery.
     */
    private val unassociatedJournalLock = Any()
    private val unassociatedCancelMarkers = LinkedHashMap<String, DurableCancelMarker>()
    /**
     * H17-05: damaged journal markers whose generation cannot be recovered and which have no
     * row/alias/idempotency facts. Kept protected + diagnosable instead of resurrecting or
     * deleting them as confirmed stale.
     */
    private val unknownEpochCancelMarkers = LinkedHashMap<String, DurableCancelMarker>()
    /**
     * H14-01 test seam: precise crash simulation at named pre-persist/commit windows. The hook is
     * invoked unguarded; throwing [SimulatedProcessCrash] aborts the operation without running the
     * normal exit settlement, matching a process crash at that exact point.
     */
    @Volatile internal var crashAtPointHook: ((String) -> Unit)? = null

    private fun testCrashPoint(point: String) {
        crashAtPointHook?.invoke(point)
    }

    @Volatile private var cancelRequested = false
    @Volatile private var cancelReason: String? = null
    @Volatile private var taskHandling: String = "ai"
    /** Test hook: runs right before admission binds the persistent idempotency occupancy. */
    @Volatile
    internal var beforeIdempotencyBindHook: (() -> Unit)? = null
    /**
     * H10-01 test hook: runs after the persisted workflow definition resolution and before any
     * pending start ticket registration / admission write.
     */
    @Volatile
    internal var beforePendingStartRegisterHook: (() -> Unit)? = null
    /**
     * M10-04 test hook: runs after the NEEDS_USER cancel snapshot is built and the instance lock
     * released, before the DB CANCELLED save (the UI dismissal interleaving window).
     */
    @Volatile
    internal var beforeNeedsUserCancelSaveHook: (() -> Unit)? = null
    /** H6-01 test hook: runs after admission persistence and before the final STARTING commit. */
    @Volatile
    internal var beforeStartCommitHook: (() -> Unit)? = null
    /** M5-02 test hook: runs after the drainer claims dispatch authority and before taking a head. */
    @Volatile
    internal var afterDrainClaimHook: (() -> Unit)? = null
    /** H7-02 test hook: runs after a deferred append was dequeued and before submitInternal. */
    @Volatile
    internal var afterDeferredDequeueHook: (() -> Unit)? = null
    /** H8-03 test hook: runs after a pending ticket is registered and before admission writes. */
    @Volatile
    internal var beforeAdmissionPersistHook: (() -> Unit)? = null
    /** H8-01 test hook: runs at the start of an abandoned-start exit, before rollback. */
    @Volatile
    internal var beforeAbandonStartRollbackHook: (() -> Unit)? = null
    /**
     * L8-01 residual test hook: runs after the preliminary terminal status read and before the
     * final status decision + notification publish (which re-read the status under dataWriteLock).
     */
    @Volatile
    internal var afterTerminalStatusReadHook: (() -> Unit)? = null
    /** M8-03 test hook: runs inside TaskEngine progress updates (before service notification). */
    @Volatile
    internal var beforeProgressUpdateHook: ((String) -> Unit)? = null
    /** H6-01 test hook: runs after takeNextForStart returned a head and before submitInternal. */
    @Volatile
    internal var afterQueueTakeHook: (() -> Unit)? = null
    /** H7-02/M5-03 test hook: runs after a deferred submit returned Busy and before requeue. */
    @Volatile
    internal var beforeDeferredBusyRequeueHook: (() -> Unit)? = null
    /** Test hook: runs after one drainer pass finished and released its claim flags. */
    @Volatile
    internal var afterDrainFinishedHook: (() -> Unit)? = null
    /** Test hook: runs after replaceWithNew validates A but before cancelExact(A). */
    @Volatile
    internal var beforeReplaceCancelHook: (() -> Unit)? = null
    /** H16-04 test hook: runs inside replaceWithNew's wait loop while the old task finishes. */
    @Volatile
    internal var insideReplaceWaitHook: (() -> Unit)? = null
    /** H16-01 test hook: runs right after atomic queue cancellation, before persistence decision. */
    @Volatile internal var afterQueueCancelHook: (() -> Unit)? = null
    /** H16-01 test hook: runs after drain start outcome and before completeStart(). */
    @Volatile internal var beforeCompleteStartHook: (() -> Unit)? = null
    /** H17-02/H17-03 test hooks: pause active cancel persistence / finalize publish windows. */
    @Volatile internal var beforeActiveCancelPersistLockHook: (() -> Unit)? = null
    @Volatile internal var beforeActiveCancelPersistHook: (() -> Unit)? = null
    @Volatile internal var beforeFinalizePublishHook: (() -> Unit)? = null
    /** M17-03 test hooks: pause right after cancel target/alias resolution. */
    @Volatile internal var afterCancelResolveAliasHook: (() -> Unit)? = null
    @Volatile internal var afterOmittedCancelTargetResolveHook: (() -> Unit)? = null
    /** H18-03 test hook: runs before the atomic cancel-token canonical/alias migration. */
    @Volatile internal var beforeCancelCanonicalMigrationHook: (() -> Unit)? = null
    /** H17-06/H17-07 test hooks: admission extra-guard boundary and append commit window. */
    @Volatile internal var beforeAdmissionExtraGuardHook: (() -> Unit)? = null
    @Volatile internal var insideAppendCommitHook: (() -> Unit)? = null
    /** H5-04 test hook: runs before an owned automation finalize updates the shared record. */
    internal var beforeAutomationFinalizeRecordHook: (() -> Unit)?
        get() = automationFinalizer.beforePrePublishedRecordCheckHook
        set(value) { automationFinalizer.beforePrePublishedRecordCheckHook = value }
    private var runJob: Job? = null
    private var runJobOwnerId: String? = null
    private var record: TaskRecord? = null

    /** N3-H01/M-09: persist alias/initial record/idempotency binding before side effects. */
    private val taskAdmission = TaskStartAdmission(
        saveTask = { rec ->
            // H14-01: runs under admissionWriteGuard (dataWriteLock held). Re-check the exact
            // STARTING cancel ticket and accepted-cancel protection in the SAME write barrier as
            // the first task INSERT: an accepted cancel must never leave an unprotected RUNNING row.
            testCrashPoint("before_first_task_save")
            val cancelSource = pendingCancelSourceLocked(rec.id)
            if (cancelSource != null && rec.status != TaskStatus.CANCELLED && !rec.status.isTerminal) {
                val pending = instanceBinding.withLock { findPendingStartLocked(rec.id) }
                val externalId = pending?.externalId?.takeIf { it.isNotBlank() && it != rec.id }
                // H19-05: an accepted cancel before the first INSERT must never write a RUNNING
                // row; persist the complete CANCELLED placeholder + alias instead, or fail closed.
                try {
                    ensureCancelledTaskFactLocked(
                        internalId = rec.id,
                        externalId = externalId,
                        source = cancelSource,
                        instruction = rec.instruction,
                    )
                } catch (t: Throwable) {
                    throw IllegalStateException("取消保护持久化失败，拒绝写入 RUNNING 任务行", t)
                }
                // H19-05: the accepted pre-INSERT cancel already owns this instance. Stop the
                // original admission before alias/idempotency/commit so it cannot re-bind the
                // idempotency owner or publish a RUNNING task after cancellation.
                throw IllegalStateException("accepted_cancel_before_start")
            } else {
                db.saveTask(rec)
            }
            testCrashPoint("after_first_task_save")
        },
        deleteTask = { taskId -> db.deleteTask(taskId) },
        saveAlias = { externalId, internalId, updatedAt ->
            synchronized(queueLock) { mcpQueue.persistAlias(externalId, internalId, updatedAt) }
        },
        deleteAlias = { externalId ->
            synchronized(queueLock) { mcpQueue.deleteAlias(externalId) }
        },
        bindIdempotency = { key, externalTaskId, internalId ->
            mcpIdempotencyStore?.bindInternalId(key, externalTaskId, internalId) ?: false
        },
        clearIdempotency = { key, externalTaskId, internalId ->
            mcpIdempotencyStore?.clearInternalId(key, externalTaskId, internalId)
        },
    )

    /** N-M01/N3-M01: immutable terminal-record finalizer for automation runs. */
    private val automationFinalizer = AutomationFinalizeCoordinator(
        binding = instanceBinding,
        attentionHold = attentionHold,
        currentState = { _current.value },
        updateCurrent = { state -> _current.value = state },
        updateRecord = { rec -> record = rec },
        snapshotVoiceLines = { synchronized(stepsLock) { voiceLines.toList() } },
        discardDeferredForInstance = { instanceId -> discardDeferredForInstance(instanceId) },
        saveTask = { rec ->
            // H18-01/H18-02: wait for an in-progress clear attempt to settle, then persist the
            // terminal row (or fail-closed cancel protection) only while its generation is current.
            persistAutomationTerminalRecord(rec)
            if (rec.status == TaskStatus.CANCELLED) {
                beforeAutomationCancelFinalizeHook?.let { runCatching { it() } }
                val token = synchronized(dataWriteLock) { automationCancelTokens.remove(rec.id) }
                if (token != null) endCancellingProtection(rec.id, token)
            }
        },
        requestDrain = { requestMcpQueueDrain() },
    )

    init {
        // Confirmation waits follow the task pause gate: paused time never expires the dialog.
        confirmationManager.attachPauseGate(pauseGate)
        // H17-04: persistent generation must load (or be confirmed absent after migration)
        // before any recovery or write path becomes available; failure stays retryable/fail-closed.
        attemptLoadDataEpoch()
        // H8-03: all WorkflowRunner DB writes (runs/run_steps/audit_logs) share this engine's
        // dataClearEpoch and dataWriteLock barrier so clear-all-data can never be bypassed.
        workflowRunner?.attachDataWriteBarrier(
            // H18-01: Runner's generation provider reflects frozen/unloaded state instead of the
            // stale pre-clear epoch value during a clear transaction. The clear owner thread
            // itself continues evaluating against the already-advanced generation.
            currentEpoch = {
                if (dataEpochLoaded && (!dataClearFrozen || Thread.currentThread() === dataClearOwnerThread)) {
                    dataClearEpoch
                } else {
                    Long.MIN_VALUE
                }
            },
            write = { epoch, block -> writeWorkflowEpoch(epoch, block) },
            awaitSettle = { awaitDataClearSettledInternal() },
            isFrozen = { clearFrozenForCaller() },
        )
        // M16-02: clear-all-data revokes the old-generation runner state BEFORE the epoch advances
        // so an old terminal take_over/pendingVerify run can never hold/block the new generation.
        workflowRunner?.let { runner ->
            addDataClearPreHook { runner.invalidateForDataClear() }
        }
        // H12-02/M10-02 residual: restore compensation protection FIRST. If the table read (or
        // the durable cancellation journal read) fails, startup recovery stays fail-closed and
        // retryable; no ordinary-recovery snapshot or interrupted FAILED update may run until
        // protection is loaded.
        attemptRestorePendingCompensations()
        // M10-02 residual: resume durable compensation BEFORE startup recovery can rewrite a
        // FINALIZE_CANCEL task row as FAILED (cancelTaskIfActive only accepts non-terminal rows).
        runCatching { retryPendingCompensations() }
        // M-09/N4-M01/M5-09: close tasks/runs persisted as running/queued by a previous process
        // with an explicit terminal interrupted fact while preserving the persistent idempotency
        // occupancy. Failure is recorded and retried before any MCP-visible status/query.
        attemptStartupRecovery()
        // M10-02: resume persisted admission/cancel compensation immediately after restart.
        runCatching { retryPendingCompensations() }
    }

    /** H10-02: register a component (e.g. WorkflowScheduler) to reset its local state on clear. */
    override fun addDataClearListener(listener: () -> Unit) {
        dataClearListeners += { listener(); true }
    }

    /** M12-01 residual: listener reports whether post-clear local cleanup completed. */
    fun addDataClearCleanupListener(listener: () -> Boolean) {
        dataClearListeners += listener
    }

    /** H12-03: freeze/revoke a pre-epoch participant after DB clear succeeded, before epoch++ */
    fun addDataClearPreHook(hook: () -> Unit) {
        preDataClearHooks += hook
    }

    /** H12-03: explicit queryable clear failure/unavailable state (DB transaction failure). */
    fun dataClearUnavailable(): String? = dataClearFailure?.let { t ->
        "清除本地数据失败：${t.message ?: t.javaClass.simpleName}"
    }

    /** M12-01/H14-04 residual: last post-clear listener/cleanup/journal failure, if any. */
    fun dataClearCleanupUnavailable(): String? {
        val listener = dataClearListenerError
        val journal = cancelJournalCleanupUnavailable()
        if (listener.isNullOrBlank()) return journal?.takeIf { it.isNotBlank() }
        if (journal.isNullOrBlank()) return listener
        return "$listener；$journal"
    }

    /**
     * H17-04: load the persistent generation. Only a confirmed missing metadata row (fresh or
     * migrated DB) yields 0; read/invalid-metadata failures throw and keep the engine fail-closed
     * until a later entry retries successfully.
     */
    private fun attemptLoadDataEpoch(): Boolean {
        if (dataEpochLoaded) return true
        synchronized(dataEpochLoadLock) {
            if (dataEpochLoaded) return true
            return try {
                val loaded = db.readPersistedDataEpoch() ?: 0L
                dataClearEpoch = loaded
                dataEpochLoadError = null
                dataEpochLoaded = true
                // M18-01: deferred startup cleanup (expired idempotency rows) runs only after the
                // persistent generation is confirmed and stays retryable on later entries.
                mcpIdempotencyStore?.retryStartupCleanup()
                true
            } catch (t: Throwable) {
                dataEpochLoadError = t
                false
            }
        }
    }

    private fun dataEpochUnavailableMessage(): String =
        "数据代次加载失败：${dataEpochLoadError?.message ?: dataEpochLoadError?.javaClass?.simpleName ?: "未知错误"}"

    override fun currentDataEpoch(): Long {
        if (!dataEpochLoaded) attemptLoadDataEpoch()
        return dataClearEpoch
    }

    override fun loadedDataEpoch(): Long? {
        if (!attemptLoadDataEpoch()) return null
        return dataClearEpoch
    }

    override fun dataEpochUnavailable(): String? {
        if (attemptLoadDataEpoch()) return null
        return dataEpochUnavailableMessage()
    }

    override fun awaitDataClearSettled(): Boolean = awaitDataClearSettledInternal()

    override fun isDataClearFrozen(): Boolean = dataClearFrozen

    /** H18-02: existing-task close paths do not wait on a freeze owned by the current thread. */
    private fun clearFrozenForCaller(): Boolean =
        dataClearFrozen && Thread.currentThread() !== dataClearOwnerThread

    private fun awaitDataClearSettledInternal(): Boolean {
        if (!dataClearFrozen) return true
        if (Thread.currentThread() === dataClearOwnerThread) return true
        synchronized(dataClearStateLock) {
            while (dataClearFrozen) {
                try {
                    (dataClearStateLock as Object).wait(25L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return true
    }

    private fun beginDataClearFreeze() {
        synchronized(dataClearStateLock) {
            dataClearFrozen = true
            dataClearOwnerThread = Thread.currentThread()
        }
    }

    private fun endDataClearFreeze() {
        synchronized(dataClearStateLock) {
            dataClearFrozen = false
            dataClearOwnerThread = null
            (dataClearStateLock as Object).notifyAll()
        }
    }

    override fun <T> withDataEpoch(epoch: Long, block: () -> T): T? {
        if (!attemptLoadDataEpoch()) return null
        return synchronized(dataWriteLock) {
            if (!dataEpochLoaded || epoch != dataClearEpoch) null else block()
        }
    }

    /**
     * H19-03: three-way write outcome. RETRY means a clear freeze is pending (clear may still
     * fail); UNAVAILABLE means the persistent epoch could not be loaded; STALE is returned only
     * after a confirmed clear advanced the generation.
     */
    override fun writeWorkflowEpoch(epoch: Long, block: () -> Unit): EpochWriteOutcome {
        if (!attemptLoadDataEpoch()) return EpochWriteOutcome.UNAVAILABLE
        synchronized(dataWriteLock) {
            if (clearFrozenForCaller()) return EpochWriteOutcome.RETRY
            if (!dataEpochLoaded) return EpochWriteOutcome.UNAVAILABLE
            if (epoch != dataClearEpoch) return EpochWriteOutcome.STALE
            block()
            return EpochWriteOutcome.WRITTEN
        }
    }

    override fun <T> withCurrentDataEpoch(block: (Long) -> T): T? {
        if (!attemptLoadDataEpoch()) return null
        return synchronized(dataWriteLock) {
            if (!dataEpochLoaded) null else block(dataClearEpoch)
        }
    }

    override fun awaitDataClearCleanup(): Boolean {
        if (!dataClearCleanupPending) return true
        synchronized(dataClearCleanupLock) {
            while (dataClearCleanupPending) {
                try {
                    (dataClearCleanupLock as Object).wait()
                } catch (_: InterruptedException) {
                    // M14-04: interrupted wait must restore the flag and fail closed.
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return true
    }

    /**
     * M14-04: atomic admission for scheduler read/write: returns the current epoch only while no
     * post-clear local cleanup is pending. Waits outside dataWriteLock; interrupted waits fail closed.
     */
    override fun stableDataEpoch(): Long? {
        if (!attemptLoadDataEpoch()) return null
        while (true) {
            synchronized(dataWriteLock) {
                if (!dataEpochLoaded) return null
                if (!dataClearCleanupPending) return dataClearEpoch
            }
            if (!awaitDataClearCleanup()) return null
        }
    }

    private fun attemptStartupRecovery(): Boolean {
        if (startupRecoveryDone) return true
        synchronized(startupRecoveryLock) {
            if (startupRecoveryDone) return true
            if (!attemptLoadDataEpoch()) {
                startupRecoveryError = IllegalStateException(dataEpochUnavailableMessage())
                return false
            }
            // H12-02: compensation protection must load successfully before freezing the
            // ordinary recovery snapshot or updating any RUNNING row to FAILED(interrupted).
            if (!attemptRestorePendingCompensations()) {
                startupRecoveryError = compensationRestoreError
                    ?: IllegalStateException("补偿恢复不可用")
                return false
            }
            // M14-02: retry accepted-cancel persistence under the write barrier BEFORE deciding
            // whether ordinary recovery must stay fail-closed. This also unblocks MCP status/stop
            // entries that only retried after recovery became available.
            runCatching { retryPendingCompensations() }
            // H12-03: while an accepted cancellation has no durable marker/journal yet, ordinary
            // recovery must stay fail-closed instead of rewriting its RUNNING row as interrupted.
            if (hasUnpersistedCancelProtection()) {
                startupRecoveryError = IllegalStateException("取消保护尚未持久化，启动恢复暂不可用")
                return false
            }
            return try {
                if (!startupRecoverySnapshotCaptured) {
                    // M6-01 residual: a late retry must still exclude instances created by THIS
                    // process while the first snapshot was unavailable, while old-process rows
                    // are recovered normally.
                    startupRecoveryTaskIds = recoveryTaskIdsExcludingPendingFinalizeCancels()
                    startupRecoveryRunIds = db.listRecoveryRunIds()
                        .filterNot { executionGate.isProcessRun(it) }
                    startupRecoverySnapshotCaptured = true
                }
                val recoveryNow = System.currentTimeMillis()
                db.recoverInterruptedTasks(
                    now = recoveryNow,
                    taskIds = startupRecoveryTaskIds ?: emptyList(),
                    runIds = startupRecoveryRunIds ?: emptyList(),
                )
                // M18-01: live-session recovery is part of the epoch-confirmed retryable startup
                // phase instead of an unconditional container write before epoch load.
                db.recoverInterruptedLiveSessions(
                    now = recoveryNow,
                    excludeIds = LiveSessionTracker.processCreatedSessionIds(),
                )
                startupRecoveryDone = true
                startupRecoveryError = null
                true
            } catch (t: Throwable) {
                startupRecoveryError = t
                false
            }
        }
    }

    /**
     * M5-09: retries startup recovery if needed; returns an explicit unavailable reason while the
     * persisted RUNNING/QUEUED orphans could not be closed (callers must not treat them as live).
     */
    fun startupRecoveryUnavailable(): String? {
        if (attemptStartupRecovery()) return null
        // M14-02: recovery may be blocked on unpersisted cancel protection; retry it under the
        // write barrier before reporting unavailable so storage recovery can close CANCELLED.
        retryPendingCompensations()
        if (attemptStartupRecovery()) return null
        retryPendingCancelJournalCleanupIfNeeded()
        if (attemptStartupRecovery()) return null
        return startupRecoveryError?.message?.take(120) ?: "未知错误"
    }

    /** N3-M02: per-instance cancellation freezes Job + confirmation instance at validation time. */
    private val taskCancellation = TaskCancellationController(
        binding = instanceBinding,
        confirmationManager = confirmationManager,
        currentState = { _current.value },
        markCancelling = { current, source ->
            cancelRequested = true
            cancelReason = source
            // Cancellation wakes a paused task so the gate owner exits before any next step.
            pauseGate.wake()
            _current.value = current.copy(progress = "正在终止…", cancelReason = source)
        },
        cancelJob = { job -> job?.cancel() },
        cancelWorkflow = { expectedId, source ->
            workflowRunner?.cancel(source, expectedRunId = expectedId)
        },
        onServiceUpdate = { expectedId, source ->
            TaskForegroundService.update(
                context,
                "DroidCue · 正在终止",
                cancelReasonLabel(source),
                ownerId = expectedId,
            )
        },
    )

    /** H8-03: serializes a write with clear-all-data and rejects stale generations. */
    private fun admissionWriteGuard(
        epoch: Long,
        extraGuard: (() -> String?)? = null,
        rejectFrozen: Boolean = true,
    ): AdmissionWriteGuard = object : AdmissionWriteGuard {
        override fun runWrite(block: () -> Unit) {
            synchronized(dataWriteLock) {
                if (!dataEpochLoaded) throw DataClearInProgressException("data_epoch_unavailable")
                if (epoch != dataClearEpoch) throw DataGenerationClearedException()
                if (dataClearFrozen && rejectFrozen) {
                    // H19-03: freeze is provisional (the clear transaction may fail and keep this
                    // epoch); callers must preserve/retry the work item instead of dropping it.
                    throw DataClearInProgressException("data_clear_in_progress")
                }
                if (extraGuard != null) beforeAdmissionExtraGuardHook?.let { runCatching { it() } }
                val reason = extraGuard?.invoke()
                if (reason != null) throw LiveInstructionRevokedException(reason)
                block()
            }
        }
    }

    /** H8-03: runs [block] under the write barrier only when [epoch] is still current. */
    private fun withEpochWrite(epoch: Long?, block: () -> Unit): Boolean {
        if (epoch == null) return false
        if (!attemptLoadDataEpoch()) return false
        synchronized(dataWriteLock) {
            if (!dataEpochLoaded || dataClearFrozen || epoch != dataClearEpoch) return false
            block()
            return true
        }
    }

    private fun PendingCompensation.toRecord(): TaskCompensationRecord =
        TaskCompensationRecord(
            internalId = internalId,
            externalId = externalId,
            queueId = queueId,
            instruction = instruction,
            receipt = receipt?.let { r ->
                TaskCompensationReceipt(
                    recordId = r.recordId,
                    externalId = r.externalId,
                    internalId = r.internalId,
                    idempotencyKey = r.idempotencyKey,
                    aliasWritten = r.aliasWritten,
                    taskSaved = r.taskSaved,
                    idempotencyBound = r.idempotencyBound,
                )
            },
            touchIdempotency = touchIdempotency,
            mode = mode.name,
            cancelSource = cancelSource,
            lastError = lastError,
        )

    private fun TaskCompensationRecord.toPendingCompensation(epoch: Long): PendingCompensation =
        PendingCompensation(
            internalId = internalId,
            externalId = externalId,
            queueId = queueId,
            instruction = instruction,
            receipt = receipt?.let { r ->
                TaskStartAdmission.Receipt(
                    recordId = r.recordId,
                    externalId = r.externalId,
                    internalId = r.internalId,
                    idempotencyKey = r.idempotencyKey,
                    aliasWritten = r.aliasWritten,
                    taskSaved = r.taskSaved,
                    idempotencyBound = r.idempotencyBound,
                )
            },
            touchIdempotency = touchIdempotency,
            mode = runCatching { CompensationMode.valueOf(mode) }.getOrDefault(CompensationMode.ROLLBACK_PRE_START),
            epoch = epoch,
            cancelSource = cancelSource,
            lastError = lastError,
        )

    /**
     * H12-02: retryable compensation restoration. Loads durable intents AND durable cancellation
     * markers (RUNNING/QUEUED/NEEDS_USER rows with cancel_reason when the intent write failed
     * before a crash), reconstructing protection from task/alias/idempotency tables when needed.
     * Any DB read failure keeps the startup-recovery phase fail-closed and retryable.
     */
    private fun attemptRestorePendingCompensations(): Boolean {
        if (compensationRestoreDone) return true
        synchronized(compensationRestoreLock) {
            if (compensationRestoreDone) return true
            if (!attemptLoadDataEpoch()) {
                compensationRestoreError = IllegalStateException(dataEpochUnavailableMessage())
                return false
            }
            return try {
                val loadEpoch = dataClearEpoch
                val records = db.loadTaskCompensations()
                val cancelRequested = db.listCancelRequestedRecoveryTasks()
                // H12-03: durable cancellation journal is read in the same fail-closed phase.
                val journalMarkers = cancelMarkerJournal.snapshot()
                synchronized(dataWriteLock) {
                    if (loadEpoch != dataClearEpoch) {
                        throw IllegalStateException("数据代次已清除，稍后重试补偿恢复")
                    }
                    val reconstructed = LinkedHashMap<String, PendingCompensation>()
                    records.forEach { record ->
                        val entry = if (record.payloadCorrupt) {
                            reconstructCorruptCompensationLocked(record)
                        } else {
                            record.toPendingCompensation(dataClearEpoch)
                        }
                        if (entry != null) reconstructed[entry.internalId] = entry
                    }
                    cancelRequested.forEach { (id, source) ->
                        val existing = reconstructed[id]
                        if (existing == null) {
                            reconstructCancelRequestedTaskLocked(id, source)?.let {
                                reconstructed[id] = it
                            }
                        } else if (existing.mode != CompensationMode.FINALIZE_CANCEL) {
                            // H14-01 residual: an accepted cancel fact wins over an older rollback
                            // intent for the same task instance so cancellation is never discarded.
                            reconstructCancelRequestedTaskLocked(id, source)?.let { upgraded ->
                                reconstructed[id] = mergeFinalizeCancelLocked(existing, upgraded)
                            }
                        }
                    }
                    journalMarkers.forEach { rawMarker ->
                        var marker = rawMarker
                        if (!marker.epochUnknown && marker.dataEpoch < dataClearEpoch) {
                            // H16-03: marker belongs to an already-cleared generation. It must
                            // never resurrect a cleared task row/alias/idempotency record; remove
                            // only this exact stale entry (checked, generation-guarded).
                            journalRemoveChecked(marker.taskId, marker.dataEpoch)
                            return@forEach
                        }
                        if (marker.taskId.isBlank()) {
                            // H14-01/H14-04: never skip/delete blank-key markers. Keep the entry
                            // protected in the journal and report it as a queryable diagnostic.
                            rememberUnassociatedCancelMarker(marker)
                            return@forEach
                        }
                        if (marker.epochUnknown) {
                            // H17-05: never delete an unknown-epoch marker as clearly stale.
                            // Inspect authoritative task facts: if any exist, repair the epoch and
                            // protect/recover them; otherwise keep it isolated as a diagnostic.
                            val id = marker.taskId
                            val row = db.getTask(id)
                            val aliasExternal = db.getMcpTaskExternalId(id)
                            val markerExternal = marker.externalId
                                ?.takeIf { it.isNotBlank() && it != id }
                            val idem = db.loadMcpIdempotencyRecords().firstOrNull {
                                it.internalId == id ||
                                    (it.internalId == null &&
                                        (it.taskId == id ||
                                            (markerExternal != null && it.taskId == markerExternal)))
                            }
                            if (row == null && aliasExternal == null && idem == null) {
                                rememberUnknownEpochCancelMarker(marker)
                                return@forEach
                            }
                            val repaired = marker.copy(
                                dataEpoch = dataClearEpoch,
                                epochUnknown = false,
                            )
                            runCatching { cancelMarkerJournal.put(repaired) }
                            marker = repaired
                        }
                        val existing = reconstructed[marker.taskId]
                        if (existing == null) {
                            val entry = reconstructJournalCancelLocked(marker)
                            if (entry != null) {
                                reconstructed[entry.internalId] = entry
                            } else {
                                // Only a confirmed terminal non-cancel row yields null; cleanup is
                                // checked/retryable and never swallowed.
                                journalRemoveChecked(
                                    marker.taskId,
                                    if (marker.epochUnknown) -1L else marker.dataEpoch,
                                )
                            }
                        } else if (existing.mode != CompensationMode.FINALIZE_CANCEL) {
                            // Keep the accepted cancellation even when another compensation intent
                            // was already loaded for the same instance.
                            reconstructJournalCancelLocked(marker)?.let { upgraded ->
                                reconstructed[marker.taskId] = mergeFinalizeCancelLocked(existing, upgraded)
                            }
                        } else if (marker.payloadDamaged || marker.sourceDamaged) {
                            // Damaged marker still protects a reconstructed entry; explicit marker.
                            reconstructed[marker.taskId] = existing.copy(
                                lastError = existing.lastError
                                    ?: "取消保护日志损坏，已从任务记录恢复取消保护",
                            )
                        }
                    }
                    instanceBinding.withLock {
                        reconstructed.values.forEach(::installPendingCompensationLocked)
                    }
                }
                compensationRestoreDone = true
                compensationRestoreError = null
                true
            } catch (t: Throwable) {
                compensationRestoreError = t
                false
            }
        }
    }

    /**
     * H12-02: a corrupt compensation payload must still protect its task row. Rebuild minimal
     * facts from the authoritative task row / alias / idempotency occupancy; persist the repaired
     * intent before any cleanup retry.
     */
    private fun reconstructCorruptCompensationLocked(record: TaskCompensationRecord): PendingCompensation? {
        val id = record.internalId.takeIf { it.isNotBlank() } ?: return null
        val row = db.getTask(id)
        val aliasExternal = db.getMcpTaskExternalId(id)
        val idem = db.loadMcpIdempotencyRecords().firstOrNull { it.internalId == id }
        val externalId = aliasExternal ?: idem?.taskId
        if (row != null && (!row.status.isTerminal || row.status == TaskStatus.CANCELLED)) {
            val source = row.cancelReason?.takeIf { it.isNotBlank() } ?: "cancelled_before_start"
            return PendingCompensation(
                internalId = id,
                externalId = externalId,
                queueId = null,
                instruction = row.instruction.ifBlank { record.instruction },
                receipt = TaskStartAdmission.Receipt(
                    recordId = id,
                    externalId = externalId,
                    internalId = id,
                    idempotencyKey = idem?.key,
                    aliasWritten = aliasExternal != null,
                    taskSaved = true,
                    idempotencyBound = idem != null && idem.internalId == id,
                ),
                touchIdempotency = true,
                mode = CompensationMode.FINALIZE_CANCEL,
                epoch = dataClearEpoch,
                cancelSource = source,
                lastError = "补偿载荷损坏，已根据任务行重建取消保护",
            )
        }
        if (row != null) {
            // Terminal non-cancel row: keep it untouched; only clear the corrupt intent row.
            return PendingCompensation(
                internalId = id,
                externalId = externalId,
                queueId = null,
                instruction = row.instruction.ifBlank { record.instruction },
                receipt = null,
                touchIdempotency = false,
                mode = CompensationMode.ROLLBACK_PRE_START,
                epoch = dataClearEpoch,
                cancelSource = null,
                lastError = "补偿载荷损坏，任务行已处于终态，保留任务行",
            )
        }
        val receipt = if (externalId != null) {
            TaskStartAdmission.Receipt(
                recordId = id,
                externalId = externalId,
                internalId = id,
                idempotencyKey = idem?.key,
                aliasWritten = aliasExternal != null,
                taskSaved = false,
                idempotencyBound = idem != null && idem.internalId == id,
            )
        } else {
            null
        }
        return PendingCompensation(
            internalId = id,
            externalId = externalId,
            queueId = null,
            instruction = record.instruction,
            receipt = receipt,
            touchIdempotency = true,
            mode = CompensationMode.ROLLBACK_PRE_START,
            epoch = dataClearEpoch,
            cancelSource = null,
            lastError = "补偿载荷损坏，已按残留别名/幂等记录重建回滚",
        )
    }

    private fun reconstructCancelRequestedTaskLocked(
        id: String,
        source: String,
    ): PendingCompensation? {
        if (id.isBlank()) return null
        val row = db.getTask(id) ?: return null
        if (row.status.isTerminal && row.status != TaskStatus.CANCELLED) return null
        val aliasExternal = db.getMcpTaskExternalId(id)
        val idem = db.loadMcpIdempotencyRecords().firstOrNull { it.internalId == id }
        val externalId = aliasExternal ?: idem?.taskId
        return PendingCompensation(
            internalId = id,
            externalId = externalId,
            queueId = null,
            instruction = row.instruction,
            receipt = TaskStartAdmission.Receipt(
                recordId = id,
                externalId = externalId,
                internalId = id,
                idempotencyKey = idem?.key,
                aliasWritten = aliasExternal != null,
                taskSaved = true,
                idempotencyBound = idem != null && idem.internalId == id,
            ),
            touchIdempotency = true,
            mode = CompensationMode.FINALIZE_CANCEL,
            epoch = dataClearEpoch,
            cancelSource = source.ifBlank { "cancelled_before_start" },
            lastError = null,
        )
    }

    /**
     * H14-01 residual: merge a cancellation marker/cancel_reason upgrade into an existing
     * non-cancel compensation entry without losing its receipt/instruction/queue identity.
     */
    private fun mergeFinalizeCancelLocked(
        existing: PendingCompensation,
        upgraded: PendingCompensation,
    ): PendingCompensation {
        val mergedReceipt = upgraded.receipt?.let { r ->
            r.copy(
                externalId = r.externalId ?: existing.externalId,
                idempotencyKey = r.idempotencyKey ?: existing.receipt?.idempotencyKey,
                aliasWritten = r.aliasWritten || existing.receipt?.aliasWritten == true,
                idempotencyBound = r.idempotencyBound || existing.receipt?.idempotencyBound == true,
            )
        }
        val lastError = listOfNotNull(
            upgraded.lastError?.takeIf { it.isNotBlank() },
            existing.lastError?.takeIf { it.isNotBlank() },
        ).distinct().joinToString("；").ifBlank { null }
        return upgraded.copy(
            externalId = upgraded.externalId ?: existing.externalId,
            queueId = existing.queueId,
            instruction = upgraded.instruction.ifBlank { existing.instruction },
            receipt = mergedReceipt,
            lastError = lastError,
        )
    }

    /**
     * H12-03/H14-01 residual: restore cancellation protection from the durable journal even when
     * the task row lacks cancel_reason and the compensation intent table write failed before the
     * crash. Orphan markers (no row/alias/idempotency record) are rebuilt from the marker itself
     * into a CANCELLED placeholder/alias instead of being deleted as stale; only a confirmed
     * terminal non-cancel row is treated as already closed.
     */
    private fun reconstructJournalCancelLocked(marker: DurableCancelMarker): PendingCompensation? {
        val id = marker.taskId.takeIf { it.isNotBlank() } ?: return null
        val row = db.getTask(id)
        val aliasExternal = db.getMcpTaskExternalId(id)
        val markerExternal = marker.externalId?.takeIf { it.isNotBlank() && it != id }
        val idem = db.loadMcpIdempotencyRecords().firstOrNull {
            it.internalId == id ||
                (it.internalId == null && (it.taskId == id || (markerExternal != null && it.taskId == markerExternal)))
        }
        if (row != null && row.status.isTerminal && row.status != TaskStatus.CANCELLED) return null
        val orphan = row == null && aliasExternal == null && idem == null
        val externalId = markerExternal ?: aliasExternal ?: idem?.taskId
        // H14-04: damaged payloads are fail-closed: prefer the authoritative task-row cancel_reason
        // before falling back to the journal's recovered/reliable source.
        val rowSource = row?.cancelReason?.takeIf { it.isNotBlank() }
        val markerSource = marker.source.takeIf { it.isNotBlank() && !marker.sourceDamaged }
        val source = if (marker.sourceDamaged) {
            rowSource ?: marker.source.takeIf { it.isNotBlank() } ?: "cancelled_before_start"
        } else {
            rowSource ?: markerSource ?: "cancelled_before_start"
        }
        val damaged = marker.payloadDamaged || marker.sourceDamaged
        return PendingCompensation(
            internalId = id,
            externalId = externalId,
            queueId = null,
            // H14-04: recovery never depends on the stripped journal instruction field.
            instruction = row?.instruction?.takeIf { it.isNotBlank() } ?: "",
            receipt = TaskStartAdmission.Receipt(
                recordId = id,
                externalId = externalId,
                internalId = id,
                idempotencyKey = idem?.key,
                aliasWritten = aliasExternal != null,
                taskSaved = row != null,
                idempotencyBound = idem != null && idem.internalId == id,
            ),
            touchIdempotency = true,
            mode = CompensationMode.FINALIZE_CANCEL,
            epoch = dataClearEpoch,
            cancelSource = source,
            lastError = when {
                damaged -> {
                    val rawSource = rowSource ?: markerSource
                    if (rawSource == null) "取消保护日志损坏，取消来源未知，已保持取消保护"
                    else "取消保护日志损坏，已从任务记录恢复取消来源"
                }
                orphan -> "取消保护日志为孤儿条目，已按日志重建取消占位"
                else -> null
            },
        )
    }

    /**
     * M10-02 residual: FINALIZE_CANCEL intents must not be terminalized as FAILED("interrupted") by
     * startup recovery before compensation can cancel the still-RUNNING/QUEUED/NEEDS_USER row.
     */
    private fun recoveryTaskIdsExcludingPendingFinalizeCancels(): List<String> {
        val pendingFinalizeCancels = instanceBinding.withLock {
            pendingCompensations.values
                .filter { it.mode == CompensationMode.FINALIZE_CANCEL }
                .mapTo(HashSet()) { it.internalId }
        }
        // H12-03: never let ordinary recovery rewrite a task with an unconfirmed/confirmed
        // accepted-cancel protection as FAILED(interrupted).
        val protectedIds = synchronized(cancelProtectionLock) { pendingCancelProtections.keys.toSet() }
        return db.listRecoveryTaskIds().filterNot {
            executionGate.isProcessTask(it) || it in pendingFinalizeCancels || it in protectedIds
        }
    }

    private fun rememberInstanceEpochLocked(id: String, epoch: Long) {
        instanceEpochs[id] = epoch
        while (instanceEpochs.size > 256) {
            val iterator = instanceEpochs.keys.iterator()
            if (!iterator.hasNext()) break
            iterator.remove()
        }
    }

    private fun rememberGenerationLocked(id: String, generation: Long) {
        seenRunGenerations[id] = generation
        while (seenRunGenerations.size > 128) {
            val iterator = seenRunGenerations.keys.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    /** H5-03/H6-01/H6-02 helpers; all MUST be called under [instanceBinding.withLock]. */
    private fun beginPendingStartLocked(
        internalId: String,
        externalId: String?,
        queueId: String?,
        instruction: String = "",
        epoch: Long = dataClearEpoch,
    ): Long {
        val token = ++pendingStartCounter
        pendingStarts[internalId] = PendingStart(
            internalId = internalId,
            externalId = externalId?.takeIf { it.isNotBlank() },
            queueId = queueId?.takeIf { it.isNotBlank() },
            token = token,
            instruction = instruction,
            epoch = epoch,
        )
        rememberInstanceEpochLocked(internalId, epoch)
        pendingStartAliases[internalId] = internalId
        externalId?.takeIf { it.isNotBlank() }?.let { pendingStartAliases[it] = internalId }
        queueId?.takeIf { it.isNotBlank() }?.let { pendingStartAliases[it] = internalId }
        return token
    }

    private fun findPendingStartLocked(id: String?): PendingStart? {
        val key = id?.takeIf { it.isNotBlank() } ?: return null
        val internal = pendingStartAliases[key] ?: key
        return pendingStarts[internal]
    }

    private fun commitPendingStartLocked(id: String, token: Long): Boolean {
        val pending = pendingStarts[id] ?: return false
        // H18-01: frozen/unloaded state participates in the final STARTING commit.
        if (!dataEpochLoaded || dataClearFrozen) return false
        if (pending.token != token || pending.cancelled || pending.epoch != dataClearEpoch ||
            revokedPendingStarts.containsKey(id)
        ) return false
        pending.committed = true
        return true
    }

    /**
     * H18-01/H18-02: automation terminal persistence waits for an in-progress clear transaction
     * to settle before deciding against the final generation. Clear failure keeps the epoch and
     * the row/cancel protection is persisted; clear success discards old-generation writes.
     */
    private fun persistAutomationTerminalRecord(rec: TaskRecord) {
        while (true) {
            if (!awaitDataClearSettledInternal()) return
            afterSettleBeforeWriteLockHook?.let { runCatching { it() } }
            var retry = false
            synchronized(dataWriteLock) {
                if (clearFrozenForCaller()) {
                    retry = true
                    return@synchronized
                }
                val epoch = instanceBinding.withLock { instanceEpochs[rec.id] }
                if (epoch == null || !dataEpochLoaded || epoch != dataClearEpoch) {
                    return@synchronized
                }
                val saved = runCatching { db.saveTaskUnlessCancelled(rec) }.getOrDefault(false)
                if (rec.status == TaskStatus.CANCELLED) {
                    if (saved) {
                        ensureCancelProtectionCleared(
                            internalId = rec.id,
                            source = rec.cancelReason ?: "cancelled_by_user",
                            externalId = safeReverseAlias(rec.id),
                            instruction = rec.instruction,
                            taskSaved = true,
                            allowTerminalCancel = true,
                            memoryTerminal = true,
                            expectedEpoch = epoch,
                        )
                    } else {
                        registerTerminalCancelProtectionLocked(
                            internalId = rec.id,
                            source = rec.cancelReason ?: "cancelled_by_user",
                            externalId = safeReverseAlias(rec.id),
                            instruction = rec.instruction,
                        )
                    }
                }
            }
            if (!retry) return
        }
    }

    /**
     * H14-01: exact accepted-cancel source for an instance, checked inside the write barrier
     * before the first task-row INSERT. Covers pending STARTING tickets, revocation records,
     * finalize-cancel compensations and durable cancel-protection entries.
     */
    private fun pendingCancelSourceLocked(internalId: String): String? {
        val fromTicket = instanceBinding.withLock {
            val pending = pendingStarts[internalId] ?: findPendingStartLocked(internalId)
            val source = pending?.takeIf { it.cancelled || it.compensationPending }?.cancelSource
            source ?: revokedPendingStarts[internalId]
        }
        if (!fromTicket.isNullOrBlank()) return fromTicket
        val fromCompensation = instanceBinding.withLock { pendingCompensations[internalId] }
        if (fromCompensation?.mode == CompensationMode.FINALIZE_CANCEL) {
            return fromCompensation.cancelSource?.takeIf { it.isNotBlank() } ?: "cancelled_before_start"
        }
        return synchronized(cancelProtectionLock) {
            pendingCancelProtections[internalId]?.source?.takeIf { it.isNotBlank() }
        }
    }

    private fun isDiscardRevocationSource(source: String?): Boolean =
        source == "data_cleared" || source == "deferred_revoked" || source == "queue_revoked" ||
            source == "replaced" || source == "deferred_owner_revoked" ||
            source == "live_session_revoked" || source == "live_task_changed"

    private data class StartTicketExit(
        val cancelled: Boolean,
        val source: String?,
        val discardHistory: Boolean,
    )

    /**
     * H7-01/H7-02/H8-01: classify a start exit without removing the pending ticket. The ticket
     * stays visible (status/cancel) until the destructive rollback or cancel-preserving commit
     * completes under the data write barrier; cancellation arriving in that window must win.
     */
    private fun preparePendingStartExitLocked(
        id: String,
        token: Long? = null,
        guardReason: String? = null,
        alreadyBound: Boolean = false,
        forceCancelled: Boolean = false,
    ): StartTicketExit {
        val pending = pendingStarts[id]
        val revokedSource = revokedPendingStarts.remove(id)
        if (pending != null) {
            val tokenMismatch = token != null && pending.token != token
            val epochStale = pending.epoch != dataClearEpoch
            pending.exiting = true
            if (epochStale) {
                pending.cancelled = true
                if (pending.cancelSource == null) pending.cancelSource = "data_cleared"
                return StartTicketExit(true, "data_cleared", true)
            }
            val cancelled = pending.cancelled || tokenMismatch || forceCancelled
            val source = pending.cancelSource ?: revokedSource ?: guardReason
            pending.exiting = true
            if (cancelled) {
                val finalSource = source ?: "cancelled_before_start"
                pending.cancelled = true
                if (pending.cancelSource == null) pending.cancelSource = finalSource
                return StartTicketExit(true, finalSource, isDiscardRevocationSource(finalSource))
            }
            if (guardReason != null) {
                pending.cancelled = true
                if (pending.cancelSource == null) pending.cancelSource = guardReason
                return StartTicketExit(true, guardReason, isDiscardRevocationSource(guardReason))
            }
            if (alreadyBound) return StartTicketExit(false, null, false)
            return StartTicketExit(false, null, false)
        }
        val source = revokedSource ?: guardReason
        if (source != null) {
            return StartTicketExit(true, source, isDiscardRevocationSource(source))
        }
        if (alreadyBound) return StartTicketExit(false, null, false)
        return StartTicketExit(true, "cancelled_before_start", false)
    }

    /**
     * H8-01: re-evaluate a prepared exit under the write barrier; a cancellation accepted while
     * the starter was exiting (Busy/Error) must replace the frozen non-cancelled decision.
     */
    private fun refreshPendingStartExitLocked(
        id: String,
        prepared: StartTicketExit,
    ): StartTicketExit {
        val pending = pendingStarts[id]
        val revokedSource = revokedPendingStarts.remove(id)
        if (pending != null) {
            val epochStale = pending.epoch != dataClearEpoch
            if (epochStale) {
                pending.cancelled = true
                if (pending.cancelSource == null) pending.cancelSource = "data_cleared"
                return StartTicketExit(true, "data_cleared", true)
            }
            val cancelled = prepared.cancelled || pending.cancelled
            if (!cancelled) return prepared
            val source = pending.cancelSource ?: revokedSource ?: prepared.source
                ?: "cancelled_before_start"
            pending.cancelled = true
            if (pending.cancelSource == null) pending.cancelSource = source
            return StartTicketExit(
                cancelled = true,
                source = source,
                discardHistory = prepared.discardHistory || isDiscardRevocationSource(source),
            )
        }
        if (revokedSource != null) {
            return StartTicketExit(true, revokedSource, isDiscardRevocationSource(revokedSource))
        }
        if (prepared.cancelled && isDiscardRevocationSource(prepared.source)) {
            return prepared
        }
        return prepared
    }

    /** H8-01 residual: registers a visible failed ticket for idempotent compensation cleanup. */
    /**
     * H12-03: terminal cancellation save failed; keep a retryable protection entry so a later
     * retry closes the DB row to CANCELLED or a crash still recovers through the journal/marker.
     * Caller MUST hold [dataWriteLock].
     */
    private fun registerTerminalCancelProtectionLocked(
        internalId: String,
        source: String,
        externalId: String? = null,
        instruction: String = "",
    ) {
        val resolvedExternal = externalId ?: safeReverseAlias(internalId)
        val outcome = persistCancelProtectionLocked(
            internalId = internalId,
            source = source,
            externalId = resolvedExternal,
            instruction = instruction,
            taskSaved = true,
            allowTerminalCancel = true,
            memoryTerminal = true,
        )
        if (outcome.dbMarkerPersisted) {
            rememberCancelProtection(
                internalId = internalId,
                source = source,
                externalId = resolvedExternal,
                instruction = instruction,
                taskSaved = true,
                allowTerminalCancel = true,
                memoryTerminal = true,
                dbMarkerPersisted = true,
                journalPersisted = false,
                lastError = "任务终态尚未写入数据库",
            )
        }
    }

    private fun registerPendingCompensationLocked(compensation: PendingCompensation): Throwable? {
        val persistError = persistCompensationIntentLocked(compensation)
        if (persistError != null) {
            var message = listOfNotNull(
                compensation.lastError?.takeIf { it.isNotBlank() },
                compensationIntentErrorMessage(persistError),
            ).joinToString("；")
            if (compensation.mode == CompensationMode.FINALIZE_CANCEL) {
                val err = retainCancelProtectionForFailedCompensationLocked(compensation)
                err?.let { detail ->
                    message = listOfNotNull(
                        message.takeIf { it.isNotBlank() },
                        detail,
                    ).joinToString("；")
                }
            }
            compensation.lastError = message
        }
        installPendingCompensationLocked(compensation)
        return persistError
    }

    /**
     * H12-02/H12-03: persist the accepted cancellation fact to at least one durable location
     * (task-row cancel_reason or the atomic cancellation journal). Never swallows failure: a
     * failure returns an explicit error and records a retryable fail-closed protection entry.
     * Caller MUST hold [dataWriteLock].
     */
    private fun persistCancelProtectionLocked(
        internalId: String,
        source: String,
        externalId: String? = null,
        instruction: String = "",
        taskSaved: Boolean = true,
        allowTerminalCancel: Boolean = false,
        memoryTerminal: Boolean = false,
    ): CancelPersistOutcome {
        if (internalId.isBlank() || source.isBlank()) {
            return CancelPersistOutcome(true, true, false, null)
        }
        var dbConfirmed = false
        // H19-04: distinguish "cancel request marked" (row RUNNING + cancel_reason) from
        // "cancel terminal persisted" (row CANCELLED + alias/idempotency confirmed). Only the
        // latter may clear a memoryTerminal failure protection.
        var terminalConfirmed = false
        var primaryError: Throwable? = null
        try {
            if (taskSaved) {
                val updated = db.markTaskCancelRequested(internalId, source)
                if (updated) {
                    dbConfirmed = true
                } else {
                    val row = db.getTask(internalId)
                    if (row != null && row.status == TaskStatus.CANCELLED) {
                        // M17-02: an existing CANCELLED row is only complete when its row,
                        // external alias and idempotency binding are all confirmed/repaired.
                        val resolvedExternal = externalId?.takeIf { it.isNotBlank() && it != internalId }
                            ?: safeReverseAlias(internalId)
                        completeCancelledTaskFactLocked(
                            internalId = internalId,
                            externalId = resolvedExternal,
                            source = source,
                            instruction = instruction,
                            receipt = null,
                        )
                        dbConfirmed = true
                        terminalConfirmed = true
                    } else {
                        dbConfirmed = row != null && !row.cancelReason.isNullOrBlank()
                        if (!dbConfirmed) {
                            primaryError = IllegalStateException("取消标记未写入任务行")
                        }
                    }
                }
            } else {
                completeCancelledTaskFactLocked(
                    internalId = internalId,
                    externalId = externalId?.takeIf { it.isNotBlank() && it != internalId }
                        ?: safeReverseAlias(internalId),
                    source = source,
                    instruction = instruction,
                    receipt = null,
                )
                dbConfirmed = true
                terminalConfirmed = true
            }
        } catch (t: Throwable) {
            primaryError = t
        }
        if (dbConfirmed && terminalConfirmed) {
            val cleared = ensureCancelProtectionCleared(
                internalId = internalId,
                source = source,
                externalId = externalId,
                instruction = instruction,
                taskSaved = taskSaved,
                allowTerminalCancel = allowTerminalCancel,
                memoryTerminal = true,
                terminalFactConfirmed = true,
            )
            return if (cleared) {
                CancelPersistOutcome(true, true, false, null)
            } else {
                // H14-01 residual: journal cleanup/closure failed; cancellation remains fail-closed
                // and retryable beneath the queryable cleanup fault, so callers must not report a
                // clean cancellation success yet.
                CancelPersistOutcome(
                    durable = false,
                    dbMarkerPersisted = true,
                    journalPersisted = true,
                    error = IllegalStateException("取消保护日志清理失败"),
                )
            }
        }
        if (dbConfirmed) {
            // Request marker only: preserve any existing memoryTerminal/closure failure protection.
            return CancelPersistOutcome(true, true, false, null)
        }
        val marker = DurableCancelMarker(
            taskId = internalId,
            source = source,
            externalId = externalId?.takeIf { it.isNotBlank() && it != internalId },
            dataEpoch = dataClearEpoch,
        )
        val journalError = try {
            cancelMarkerJournal.put(marker)
            null
        } catch (t: Throwable) {
            t
        }
        val errorText = buildString {
            primaryError?.let { append("取消标记持久化失败：${it.message ?: it.javaClass.simpleName}") }
            journalError?.let {
                if (isNotEmpty()) append("；")
                append("取消保护日志写入失败：${it.message ?: it.javaClass.simpleName}")
            }
            if (isEmpty()) append("取消标记尚未持久化")
        }
        rememberCancelProtection(
            internalId = internalId,
            source = source,
            externalId = externalId,
            instruction = instruction,
            taskSaved = taskSaved,
            allowTerminalCancel = allowTerminalCancel,
            memoryTerminal = memoryTerminal,
            dbMarkerPersisted = false,
            journalPersisted = journalError == null,
            lastError = errorText,
        )
        val combined = IllegalStateException(errorText)
        return if (journalError == null) {
            // Durable through the atomic journal, but retain the retryable DB fault message.
            CancelPersistOutcome(true, false, true, combined)
        } else {
            CancelPersistOutcome(false, false, false, combined)
        }
    }

    /**
     * M17-02: while a FINALIZE_CANCEL compensation intent cannot be persisted, keep a durable
     * journal marker carrying the external identity instead of deleting protection based on the
     * task row status alone. Caller MUST hold [dataWriteLock].
     */
    private fun retainCancelProtectionForFailedCompensationLocked(
        compensation: PendingCompensation,
    ): String? {
        val internalId = compensation.internalId
        val source = compensation.cancelSource?.takeIf { it.isNotBlank() } ?: "cancelled_before_start"
        val external = compensation.externalId?.takeIf { it.isNotBlank() && it != internalId }
        val taskSaved = compensation.receipt?.taskSaved ?: true
        var dbConfirmed = false
        var dbError: String? = null
        if (taskSaved) {
            try {
                if (db.markTaskCancelRequested(internalId, source)) {
                    dbConfirmed = true
                } else {
                    val row = db.getTask(internalId)
                    if (row != null &&
                        (row.status == TaskStatus.CANCELLED || !row.cancelReason.isNullOrBlank())
                    ) {
                        dbConfirmed = true
                    } else {
                        dbError = "取消标记持久化失败：取消标记未写入任务行"
                    }
                }
            } catch (t: Throwable) {
                dbError = "取消标记持久化失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
        val journalError = try {
            cancelMarkerJournal.put(
                DurableCancelMarker(
                    taskId = internalId,
                    source = source,
                    externalId = external,
                    dataEpoch = dataClearEpoch,
                )
            )
            null
        } catch (t: Throwable) {
            t
        }
        val hasFailure = dbError != null || journalError != null || (taskSaved && !dbConfirmed)
        val errorText = buildString {
            dbError?.let { append(it) }
            journalError?.let {
                if (isNotEmpty()) append("；")
                append("取消保护日志写入失败：${it.message ?: it.javaClass.simpleName}")
            }
            if (isNotEmpty()) return@buildString
            if (hasFailure) append("取消保护尚未持久化")
        }
        // M14-02/M17-02: retain the fail-closed protection state when either marker path failed,
        // so ordinary startup recovery stays unavailable until persistence recovers. The generic
        // protection retry skips ids with a pending FINALIZE_CANCEL ticket, preventing premature
        // completion from row status alone while the compensation intent is still unpresisted.
        rememberCancelProtection(
            internalId = internalId,
            source = source,
            externalId = external,
            instruction = compensation.instruction,
            taskSaved = taskSaved,
            allowTerminalCancel = taskSaved,
            memoryTerminal = false,
            dbMarkerPersisted = taskSaved && dbConfirmed,
            journalPersisted = journalError == null,
            lastError = errorText.takeIf { it.isNotBlank() },
        )
        return errorText.takeIf { it.isNotBlank() }
    }

    /**
     * M17-02: unified FINALIZE_CANCEL completion condition. Task row CANCELLED + external alias +
     * idempotency binding inspection/repair must all be confirmed before protection can clear.
     * Reads/writes are strict: an idempotency read failure propagates instead of becoming null.
     */
    private fun completeCancelledTaskFactLocked(
        internalId: String,
        externalId: String?,
        source: String,
        instruction: String,
        receipt: TaskStartAdmission.Receipt?,
    ) {
        val normalizedExternal = externalId?.trim()?.takeIf { it.isNotEmpty() && it != internalId }
            ?: safeReverseAlias(internalId)?.takeIf { it.isNotBlank() && it != internalId }
        val store = mcpIdempotencyStore
        val records = db.loadMcpIdempotencyRecords()
        if (store != null) {
            if (receipt?.idempotencyBound == true &&
                receipt.idempotencyKey != null &&
                receipt.externalId != null
            ) {
                store.clearInternalId(receipt.idempotencyKey, receipt.externalId, internalId)
            }
            val bound = records.filter { it.internalId == internalId }
            if (bound.isNotEmpty()) {
                bound.forEach { record ->
                    store.clearInternalId(record.key, record.taskId, internalId)
                }
            }
        } else if (records.any { it.internalId == internalId }) {
            throw IllegalStateException("幂等绑定清理不可用")
        }
        val remaining = db.loadMcpIdempotencyRecords().filter { it.internalId == internalId }
        if (remaining.isNotEmpty()) {
            throw IllegalStateException("幂等内部绑定清理未完成")
        }
        ensureCancelledTaskFactLocked(
            internalId = internalId,
            externalId = normalizedExternal,
            source = source,
            instruction = instruction,
        )
        val row = db.getTask(internalId)
            ?: throw IllegalStateException("cancelled_task_row_missing_or_not_cancelled")
        if (row.status != TaskStatus.CANCELLED) {
            throw IllegalStateException("cancelled_task_row_missing_or_not_cancelled")
        }
        if (normalizedExternal != null && db.getMcpTaskInternalId(normalizedExternal) != internalId) {
            throw IllegalStateException("cancelled_alias_missing_after_write")
        }
    }

    private fun rememberCancelProtection(
        internalId: String,
        source: String,
        externalId: String?,
        instruction: String,
        taskSaved: Boolean,
        allowTerminalCancel: Boolean,
        memoryTerminal: Boolean,
        dbMarkerPersisted: Boolean,
        journalPersisted: Boolean,
        lastError: String?,
        cleanupPending: Boolean = false,
        epoch: Long = dataClearEpoch,
        closurePending: Boolean = false,
    ) {
        var changed = false
        synchronized(cancelProtectionLock) {
            val existing = pendingCancelProtections[internalId]
            changed = true
            if (existing == null) {
                pendingCancelProtections[internalId] = PendingCancelProtection(
                    internalId = internalId,
                    source = source,
                    externalId = externalId?.takeIf { it.isNotBlank() },
                    instruction = instruction,
                    taskSaved = taskSaved,
                    allowTerminalCancel = allowTerminalCancel,
                    memoryTerminal = memoryTerminal,
                    dbMarkerPersisted = dbMarkerPersisted,
                    journalPersisted = journalPersisted,
                    lastError = lastError,
                    cleanupPending = cleanupPending,
                    epoch = epoch,
                    closurePending = closurePending,
                )
            } else {
                if (existing.source.isBlank()) existing.source = source
                if (existing.externalId.isNullOrBlank()) existing.externalId = externalId
                if (existing.instruction.isBlank()) existing.instruction = instruction
                existing.taskSaved = existing.taskSaved || taskSaved
                existing.allowTerminalCancel = existing.allowTerminalCancel || allowTerminalCancel
                existing.memoryTerminal = existing.memoryTerminal || memoryTerminal
                existing.dbMarkerPersisted = existing.dbMarkerPersisted || dbMarkerPersisted
                existing.journalPersisted = existing.journalPersisted || journalPersisted
                existing.cleanupPending = existing.cleanupPending || cleanupPending
                existing.closurePending = existing.closurePending || closurePending
                if (lastError != null) existing.lastError = lastError
            }
        }
        if (changed) bumpCancelProtectionVersion()
    }

    private fun rememberUnassociatedCancelMarker(marker: DurableCancelMarker) {
        synchronized(unassociatedJournalLock) {
            unassociatedCancelMarkers[marker.taskId] = marker.copy(instruction = "")
        }
    }

    private fun rememberUnknownEpochCancelMarker(marker: DurableCancelMarker) {
        synchronized(unassociatedJournalLock) {
            unknownEpochCancelMarkers[marker.taskId] = marker.copy(instruction = "", epochUnknown = true)
        }
    }

    /** H14-01/H17-05: queryable protection state for journal entries that need explicit review. */
    fun cancelJournalRecoveryIssues(): List<String> =
        synchronized(unassociatedJournalLock) {
            val unassociated = unassociatedCancelMarkers.values.map { marker ->
                val keyLabel = marker.taskId.ifBlank { "(空 task key)" }
                "无法关联任务的取消保护日志条目 $keyLabel 已保留：来源=${marker.source.ifBlank { "未知" }}"
            }
            val unknownEpoch = unknownEpochCancelMarkers.values.map { marker ->
                "代次未知的取消保护日志条目 ${marker.taskId} 已保留：来源=${marker.source.ifBlank { "未知" }}"
            }
            unassociated + unknownEpoch
        }

    /**
     * H14-01/H17-05 residual: explicit checked cleanup for unassociated/blank-key and
     * unknown-epoch orphan journal markers. Protection stays until every removal commit succeeds.
     */
    fun clearUnassociatedCancelMarkers(): Boolean {
        val targets = synchronized(unassociatedJournalLock) {
            unassociatedCancelMarkers.values.associate {
                it.taskId to if (it.epochUnknown) -1L else it.dataEpoch
            } + unknownEpochCancelMarkers.values.associate { it.taskId to -1L }
        }
        if (targets.isEmpty()) return true
        var ok = true
        targets.forEach { (key, epoch) ->
            if (!journalRemoveChecked(key, epoch)) ok = false
        }
        return ok && synchronized(unassociatedJournalLock) {
            unassociatedCancelMarkers.isEmpty() && unknownEpochCancelMarkers.isEmpty()
        }
    }

    private fun journalRemoveChecked(taskId: String, expectedEpoch: Long = dataClearEpoch): Boolean {
        val ok = try {
            cancelMarkerJournal.removeChecked(taskId, expectedEpoch)
        } catch (_: Throwable) {
            false
        }
        synchronized(journalCleanupLock) {
            if (ok) {
                pendingJournalRemovals.remove(taskId)
                if (!pendingJournalClear && pendingJournalRemovals.isEmpty()) {
                    cancelJournalCleanupError = null
                }
            } else {
                pendingJournalRemovals[taskId] = expectedEpoch
                cancelJournalCleanupError = "取消保护日志删除失败：${taskId.ifBlank { "(空 task key)" }}"
            }
        }
        if (ok) {
            synchronized(unassociatedJournalLock) {
                unassociatedCancelMarkers.remove(taskId)
                unknownEpochCancelMarkers.remove(taskId)
            }
        }
        return ok
    }

    private fun journalClearChecked(): Boolean {
        // H16-03: an old-generation clear retry may only remove markers from cleared generations;
        // markers written by the current/new generation must stay intact.
        val ok = try {
            cancelMarkerJournal.clearOlderThan(dataClearEpoch)
        } catch (_: Throwable) {
            false
        }
        synchronized(journalCleanupLock) {
            if (ok) {
                pendingJournalClear = false
                pendingJournalRemovals.entries.removeIf { it.value < dataClearEpoch }
                if (pendingJournalRemovals.isEmpty()) cancelJournalCleanupError = null
            } else {
                pendingJournalClear = true
                cancelJournalCleanupError = "取消保护日志清除失败"
            }
        }
        if (ok) {
            synchronized(unassociatedJournalLock) {
                unassociatedCancelMarkers.entries.removeIf {
                    !it.value.epochUnknown && it.value.dataEpoch < dataClearEpoch
                }
                unknownEpochCancelMarkers.entries.removeIf {
                    !it.value.epochUnknown && it.value.dataEpoch < dataClearEpoch
                }
            }
        }
        return ok
    }

    /** H14-04: queryable journal cleanup fault (remove/clear commit failure). */
    fun cancelJournalCleanupUnavailable(): String? =
        synchronized(journalCleanupLock) { cancelJournalCleanupError }

    /** H14-04: explicit retry for failed journal remove/clear operations. */
    fun retryCancelJournalCleanup(): Boolean {
        val shouldClear: Boolean
        val removals: List<Pair<String, Long>>
        synchronized(journalCleanupLock) {
            shouldClear = pendingJournalClear
            removals = pendingJournalRemovals.map { it.key to it.value }
        }
        var ok = true
        if (shouldClear && !journalClearChecked()) ok = false
        removals.forEach { (id, epoch) ->
            if (!journalRemoveChecked(id, epoch)) ok = false
        }
        return ok && synchronized(journalCleanupLock) {
            !pendingJournalClear && pendingJournalRemovals.isEmpty()
        }
    }

    private fun retryPendingCancelJournalCleanupIfNeeded() {
        synchronized(journalCleanupLock) {
            if (!pendingJournalClear && pendingJournalRemovals.isEmpty()) return
        }
        runCatching { retryCancelJournalCleanup() }
    }

    private fun updateCancelProtection(internalId: String, update: (PendingCancelProtection) -> Unit) {
        var changed = false
        synchronized(cancelProtectionLock) {
            pendingCancelProtections[internalId]?.let {
                update(it)
                changed = true
            }
        }
        if (changed) bumpCancelProtectionVersion()
    }

    /**
     * H14-04: DB cancel fact is durable; journal cleanup failure keeps a fail-closed entry and
     * a queryable/retryable fault instead of reporting full closure.
     */
    private fun ensureCancelProtectionCleared(
        internalId: String,
        source: String? = null,
        externalId: String? = null,
        instruction: String = "",
        taskSaved: Boolean = true,
        allowTerminalCancel: Boolean = false,
        memoryTerminal: Boolean = false,
        expectedEpoch: Long = dataClearEpoch,
        terminalFactConfirmed: Boolean = false,
    ): Boolean {
        val existing = synchronized(cancelProtectionLock) { pendingCancelProtections[internalId] }
        if (existing != null && existing.memoryTerminal && !memoryTerminal && !terminalFactConfirmed) {
            // H19-04: an outer/local cancel request must never delete a terminal-save failure
            // protection unless the task row CANCELLED + alias/idempotency closure is confirmed.
            return false
        }
        val hadEntry = synchronized(cancelProtectionLock) {
            pendingCancelProtections.remove(internalId) != null
        }
        if (hadEntry) bumpCancelProtectionVersion()
        val removed = journalRemoveChecked(internalId, expectedEpoch)
        if (removed) return true
        rememberCancelProtection(
            internalId = internalId,
            source = source ?: "cancelled_before_start",
            externalId = externalId,
            instruction = instruction,
            taskSaved = taskSaved,
            allowTerminalCancel = allowTerminalCancel,
            memoryTerminal = memoryTerminal,
            dbMarkerPersisted = true,
            journalPersisted = true,
            lastError = "取消保护日志清理失败",
            cleanupPending = true,
        )
        return false
    }

    private fun clearCancelProtectionEntryAndJournal(internalId: String, expectedEpoch: Long = dataClearEpoch): Boolean {
        val removed = journalRemoveChecked(internalId, expectedEpoch)
        if (removed) {
            val removedEntry = synchronized(cancelProtectionLock) {
                pendingCancelProtections.remove(internalId) != null
            }
            if (removedEntry) bumpCancelProtectionVersion()
            return true
        }
        synchronized(cancelProtectionLock) {
            pendingCancelProtections[internalId]?.apply {
                cleanupPending = true
                dbMarkerPersisted = true
                journalPersisted = true
                lastError = "取消保护日志清理失败"
            }
        }
        return false
    }

    private fun hasPendingCancelProtections(): Boolean =
        synchronized(cancelProtectionLock) { pendingCancelProtections.isNotEmpty() }

    private fun hasUnpersistedCancelProtection(): Boolean =
        synchronized(cancelProtectionLock) {
            pendingCancelProtections.values.any { !it.dbMarkerPersisted && !it.journalPersisted }
        }

    private fun isFaultProtectionEntry(entry: PendingCancelProtection): Boolean =
        (!entry.dbMarkerPersisted && !entry.journalPersisted) ||
            entry.cleanupPending ||
            entry.closurePending ||
            (entry.memoryTerminal && entry.allowTerminalCancel)

    /** Caller MUST hold cancelProtectionLock. Matches canonical id or any live alias token. */
    private fun cancellingProtectionForLocked(internalId: String): CancellingProtection? {
        if (internalId.isBlank()) return null
        cancellingProtections[internalId]?.takeIf { it.active }?.let { return it }
        return cancellingProtections.values.firstOrNull { entry ->
            entry.active && entry.tokens.values.any { it.aliases.contains(internalId) }
        }
    }

    /** Caller MUST hold cancelProtectionLock. Matches internal id, alias, or stored external id. */
    private fun pendingProtectionForLocked(internalId: String): PendingCancelProtection? {
        if (internalId.isBlank()) return null
        pendingCancelProtections[internalId]?.let { return it }
        return pendingCancelProtections.values.firstOrNull { entry ->
            entry.externalId?.takeIf { it.isNotBlank() } == internalId
        }
    }

    /**
     * H17-02: single immutable snapshot under ONE lock acquisition. Failure protection takes
     * precedence over the cancelling overlay; queries can never observe a transient gap between
     * two separate reads.
     */
    private fun cancelProtectionSnapshot(internalId: String): CancelProtectionSnapshot =
        synchronized(cancelProtectionLock) {
            val faultEntry = pendingProtectionForLocked(internalId)
                ?.takeIf { isFaultProtectionEntry(it) }?.copy()
            val cancellingEntry = cancellingProtectionForLocked(internalId)
            val cancelling = cancellingEntry?.let { entry ->
                CancellingProtection(
                    internalId = entry.internalId,
                    tokens = LinkedHashMap(entry.tokens),
                )
            }
            CancelProtectionSnapshot(faultEntry, cancelling)
        }

    private fun cancelProtectionSnapshotFor(vararg ids: String?): CancelProtectionSnapshot =
        synchronized(cancelProtectionLock) {
            var fault: PendingCancelProtection? = null
            var cancelling: CancellingProtection? = null
            ids.asSequence().filterNotNull().filter { it.isNotBlank() }.forEach { id ->
                if (fault == null) {
                    fault = pendingProtectionForLocked(id)
                        ?.takeIf { isFaultProtectionEntry(it) }?.copy()
                }
                if (cancelling == null) {
                    cancellingProtectionForLocked(id)?.let { entry ->
                        cancelling = CancellingProtection(
                            internalId = entry.internalId,
                            tokens = LinkedHashMap(entry.tokens),
                        )
                    }
                }
            }
            CancelProtectionSnapshot(fault, cancelling)
        }

    private fun beginCancellingProtection(
        internalId: String,
        aliases: Collection<String?>,
        source: String,
    ): Long {
        if (internalId.isBlank()) return 0L
        val aliasSet = LinkedHashSet<String>()
        aliasSet += internalId
        aliases.forEach { alias -> alias?.takeIf { it.isNotBlank() }?.let { aliasSet += it } }
        synchronized(cancelProtectionLock) {
            val token = ++cancellingTokenCounter
            val entry = cancellingProtections[internalId]
                ?: CancellingProtection(internalId = internalId)
            entry.tokens[token] = CancellingToken(
                token = token,
                source = source.ifBlank { "cancelled_before_start" },
                aliases = aliasSet,
            )
            cancellingProtections[internalId] = entry
            bumpCancelProtectionVersion()
            return token
        }
    }

    /**
     * H17-02: atomically either records a new cancellation-in-progress token or returns the
     * source of an already active overlapping operation (no duplicate persistence).
     */
    private data class CancellingBegin(
        val token: Long,
        val existingSource: String? = null,
        val existingInternalId: String? = null,
    )

    private fun beginCancellingProtectionOrExisting(
        internalId: String,
        aliases: Collection<String?>,
        source: String,
    ): CancellingBegin {
        if (internalId.isBlank()) return CancellingBegin(0L)
        val aliasSet = LinkedHashSet<String>()
        aliasSet += internalId
        aliases.forEach { alias -> alias?.takeIf { it.isNotBlank() }?.let { aliasSet += it } }
        synchronized(cancelProtectionLock) {
            aliasSet.asSequence().mapNotNull { id ->
                cancellingProtectionForLocked(id)
            }.firstOrNull()?.let { existing ->
                return CancellingBegin(
                    token = 0L,
                    existingSource = existing.source,
                    existingInternalId = existing.internalId,
                )
            }
            val token = ++cancellingTokenCounter
            val entry = cancellingProtections[internalId]
                ?: CancellingProtection(internalId = internalId)
            entry.tokens[token] = CancellingToken(
                token = token,
                source = source.ifBlank { "cancelled_before_start" },
                aliases = aliasSet,
            )
            cancellingProtections[internalId] = entry
            bumpCancelProtectionVersion()
            return CancellingBegin(token = token)
        }
    }

    private fun endCancellingProtection(internalId: String, token: Long) {
        if (token == 0L) return
        var changed = false
        synchronized(cancelProtectionLock) {
            // H18-03: tokens may have been atomically migrated to a canonical key; locate by id.
            val entry = cancellingProtections[internalId]
                ?: cancellingProtections.values.firstOrNull { it.tokens.containsKey(token) }
                ?: return
            entry.tokens.remove(token)
            changed = true
            if (entry.tokens.isEmpty()) {
                cancellingProtections.entries.removeIf { it.value === entry && it.value.tokens.isEmpty() }
            }
        }
        if (changed) bumpCancelProtectionVersion()
    }

    /**
     * H18-03: atomically migrate an active cancellation token to [targetInternalId] while unioning
     * the old aliases and [extraAliases] under ONE cancelProtectionLock acquisition. Queries can
     * never observe a zero-protection window between old and new identities.
     */
    private fun migrateCancellingProtectionLocked(
        currentInternalId: String,
        token: Long,
        targetInternalId: String,
        extraAliases: Collection<String?>,
        fallbackSource: String,
    ): Long {
        beforeCancelCanonicalMigrationHook?.let { runCatching { it() } }
        synchronized(cancelProtectionLock) {
            val aliasSet = LinkedHashSet<String>()
            if (targetInternalId.isNotBlank()) aliasSet += targetInternalId
            if (currentInternalId.isNotBlank()) aliasSet += currentInternalId
            extraAliases.forEach { alias ->
                alias?.takeIf { it.isNotBlank() }?.let { aliasSet += it }
            }
            var carried: CancellingToken? = null
            if (token != 0L) {
                val ownerKey = if (cancellingProtections[currentInternalId]?.tokens?.containsKey(token) == true) {
                    currentInternalId
                } else {
                    cancellingProtections.entries.firstOrNull { it.value.tokens.containsKey(token) }?.key
                }
                if (ownerKey != null) {
                    val entry = cancellingProtections[ownerKey]
                    if (entry != null) {
                        carried = entry.tokens.remove(token)
                        if (entry.tokens.isEmpty()) cancellingProtections.remove(ownerKey)
                    }
                }
            }
            carried?.let {
                aliasSet += it.aliases
            }
            val effectiveToken = if (token != 0L && carried != null) token else ++cancellingTokenCounter
            val targetEntry = cancellingProtections[targetInternalId]
                ?: CancellingProtection(internalId = targetInternalId)
            targetEntry.tokens[effectiveToken] = CancellingToken(
                token = effectiveToken,
                source = carried?.source ?: fallbackSource.ifBlank { "cancelled_before_start" },
                aliases = aliasSet,
            )
            cancellingProtections[targetInternalId] = targetEntry
            bumpCancelProtectionVersion()
            return effectiveToken
        }
    }

    private fun pendingCancelProtectionError(internalId: String): String? =
        synchronized(cancelProtectionLock) {
            pendingProtectionForLocked(internalId)?.lastError
        }

    private fun latestCancellingOrProtectedId(): String? =
        synchronized(cancelProtectionLock) {
            cancellingProtections.values.lastOrNull { it.active }?.internalId
                ?: pendingCancelProtections.values.lastOrNull { isFaultProtectionEntry(it) }?.internalId
        }

    private fun inProgressCancellingSource(vararg ids: String?): Pair<String, String?>? =
        synchronized(cancelProtectionLock) {
            ids.asSequence().filterNotNull().filter { it.isNotBlank() }.forEach { id ->
                cancellingProtectionForLocked(id)?.let { entry ->
                    return entry.source to entry.internalId
                }
            }
            null
        }

    /** H12-03: retry DB task-row marker/terminal closure and journal fallback. Caller holds dataWriteLock. */
    private fun retryPendingCancelProtectionsLocked() {
        val entries = synchronized(cancelProtectionLock) {
            pendingCancelProtections.values.map { it.copy() }
        }
        if (entries.isEmpty()) return
        for (entry in entries) {
            val internalId = entry.internalId
            // M17-02: a pending FINALIZE_CANCEL ticket owns completion (row + alias + idempotency)
            // once its compensation intent is durable; the generic retry must not declare closure
            // from task row status alone while that intent is still unpresisted.
            if (instanceBinding.withLock {
                    pendingCompensations[internalId]?.mode == CompensationMode.FINALIZE_CANCEL
                }
            ) continue
            var done = false
            var dbMarkerConfirmed = false
            var primaryError: Throwable? = null
            try {
                val row = db.getTask(internalId)
                when {
                    row == null -> {
                        if (entry.allowTerminalCancel || !entry.taskSaved) {
                            completeCancelledTaskFactLocked(
                                internalId = internalId,
                                externalId = entry.externalId?.takeIf { it.isNotBlank() && it != internalId },
                                source = entry.source,
                                instruction = entry.instruction,
                                receipt = null,
                            )
                            done = true
                        } else {
                            primaryError = IllegalStateException("取消目标任务行不存在")
                        }
                    }
                    row.status == TaskStatus.CANCELLED -> {
                        // M16-01/M17-02: an existing CANCELLED row is only complete when its
                        // row, external alias and idempotency binding all exist/are repaired.
                        completeCancelledTaskFactLocked(
                            internalId = internalId,
                            externalId = entry.externalId?.takeIf { it.isNotBlank() && it != internalId },
                            source = entry.source,
                            instruction = entry.instruction,
                            receipt = null,
                        )
                        done = true
                    }
                    else -> {
                        val terminalClosing = entry.memoryTerminal && entry.allowTerminalCancel
                        if (row.cancelReason.isNullOrBlank()) {
                            if (db.markTaskCancelRequested(internalId, entry.source)) {
                                dbMarkerConfirmed = true
                            }
                        } else {
                            dbMarkerConfirmed = true
                        }
                        if (dbMarkerConfirmed) {
                            if (terminalClosing) {
                                val closed = db.cancelTaskIfActive(
                                    internalId,
                                    entry.source,
                                    System.currentTimeMillis(),
                                    cancelReasonLabel(entry.source),
                                )
                                val latest = if (!closed) db.getTask(internalId) else null
                                if (closed || latest?.status == TaskStatus.CANCELLED) {
                                    completeCancelledTaskFactLocked(
                                        internalId = internalId,
                                        externalId = entry.externalId
                                            ?.takeIf { it.isNotBlank() && it != internalId },
                                        source = entry.source,
                                        instruction = entry.instruction,
                                        receipt = null,
                                    )
                                    done = true
                                } else {
                                    primaryError = IllegalStateException("取消任务行尚未收口为 CANCELLED")
                                }
                            } else {
                                done = true
                            }
                        } else {
                            primaryError = IllegalStateException("取消标记未写入任务行")
                        }
                    }
                }
            } catch (t: Throwable) {
                primaryError = t
            }
            if (done) {
                if (!clearCancelProtectionEntryAndJournal(internalId, entry.epoch)) {
                    // Journal removal failed; entry remains fail-closed and retryable.
                    updateCancelProtection(internalId) {
                        it.cleanupPending = true
                        it.dbMarkerPersisted = true
                        it.lastError = "取消保护日志清理失败"
                    }
                }
                continue
            }
            var journalOk = entry.journalPersisted
            var journalError: Throwable? = null
            if (!journalOk) {
                try {
                    cancelMarkerJournal.put(
                        DurableCancelMarker(
                            taskId = internalId,
                            source = entry.source.ifBlank { "cancelled_before_start" },
                            externalId = entry.externalId?.takeIf { it.isNotBlank() && it != internalId },
                            dataEpoch = entry.epoch.takeIf { it > 0L } ?: dataClearEpoch,
                        )
                    )
                    journalOk = true
                } catch (t: Throwable) {
                    journalError = t
                }
            }
            val errorText = buildString {
                primaryError?.let { append("取消标记持久化失败：${it.message ?: it.javaClass.simpleName}") }
                journalError?.let {
                    if (isNotEmpty()) append("；")
                    append("取消保护日志写入失败：${it.message ?: it.javaClass.simpleName}")
                }
                if (isEmpty()) append("取消保护尚未持久化")
            }
            updateCancelProtection(internalId) { p ->
                p.dbMarkerPersisted = p.dbMarkerPersisted || dbMarkerConfirmed
                p.journalPersisted = p.journalPersisted || journalOk
                p.lastError = errorText
            }
            if (dbMarkerConfirmed) {
                // The DB cancel_reason marker itself is durable crash protection.
                if (entry.memoryTerminal && entry.allowTerminalCancel) {
                    updateCancelProtection(internalId) {
                        it.journalPersisted = false
                        it.dbMarkerPersisted = true
                    }
                    if (!journalRemoveChecked(internalId, entry.epoch)) {
                        updateCancelProtection(internalId) {
                            it.cleanupPending = true
                            it.journalPersisted = true
                            it.lastError = "取消保护日志清理失败"
                        }
                    }
                } else {
                    clearCancelProtectionEntryAndJournal(internalId)
                }
            }
        }
    }

    private fun installPendingCompensationLocked(compensation: PendingCompensation) {
        pendingCompensations[compensation.internalId] = compensation
        pendingStartAliases[compensation.internalId] = compensation.internalId
        compensation.externalId?.takeIf { it.isNotBlank() }?.let {
            pendingStartAliases[it] = compensation.internalId
        }
        compensation.queueId?.takeIf { it.isNotBlank() }?.let {
            pendingStartAliases[it] = compensation.internalId
        }
        pendingStarts[compensation.internalId]?.let { pending ->
            pending.exiting = true
            pending.compensationPending = true
            pending.compensationError = compensation.lastError
        }
    }

    private fun compensationIntentErrorMessage(error: Throwable): String =
        "补偿意图持久化失败：${error.message ?: error.javaClass.simpleName}"

    /** M10-02: persist the compensation intent BEFORE attempting exit cleanup (crash-safe). */
    private fun persistCompensationIntentLocked(compensation: PendingCompensation): Throwable? =
        runCatching { db.saveTaskCompensation(compensation.toRecord()) }.exceptionOrNull()

    private fun clearPersistedCompensationLocked(internalId: String) {
        runCatching { db.deleteTaskCompensation(internalId) }
    }

    private fun removePendingCompensationLocked(internalId: String, markCancelled: Boolean): PendingCompensation? {
        val removed = pendingCompensations.remove(internalId)
        if (removed != null) {
            clearPersistedCompensationLocked(internalId)
            clearCancelProtectionEntryAndJournal(internalId)
        }
        val pending = pendingStarts[internalId]
        if (pending?.compensationPending == true) {
            if (removed?.retainPendingStart == true && pending.cancelled) {
                // H18-07: compensation closed the durable fact while the original submit is still
                // paused before settlement; keep the cancelled ticket/source so admission cannot
                // resurrect the task and the eventual exit keeps the real cancel reason.
                pending.compensationPending = false
                pending.compensationError = null
            } else {
                removePendingStartLocked(internalId)
            }
        } else if (pending == null) {
            pendingStartAliases.entries.removeIf { it.value == internalId }
        }
        if (markCancelled && instanceEpochs[internalId] == dataClearEpoch) {
            markTerminalInstanceLocked(internalId, TaskStatus.CANCELLED)
        }
        return removed
    }

    private fun findPendingCompensationLocked(id: String?): PendingCompensation? {
        val key = id?.takeIf { it.isNotBlank() } ?: return null
        val internal = pendingStartAliases[key] ?: key
        return pendingCompensations[internal]
    }

    /**
     * H8-01/H8-02/H12-02/M12-03: cancelled pre-publish admission keeps a CANCELLED row in its
     * generation. Even when the first task-row save failed, the accepted cancellation and its
     * real source are persisted as a CANCELLED placeholder (or alias kept queryable); if that
     * cannot be persisted, the caller keeps a fail-closed compensation ticket. Returns the
     * cleanup failure (or null) so callers never remove the pending ticket blindly.
     * Caller MUST hold [dataWriteLock].
     */
    private fun abandonCancelledAdmissionUnlocked(
        receipt: TaskStartAdmission.Receipt?,
        internalId: String,
        source: String,
        epoch: Long?,
        instruction: String? = null,
        externalId: String? = null,
    ): Throwable? {
        if (epoch == null || epoch != dataClearEpoch) return null
        var firstError: Throwable? = null
        try {
            if (receipt?.taskSaved == true && db.getTask(internalId) == null) {
                // H10-03: when admission already persisted a task row, a missing/absent row means
                // the cancellation was NOT persisted (e.g. a destructive rollback deleted it).
                // Never treat absence as a successful CANCELLED terminal fact; verify the row.
                throw IllegalStateException("cancelled_task_row_missing_or_not_cancelled")
            }
            // M16-01/M17-02: CANCELLED placeholder/row, external alias and idempotency
            // inspection/repair are ONE strict completion condition; read failures propagate.
            completeCancelledTaskFactLocked(
                internalId = internalId,
                externalId = receipt?.externalId?.takeIf { it.isNotBlank() && it != internalId }
                    ?: externalId?.takeIf { it.isNotBlank() && it != internalId },
                source = source,
                instruction = instruction.orEmpty(),
                receipt = receipt,
            )
        } catch (t: Throwable) {
            firstError = t
        }
        return firstError
    }

    /**
     * M12-03: persist a recoverable CANCELLED fact when the first task-row write failed (or a
     * restart must close a durable cancel marker). Creates a CANCELLED placeholder row carrying
     * the real cancel source and preserves the external alias so get_task/await/stop_task and
     * same-key reuse all observe the same terminal state.
     */
    private fun ensureCancelledTaskFactLocked(
        internalId: String,
        externalId: String?,
        source: String,
        instruction: String,
    ) {
        val normalizedExternal = externalId?.trim()?.takeIf { it.isNotEmpty() && it != internalId }
        val now = System.currentTimeMillis()
        // M16-01: placeholder/terminal row + external alias are persisted in ONE SQLite transaction
        // and verified together; existing CANCELLED rows also repair a missing alias.
        db.ensureCancelledTaskFact(
            internalId = internalId,
            externalId = normalizedExternal,
            source = source,
            instruction = instruction,
            finishedAt = now,
            summary = cancelReasonLabel(source),
        )
        if (normalizedExternal != null) {
            synchronized(queueLock) {
                mcpQueue.rememberPersistedAlias(normalizedExternal, internalId, now)
            }
        }
    }

    private sealed interface CompensationAttempt {
        data object Completed : CompensationAttempt
        /** Only a confirmed clear that advanced the persistent generation allows discarding. */
        data object ClearedEpoch : CompensationAttempt
        data class Pending(val error: Throwable) : CompensationAttempt
    }

    /** Caller MUST hold [dataWriteLock]; idempotent rollback/terminal cleanup retry. */
    private fun attemptPendingCompensationLocked(entry: PendingCompensation): CompensationAttempt {
        if (!dataEpochLoaded) {
            return CompensationAttempt.Pending(IllegalStateException(dataEpochUnavailableMessage()))
        }
        if (entry.epoch != dataClearEpoch) return CompensationAttempt.ClearedEpoch
        return try {
            when (entry.mode) {
                CompensationMode.ROLLBACK_PRE_START -> {
                    val receipt = entry.receipt
                    if (receipt != null) {
                        // H19-03: clear freeze is provisional; rollback preserves the old work item
                        // and only a confirmed generation change may discard it.
                        taskAdmission.rollback(
                            receipt,
                            touchIdempotency = entry.touchIdempotency,
                            guard = admissionWriteGuard(entry.epoch, rejectFrozen = false),
                        )
                    }
                }
                CompensationMode.FINALIZE_CANCEL -> {
                    val failure = abandonCancelledAdmissionUnlocked(
                        entry.receipt,
                        entry.internalId,
                        entry.cancelSource ?: "cancelled_before_start",
                        entry.epoch,
                        instruction = entry.instruction,
                        externalId = entry.externalId,
                    )
                    if (failure != null) return CompensationAttempt.Pending(failure)
                }
            }
            CompensationAttempt.Completed
        } catch (t: Throwable) {
            when (t) {
                is DataGenerationClearedException ->
                    if (dataEpochLoaded && entry.epoch != dataClearEpoch) {
                        CompensationAttempt.ClearedEpoch
                    } else {
                        CompensationAttempt.Pending(t)
                    }
                is DataClearInProgressException -> CompensationAttempt.Pending(t)
                else -> CompensationAttempt.Pending(t)
            }
        }
    }

    /**
     * H8-01 residual: retries pending admission compensation on later operations. Stale
     * generations are discarded without writes (clear-all-data already removed their rows).
     */
    private fun retryPendingCompensations() {
        if (!attemptLoadDataEpoch()) return
        if (!attemptRestorePendingCompensations()) return
        retryPendingCancelJournalCleanupIfNeeded()
        val journalPending = synchronized(journalCleanupLock) {
            pendingJournalClear || pendingJournalRemovals.isNotEmpty()
        }
        if (!hasPendingCancelProtections() && !journalPending &&
            instanceBinding.withLock { pendingCompensations.isEmpty() }
        ) return
        while (true) {
            if (!awaitDataClearSettledInternal()) return
            afterSettleBeforeWriteLockHook?.let { runCatching { it() } }
            var retryFreeze = false
            synchronized(dataWriteLock) {
                if (clearFrozenForCaller()) {
                    retryFreeze = true
                    return@synchronized
                }
                if (!dataEpochLoaded) return@synchronized
                retryPendingCancelProtectionsLocked()
                val entries = instanceBinding.withLock { pendingCompensations.values.toList() }
                for (entry in entries) {
                    val current = instanceBinding.withLock { pendingCompensations[entry.internalId] } ?: continue
                    // Confirmed clear success (epoch advanced): old work is already gone.
                    if (current.epoch != dataClearEpoch) {
                        var removed: PendingCompensation? = null
                        instanceBinding.withLock {
                            removed = removePendingCompensationLocked(
                                current.internalId,
                                markCancelled = false,
                            )
                        }
                        removed?.receipt?.let { receipt ->
                            mcpIdempotencyStore?.invalidateTerminalStatus(
                                receipt.idempotencyKey,
                                receipt.externalId ?: receipt.recordId,
                            )
                        }
                        continue
                    }
                    // M10-02 residual: the intent must be durable BEFORE any destructive cleanup. If
                    // persistence fails, keep the ticket fail-closed and skip cleanup so the persisted
                    // task row/alias/binding stay reconstructible after a crash.
                    val intentError = persistCompensationIntentLocked(current)
                    if (intentError != null) {
                        var message = compensationIntentErrorMessage(intentError)
                        if (current.mode == CompensationMode.FINALIZE_CANCEL) {
                            val err = retainCancelProtectionForFailedCompensationLocked(current)
                            err?.let { detail ->
                                message = listOfNotNull(
                                    message.takeIf { it.isNotBlank() },
                                    detail,
                                ).joinToString("；")
                            }
                        }
                        current.lastError = message
                        instanceBinding.withLock {
                            pendingStarts[current.internalId]
                                ?.takeIf { it.compensationPending }
                                ?.let { it.compensationError = current.lastError }
                        }
                        continue
                    }
                    when (val attempt = attemptPendingCompensationLocked(current)) {
                        CompensationAttempt.Completed, CompensationAttempt.ClearedEpoch -> {
                            var removed: PendingCompensation? = null
                            instanceBinding.withLock {
                                removed = removePendingCompensationLocked(
                                    current.internalId,
                                    markCancelled = attempt == CompensationAttempt.Completed &&
                                        current.mode == CompensationMode.FINALIZE_CANCEL,
                                )
                            }
                            // M10-03: invalidate any cached terminal failure for this idempotency key once
                            // compensation resolves; the next reuse must observe live state (cancelled
                            // terminal or fail-closed unavailable), never a stale cached failure.
                            removed?.receipt?.let { receipt ->
                                mcpIdempotencyStore?.invalidateTerminalStatus(
                                    receipt.idempotencyKey,
                                    receipt.externalId ?: receipt.recordId,
                                )
                            }
                        }
                        is CompensationAttempt.Pending -> {
                            val failure = attempt.error
                            current.lastError = failure.message ?: failure.javaClass.simpleName
                            val persistError = persistCompensationIntentLocked(current)
                            if (persistError != null) {
                                var message = "${current.lastError}；${compensationIntentErrorMessage(persistError)}"
                                if (current.mode == CompensationMode.FINALIZE_CANCEL) {
                                    val err = retainCancelProtectionForFailedCompensationLocked(current)
                                    err?.let { detail ->
                                        message = listOfNotNull(
                                            message.takeIf { it.isNotBlank() },
                                            detail,
                                        ).joinToString("；")
                                    }
                                }
                                current.lastError = message
                            }
                            instanceBinding.withLock {
                                pendingStarts[current.internalId]
                                    ?.takeIf { it.compensationPending }
                                    ?.let { it.compensationError = current.lastError }
                            }
                        }
                    }
                }
            }
            if (!retryFreeze) break
        }
    }

    private fun pendingCompensationConflict(
        requestedId: String?,
        idempotencyKey: String?,
    ): PendingCompensation? = instanceBinding.withLock {
        val key = requestedId?.takeIf { it.isNotBlank() }
        val normalizedKey = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
        pendingCompensations.values.firstOrNull { entry ->
            val sameId = key != null && (
                entry.internalId == key || entry.externalId == key || entry.queueId == key ||
                    pendingStartAliases[key] == entry.internalId
                )
            val sameKey = normalizedKey != null &&
                (entry.receipt?.idempotencyKey == normalizedKey)
            sameId || sameKey
        }
    }

    /** H7-02/H6-01: mark every in-flight ticket revoked (clear-all-data / replacement boundary). */
    private fun revokePendingStartLocked(id: String, source: String) {
        val pending = pendingStarts[id] ?: run {
            revokedPendingStarts[id] = source
            trimRevokedPendingLocked()
            return
        }
        pending.cancelled = true
        if (pending.cancelSource == null) pending.cancelSource = source
    }

    private fun trimRevokedPendingLocked() {
        while (revokedPendingStarts.size > DEFERRED_TERMINAL_OWNER_LIMIT) {
            val iterator = revokedPendingStarts.keys.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    private fun removePendingStartLocked(id: String) {
        val pending = pendingStarts.remove(id) ?: return
        val keys = listOfNotNull(pending.internalId, pending.externalId, pending.queueId)
        keys.forEach { key ->
            if (pendingStartAliases[key] == id) pendingStartAliases.remove(key)
        }
        pendingStartAliases.entries.removeIf { it.value == id }
    }

    private fun clearAllPendingStartsLocked() {
        // H7-01/H7-02/H8-03: clear-all-data revokes every in-flight ticket; keep the revocation
        // fact so a paused admission can never re-publish a task row/alias after the clear.
        pendingStarts.keys.forEach { id ->
            revokedPendingStarts[id] = "data_cleared"
            trimRevokedPendingLocked()
        }
        pendingStarts.clear()
        pendingStartAliases.clear()
    }

    private fun markTerminalInstanceLocked(id: String, status: TaskStatus) {
        terminalInstances[id] = status
        seenRunGenerations.remove(id)
        while (terminalInstances.size > 128) {
            val iterator = terminalInstances.keys.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    /** H8-03: visible terminal status for this instance in the current data generation. */
    private fun currentTerminalStatusLocked(id: String): TaskStatus? =
        if (instanceEpochs[id] == dataClearEpoch) terminalInstances[id] else null

    val isBusy: Boolean
        get() = _current.value?.isActive == true

    private val manualInputHoldLock = Any()
    private var manualInputHold: CompletableDeferred<Unit>? = null

    /**
     * Pauses agent step execution while the user types a command in the floating bar input.
     * The returned lambda is idempotent and resumes only this hold.
     */
    fun holdManualInput(): () -> Unit {
        val gate = CompletableDeferred<Unit>()
        val previous = synchronized(manualInputHoldLock) {
            val old = manualInputHold
            manualInputHold = gate
            old
        }
        previous?.complete(Unit)
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                synchronized(manualInputHoldLock) {
                    if (manualInputHold === gate) manualInputHold = null
                }
                gate.complete(Unit)
            }
        }
    }

    suspend fun awaitManualInputHold() {
        synchronized(manualInputHoldLock) { manualInputHold }?.await()
    }

    /**
     * Suspends the active task at the gate's next safe boundary (before a model call, action
     * dispatch or between wait slices). Pause keeps the task active and holding the execution
     * lock; it never reaches a terminal state and resumes with the same taskId.
     */
    private suspend fun awaitPauseGate() {
        pauseGate.awaitResumed()
        if (cancelRequested) throw kotlinx.coroutines.CancellationException("cancelled_by_user")
    }

    /** True while the active task (optionally the exact [taskId]) is paused. */
    fun isTaskPaused(taskId: String? = null): Boolean {
        val current = _current.value ?: return false
        if (!current.isActive || !current.paused) return false
        return taskId.isNullOrBlank() || current.id == taskId
    }

    /**
     * Pauses the exact active agent task. Returns true when the task is paused (or already paused).
     * Workflow runs are not supported yet and return false without changing state.
     */
    fun pauseActiveTask(expectedId: String? = null, source: String = "voice_pause"): Boolean {
        val target = expectedId?.takeIf { it.isNotBlank() }
        val pausedId: String = instanceBinding.withLock {
            val current = _current.value ?: return@withLock ""
            if (!current.isActive) return@withLock ""
            if (target != null && current.id != target) return@withLock ""
            // Automation/workflow runs have their own deterministic loop (pause not wired yet).
            if (current.workflowId != null) return@withLock ""
            if (cancelRequested || current.cancelReason != null) return@withLock ""
            if (current.paused) return@withLock current.id
            progressBeforePause = current.progress
            pauseGate.pause()
            _current.value = current.copy(
                paused = true,
                progress = PAUSED_PROGRESS,
            )
            current.id
        }
        if (pausedId.isEmpty()) return false
        TaskForegroundService.update(
            context, "DroidCue · 已暂停", "已暂停 · 可说继续/取消任务", ownerId = pausedId,
        )
        return true
    }

    /**
     * Resumes the exact paused active task (same taskId, same step sequence/context) and restores
     * the progress text that was visible before the pause. Returns false when not paused.
     */
    fun resumePausedTask(expectedId: String? = null, source: String = "voice_resume"): Boolean {
        val target = expectedId?.takeIf { it.isNotBlank() }
        var resumedId = ""
        var restored = "继续执行"
        instanceBinding.withLock {
            val current = _current.value ?: return@withLock
            if (!current.isActive || !current.paused) return@withLock
            if (target != null && current.id != target) return@withLock
            if (cancelRequested) return@withLock
            restored = progressBeforePause?.takeIf { it.isNotBlank() } ?: "继续执行"
            progressBeforePause = null
            pauseGate.resume()
            _current.value = current.copy(paused = false, progress = restored)
            resumedId = current.id
        }
        if (resumedId.isEmpty()) return false
        TaskForegroundService.update(
            context, "DroidCue · 正在执行", restored.take(64), ownerId = resumedId,
        )
        return true
    }

    /**
     * Terminates a paused task because a new instruction supersedes it. The task finishes with
     * CANCELLED + [PAUSED_SUPERSEDED_REASON] and its fused ContextState (last action/goal/failure)
     * stays available for the new instruction's contextual routing. Waits (bounded) until the
     * cancelled instance releases the execution gate so normal task routing can proceed.
     */
    suspend fun cancelPausedTaskForNewInstruction(
        expectedId: String,
        reason: String = PAUSED_SUPERSEDED_REASON,
        waitMs: Long = 1800L,
    ): Boolean {
        val active = _current.value
        if (active == null || active.id != expectedId || !active.isActive) return false
        cancelExact(expectedId, reason)
        val deadlineNanos = System.nanoTime() + waitMs.coerceAtLeast(0L) * 1_000_000L
        while (System.nanoTime() < deadlineNanos) {
            val cur = _current.value
            val currentActive = cur != null && cur.isActive
            if (!currentActive && !executionGate.isHeld()) return true
            if (currentActive && cur?.id != expectedId) return true
            delay(20)
        }
        val cur = _current.value
        return cur == null || cur.id != expectedId || !cur.isActive
    }

    fun submit(
        instruction: String,
        source: TaskSource,
        clientName: String? = null,
        voiceLine: VoiceLine? = null,
        workflowId: String? = null,
        workflowVersion: Int? = null,
        sessionId: String? = null,
        frozenEpoch: Long? = null,
        startGuard: (() -> String?)? = null,
        liveCommitGuard: (() -> String?)? = null,
        /** Contextual follow-up: previous task id + minimal untrusted anchor block. */
        continuedFromTaskId: String? = null,
        contextBlock: String? = null,
        contextIntent: String? = null,
        /** T1 resolver anchor passed through so execution never recomputes a different app stack. */
        resolvedPreviousPackage: String? = null,
    ): SubmitResult = submitInternal(
        instruction, source, clientName, voiceLine, workflowId, workflowVersion, sessionId,
        clearDeferredOwnerId = null,
        frozenEpoch = frozenEpoch,
        startGuard = startGuard,
        liveCommitGuard = liveCommitGuard,
        continuedFromTaskId = continuedFromTaskId,
        contextBlock = contextBlock,
        contextIntent = contextIntent,
        resolvedPreviousPackage = resolvedPreviousPackage,
    )

    /**
     * MCP-only submission entry (FR-M concurrent policy): when the device is busy an MCP task can
     * queue FIFO (default) or be rejected immediately. Other sources keep using [submit], whose
     * Busy behavior is unchanged.
     */
    fun submitMcp(
        instruction: String,
        clientName: String? = null,
        queueIfBusy: Boolean = true,
        maxDurationMs: Long? = null,
        /** M-09: idempotency key whose occupancy was reserved before this call; bound to the task. */
        idempotencyKey: String? = null,
        /** M-09: external task id preallocated by idempotency reservation (or caller). */
        preferredTaskId: String? = null,
    ): McpSubmitResult {
        // H10-01: freeze the data generation at the submission entry BEFORE any persisted workflow
        // definition can be read/preserved by this request.
        if (!attemptLoadDataEpoch()) {
            return McpSubmitResult.Error("${dataEpochUnavailableMessage()}，暂时无法接收任务")
        }
        if (dataClearFrozen) return McpSubmitResult.Error("数据正在清除，任务未启动")
        val requestEpoch = currentDataEpoch()
        startupRecoveryUnavailable()?.let { reason ->
            return McpSubmitResult.Error("启动恢复未完成，暂时无法接收任务：$reason")
        }
        val trimmed = instruction.trim()
        if (trimmed.isBlank()) return McpSubmitResult.Error("任务内容不能为空")
        retryPendingCompensations()
        if (requestEpoch != currentDataEpoch()) return McpSubmitResult.Error("数据已清除，任务未启动")
        pendingCompensationConflict(preferredTaskId, idempotencyKey)?.let { entry ->
            val taskId = preferredTaskId?.takeIf { it.isNotBlank() }
                ?: entry.externalId ?: entry.internalId
            return McpSubmitResult.PersistenceUnavailable(
                taskId,
                "启动回滚尚未完成，暂时无法接收同任务：${entry.lastError ?: "持久化不可用"}",
                compensationCancelSource(entry),
            )
        }
        val effectiveMaxDurationMs = McpAutomationBudgetPolicy.effectiveMaxDurationMs(
            sourceIsMcp = true,
            requestedMs = maxDurationMs,
        )
        // N4-H01: never call requestMcpQueueDrain() while holding queueLock; the drainer starts
        // tasks outside queueLock and may acquire the idempotency lock during admission.
        val busyBox = withDataEpoch(requestEpoch) {
            EpochValue(
                synchronized(queueLock) {
                    val blocker = busyBlockerId()
                    if (blocker != null) {
                        when (McpBusyBlockerPolicy.onBusy(blocker, queueIfBusy)) {
                            McpBusyBlockerPolicy.OnBusyAction.ENQUEUE ->
                                enqueueMcpLocked(
                                    trimmed, clientName, blocker, effectiveMaxDurationMs,
                                    preferredTaskId, idempotencyKey,
                                )
                            McpBusyBlockerPolicy.OnBusyAction.REJECT ->
                                McpSubmitResult.Busy(blocker, blocker)
                            McpBusyBlockerPolicy.OnBusyAction.START -> null
                        }
                    } else {
                        null
                    }
                }
            )
        } ?: return McpSubmitResult.Error("数据已清除，任务未启动")
        val busyNow = busyBox.value
        if (busyNow != null) {
            if (busyNow is McpSubmitResult.Queued) requestMcpQueueDrain()
            return busyNow
        }
        if (queueIfBusy && synchronized(queueLock) { !mcpQueue.isEmpty() }) {
            // Preserve FIFO fairness: let the existing queue drain first, then pick up a slot
            // behind it if the drain started a task (busy/take-over hold re-checked under lock).
            requestMcpQueueDrain()
            val queuedBox = withDataEpoch(requestEpoch) {
                EpochValue(
                    synchronized(queueLock) {
                        busyBlockerId()?.let { blocker ->
                            enqueueMcpLocked(
                                trimmed, clientName, blocker, effectiveMaxDurationMs,
                                preferredTaskId, idempotencyKey,
                            )
                        }
                    }
                )
            } ?: return McpSubmitResult.Error("数据已清除，任务未启动")
            val queuedBehind = queuedBox.value
            if (queuedBehind != null) {
                if (queuedBehind is McpSubmitResult.Queued) requestMcpQueueDrain()
                return queuedBehind
            }
        }
        return when (val result = submitInternal(
            trimmed,
            TaskSource.MCP,
            clientName = clientName,
            clearDeferredOwnerId = null,
            preferredTaskId = preferredTaskId,
            maxDurationMs = effectiveMaxDurationMs,
            idempotencyKey = idempotencyKey,
            frozenEpoch = requestEpoch,
        )) {
            is SubmitResult.Started -> McpSubmitResult.Started(result.taskId)
            is SubmitResult.Cancelled -> McpSubmitResult.Cancelled(
                result.taskId,
                result.message,
                result.cancelReason,
            )
            is SubmitResult.PersistenceUnavailable -> McpSubmitResult.PersistenceUnavailable(
                result.taskId ?: preferredTaskId,
                result.message,
                result.cancelReason,
            )
            is SubmitResult.Error -> McpSubmitResult.Error(result.message)
            is SubmitResult.Busy -> {
                if (!queueIfBusy) {
                    McpSubmitResult.Busy(result.activeTaskId, result.activeTaskId)
                } else {
                    val queuedBox = withDataEpoch(requestEpoch) {
                        EpochValue(
                            enqueueMcp(
                                trimmed, clientName, result.activeTaskId, effectiveMaxDurationMs,
                                preferredTaskId, idempotencyKey,
                            )
                        )
                    } ?: return McpSubmitResult.Error("数据已清除，任务未启动")
                    val queued = queuedBox.value
                    if (queued is McpSubmitResult.Queued) requestMcpQueueDrain()
                    queued
                }
            }
        }
    }

    /**
     * Unified, serialized idle-work dispatcher (H4/H5): pending user-appended instructions run
     * first (FIFO), then queued MCP tasks (FIFO). Never starts while a task/execution-gate owner is
     * active or while user-attention hold is active (NEEDS_USER / take_over).
     */
    fun requestMcpQueueDrain() {
        if (dataClearFrozen) {
            // H18-02: remember requests made during the freeze so a failed clear resumes drain.
            synchronized(queueLock) { drainRequestedAfterFreeze = true }
            return
        }
        synchronized(queueLock) {
            if (dataClearFrozen) {
                drainRequestedAfterFreeze = true
                return
            }
            if (drainingMcpQueue) {
                drainRequested = true
                return
            }
        }
        dispatchIdleWork()
    }

    private fun isAttentionHoldActive(): Boolean {
        if (attentionHold.isPaused()) return true
        val run = workflowRunner?.current?.value ?: return false
        // M16-02: old-generation runner state must never hold/block the cleared generation.
        if (run.dataEpoch != dataClearEpoch) return false
        if (run.isActive) return false
        val task = _current.value
        if (task != null && (task.isActive || (task.finishedAt ?: task.createdAt) > (run.finishedAt ?: run.startedAt))) {
            return false
        }
        return McpAutoDrainPolicy.requiresUserHold(
            status = run.status,
            cancelReason = run.cancelReason,
            errorCode = run.errorCode,
            pendingVerify = run.pendingVerify,
        )
    }

    private data class DeferredWork(val item: QueuedInstruction, val epoch: Long)

    /** H7-02/M5-03: an in-flight deferred item is valid only for the current clear epoch and owner. */
    private fun deferredGuardReason(work: DeferredWork): String? {
        if (work.epoch != dataClearEpoch) return "data_cleared"
        return synchronized(deferredLock) {
            when {
                work.item.ownerInstanceId in deferredRevokedOwners -> "deferred_owner_revoked"
                work.item.ownerInstanceId in deferredTerminalOwners -> "deferred_revoked"
                else -> null
            }
        }
    }

    private fun requeueDeferredIfValid(work: DeferredWork) {
        val reason = deferredGuardReason(work)
        if (reason != null) return
        synchronized(deferredLock) {
            if (work.epoch == dataClearEpoch &&
                work.item.ownerInstanceId !in deferredRevokedOwners &&
                work.item.ownerInstanceId !in deferredTerminalOwners
            ) {
                deferredInstructions.addFirst(work.item)
            }
        }
    }

    private fun dispatchIdleWork() {
        if (dataClearFrozen) return
        if (isAttentionHoldActive()) return
        synchronized(queueLock) {
            if (dataClearFrozen) return
            if (drainingMcpQueue) {
                drainRequested = true
                return
            }
            if (isAttentionHoldActive() || isBusy || executionGate.isHeld()) return
            drainingMcpQueue = true
            // M8-02: only work actually dequeued and still unprocessed counts as drain occupancy;
            // cancellation emptying the waiting queue must not leave a stale mcp_queue_drain.
            drainWorkClaimed = false
        }
        afterDrainClaimHook?.let { runCatching { it() } }
        try {
            var loop = 0
            while (loop < IDLE_DISPATCH_MAX_LOOPS) {
                loop++
                if (dataClearFrozen || isAttentionHoldActive() || isBusy || executionGate.isHeld()) break
                var next: DeferredWork? = null
                synchronized(deferredLock) {
                    while (deferredInstructions.isNotEmpty()) {
                        val candidate = deferredInstructions.removeFirst()
                        // N3-M01/H7-02: never schedule appends bound to a failed/cancelled/revoked
                        // instance or to a cleared data generation.
                        if (candidate.clearEpoch != dataClearEpoch) continue
                        if (candidate.ownerInstanceId in deferredTerminalOwners ||
                            candidate.ownerInstanceId in deferredRevokedOwners
                        ) {
                            continue
                        }
                        next = DeferredWork(candidate, candidate.clearEpoch)
                        break
                    }
                }
                if (next != null) {
                    val work = next ?: break
                    synchronized(queueLock) {
                        drainWorkClaimed = true
                        drainClaimedDeferred = work
                    }
                    afterDeferredDequeueHook?.let { runCatching { it() } }
                    if (deferredGuardReason(work) != null) {
                        synchronized(queueLock) {
                            drainWorkClaimed = false
                            drainClaimedDeferred = null
                        }
                        continue
                    }
                    val submitted = submitInternal(
                        instruction = work.item.instruction,
                        source = work.item.source,
                        clientName = work.item.clientName,
                        voiceLine = work.item.voiceLine,
                        sessionId = work.item.sessionId,
                        clearDeferredOwnerId = null,
                        startGuard = { deferredGuardReason(work) },
                        // H10-01: a dequeued deferred append keeps its enqueue generation.
                        frozenEpoch = work.epoch,
                    )
                    when (submitted) {
                        is SubmitResult.Started -> Unit
                        is SubmitResult.Cancelled -> Unit
                        is SubmitResult.Busy -> {
                            // H7-02/M5-03: requeue only while the item is still valid; a clear or
                            // explicit replacement must never put revoked work back into the queue.
                            beforeDeferredBusyRequeueHook?.let { runCatching { it() } }
                            requeueDeferredIfValid(work)
                            break
                        }
                        is SubmitResult.Error -> {
                            // H19-03: an undecided clear freeze preserves the original work item;
                            // requeueDeferredIfValid drops it only if the epoch actually advanced.
                            if (submitted.retryable) {
                                requeueDeferredIfValid(work)
                                break
                            }
                            val failureMessage = submitted.message
                            // Cleared/revoked work must not write audit history after the clear.
                            if (deferredGuardReason(work) == null) {
                                withEpochWrite(work.epoch) {
                                    runCatching {
                                        db.addAudit(
                                            AuditEntry(
                                                source = "app",
                                                actionType = "append_instruction",
                                                riskLevel = "none",
                                                decision = "failed",
                                                targetApp = "",
                                                summary = "待执行追加指令未能启动：$failureMessage".take(300),
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        is SubmitResult.PersistenceUnavailable -> {
                            val failureMessage = submitted.message
                            // Cleared/revoked work must not write audit history after the clear.
                            if (deferredGuardReason(work) == null) {
                                withEpochWrite(work.epoch) {
                                    runCatching {
                                        db.addAudit(
                                            AuditEntry(
                                                source = "app",
                                                actionType = "append_instruction",
                                                riskLevel = "none",
                                                decision = "failed",
                                                targetApp = "",
                                                summary = "待执行追加指令未能启动：$failureMessage".take(300),
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                    synchronized(queueLock) {
                        drainWorkClaimed = false
                        drainClaimedDeferred = null
                    }
                    continue
                }
                val idleCheck = {
                    !isAttentionHoldActive() && !isBusy && !executionGate.isHeld() &&
                        mcpQueue.startingTaskId() == null &&
                        synchronized(deferredLock) { deferredInstructions.isEmpty() }
                }
                // N4-H01 two-phase dequeue: queue lock is released before submitInternal (which
                // may take the idempotency lock during admission); no reverse lock order exists.
                val head = mcpQueue.takeNextForStart(idleCheck) ?: break
                synchronized(queueLock) {
                    drainWorkClaimed = true
                    drainClaimedDeferred = null
                }
                afterQueueTakeHook?.let { runCatching { it() } }
                val outcome = try {
                    when (val result = submitInternal(
                        instruction = head.instruction,
                        source = TaskSource.MCP,
                        clientName = head.clientName,
                        clearDeferredOwnerId = null,
                        preferredTaskId = head.id,
                        maxDurationMs = head.maxDurationMs,
                        idempotencyKey = head.idempotencyKey,
                        queueStartGuard = { mcpQueue.tryCommitStart(head.id) },
                        startGuard = { if (mcpQueue.isStarting(head.id)) null else "queue_revoked" },
                    )) {
                        is SubmitResult.Started -> McpQueueStart.Started(result.taskId)
                        is SubmitResult.Busy -> McpQueueStart.Busy(result.activeTaskId)
                        is SubmitResult.Cancelled -> McpQueueStart.Cancelled(
                            result.taskId,
                            result.message,
                            result.cancelReason,
                        )
                        is SubmitResult.PersistenceUnavailable -> McpQueueStart.Error(result.message)
                        is SubmitResult.Error -> if (result.retryable) {
                            McpQueueStart.Retry
                        } else {
                            McpQueueStart.Error(result.message)
                        }
                    }
                } catch (t: Throwable) {
                    McpQueueStart.Error("启动失败：${t.message ?: t.javaClass.simpleName}")
                }
                beforeCompleteStartHook?.let { runCatching { it() } }
                mcpQueue.completeStart(head, outcome)
                synchronized(queueLock) {
                    drainWorkClaimed = false
                    drainClaimedDeferred = null
                }
                when (outcome) {
                    is McpQueueStart.Started -> Unit
                    is McpQueueStart.Busy -> break
                    is McpQueueStart.Cancelled -> Unit
                    McpQueueStart.Retry -> break
                    is McpQueueStart.Error -> if (!idleCheck()) break
                }
                if (mcpQueue.isEmpty() && synchronized(deferredLock) { deferredInstructions.isEmpty() }) break
            }
        } finally {
            synchronized(queueLock) {
                drainingMcpQueue = false
                drainWorkClaimed = false
                drainClaimedDeferred = null
            }
        }
        afterDrainFinishedHook?.let { runCatching { it() } }
        val rerun = synchronized(queueLock) {
            val requested = drainRequested
            drainRequested = false
            requested
        }
        if (rerun) dispatchIdleWork()
    }

    /**
     * N3-M01/N4-H03: dispose deferred appends bound to one failed/cancelled instance. Called
     * under the instance-binding lock; only removes entries with this exact owner id.
     */
    private fun discardDeferredForInstance(instanceId: String) {
        synchronized(deferredLock) {
            deferredTerminalOwners.add(instanceId)
            while (deferredTerminalOwners.size > DEFERRED_TERMINAL_OWNER_LIMIT) {
                val iterator = deferredTerminalOwners.iterator()
                if (!iterator.hasNext()) break
                iterator.next()
                iterator.remove()
            }
            deferredRevokedOwners.add(instanceId)
            pruneRevokedOwnersLocked()
            val iterator = deferredInstructions.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().ownerInstanceId == instanceId) iterator.remove()
            }
        }
    }

    private fun hasDeferredInstructions(): Boolean = synchronized(deferredLock) { deferredInstructions.isNotEmpty() }

    private fun clearUserAttentionHold() {
        attentionHold.clearHold()
    }

    /** Caller MUST hold [queueLock] (M5-02 queue/FIFO admission decision). */
    private fun busyBlockerId(): String? {
        val active = _current.value
        return McpBusyBlockerPolicy.resolveBlocker(
            activeTaskId = active?.id,
            taskActive = active?.isActive == true,
            executionGateHeld = executionGate.isHeld(),
            executionGateOwner = executionGate.owner,
            attentionHoldActive = isAttentionHoldActive(),
            userHoldTaskId = attentionHold.heldTaskId(),
            hasDeferredInstructions = hasDeferredInstructions(),
            startingTaskId = mcpQueue.startingTaskId(),
            queuedHeadId = mcpQueue.head()?.id,
            drainInProgress = drainingMcpQueue && when {
                !drainWorkClaimed -> false
                drainClaimedDeferred != null -> deferredGuardReason(drainClaimedDeferred!!) == null
                else -> mcpQueue.hasLiveWork()
            },
        )
    }

    private fun enqueueMcp(
        instruction: String,
        clientName: String?,
        activeTaskId: String,
        maxDurationMs: Long?,
        preferredTaskId: String? = null,
        idempotencyKey: String? = null,
    ): McpSubmitResult =
        synchronized(queueLock) {
            enqueueMcpLocked(
                instruction, clientName, activeTaskId, maxDurationMs,
                preferredTaskId, idempotencyKey,
            )
        }

    private fun enqueueMcpLocked(
        instruction: String,
        clientName: String?,
        activeTaskId: String,
        maxDurationMs: Long?,
        preferredTaskId: String? = null,
        idempotencyKey: String? = null,
    ): McpSubmitResult {
        val limit = McpQueuePolicy.effectiveLimit(settingsStore.state.value.mcpQueueLimit)
        if (limit <= 0) return McpSubmitResult.Busy(activeTaskId)
        val task = QueuedMcpTask(
            id = preferredTaskId?.takeIf { it.isNotBlank() } ?: newId("t"),
            instruction = instruction,
            clientName = clientName,
            submittedAt = System.currentTimeMillis(),
            maxDurationMs = McpAutomationBudgetPolicy.queuedTaskMaxDurationMs(maxDurationMs),
            idempotencyKey = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() },
        )
        return when (val admission = McpQueuePolicy.admit(mcpQueue, task, limit, activeTaskId)) {
            is McpQueueAdmission.Queued -> McpSubmitResult.Queued(admission.taskId, admission.position)
            is McpQueueAdmission.Busy -> McpSubmitResult.Busy(admission.activeTaskId)
            is McpQueueAdmission.QueueFull -> McpSubmitResult.QueueFull(admission.limit)
        }
    }

    /**
     * H8-01/H8-03: dispose an abandoned pre-start admission under the data write barrier.
     * A cancellation accepted while exiting wins and keeps the CANCELLED row/alias; clear/replacement
     * sources roll back only inside the still-current data generation. Rollback failures keep a
     * visible failed ticket and return an explicit PersistenceUnavailable result for compensation.
     */
    private fun settleAbandonedStart(
        id: String,
        preparedExit: StartTicketExit,
        receipt: TaskStartAdmission.Receipt?,
        epoch: Long?,
        publicId: String,
        instructionForCompensation: String? = null,
        failureMessage: String? = null,
        fallback: () -> SubmitResult,
    ): SubmitResult {
        testCrashPoint("before_exit_compensation")
        beforeAbandonStartRollbackHook?.let { runCatching { it() } }
        var exit = preparedExit
        while (true) {
            if (!awaitDataClearSettledInternal()) {
                return SubmitResult.PersistenceUnavailable(
                    failureMessage ?: "数据清除状态不可用，启动结果尚未确认",
                    publicId,
                    cancelReason = if (preparedExit.cancelled && !preparedExit.discardHistory) {
                        preparedExit.source ?: "cancelled_before_start"
                    } else {
                        null
                    },
                )
            }
            afterSettleBeforeWriteLockHook?.let { runCatching { it() } }
            var retryFreeze = false
            synchronized(dataWriteLock) {
            if (clearFrozenForCaller()) {
                retryFreeze = true
                return@synchronized
            }
            exit = instanceBinding.withLock { refreshPendingStartExitLocked(id, preparedExit) }
            instanceBinding.finish(id) {
                if (_current.value?.id == id) _current.value = null
                if (record?.id == id) record = null
            }
            if (!dataEpochLoaded) {
                return SubmitResult.PersistenceUnavailable(
                    "数据代次不可用，启动结果尚未确认",
                    publicId,
                    cancelReason = if (exit.cancelled && !exit.discardHistory) {
                        exit.source ?: "cancelled_before_start"
                    } else {
                        null
                    },
                )
            }
            val epochCurrent = epoch != null && epoch == dataClearEpoch
            val discardCleared = exit.source == "data_cleared" || exit.source == "queue_revoked"
            val keepCancelledHistory = exit.cancelled && !exit.discardHistory
            val touchIdempotency = !(exit.discardHistory && discardCleared)
            var compensationError: Throwable? = null
            if (!epochCurrent) {
                // Confirmed clear-all-data advanced the generation: its rows are gone, never write
                // compensation mutations for the old generation or keep an obsolete pending ticket.
                instanceBinding.withLock { removePendingStartLocked(id) }
            } else {
                val needCleanup = keepCancelledHistory || receipt != null
                val atomicEpoch = epoch!!
                val mode = if (keepCancelledHistory) CompensationMode.FINALIZE_CANCEL
                           else CompensationMode.ROLLBACK_PRE_START
                // M10-02: persist the compensation intent BEFORE attempting cleanup so a crash
                // mid-rollback is resumed idempotently after process/SQLite restart.
                if (needCleanup) {
                    val pendingSnapshot = instanceBinding.withLock { pendingStarts[id] }
                    val draft = PendingCompensation(
                        internalId = id,
                        externalId = pendingSnapshot?.externalId ?: receipt?.externalId,
                        queueId = pendingSnapshot?.queueId,
                        instruction = pendingSnapshot?.instruction
                            ?: instructionForCompensation.orEmpty(),
                        receipt = receipt,
                        touchIdempotency = touchIdempotency,
                        mode = mode,
                        epoch = atomicEpoch,
                        cancelSource = exit.source ?: "cancelled_before_start",
                        lastError = null,
                    )
                    val intentError = persistCompensationIntentLocked(draft)
                    if (intentError != null) {
                        val intentMessage = compensationIntentErrorMessage(intentError)
                        var persistedMessage = intentMessage
                        if (keepCancelledHistory) {
                            val source = exit.source ?: "cancelled_before_start"
                            // H12-02/H12-03/M17-02: keep reconstructible journal protection while
                            // the FINALIZE_CANCEL compensation intent is not yet durable.
                            val err = retainCancelProtectionForFailedCompensationLocked(
                                draft.copy(cancelSource = source),
                            )
                            err?.let { detail ->
                                persistedMessage = listOfNotNull(
                                    persistedMessage.takeIf { it.isNotBlank() },
                                    detail,
                                ).joinToString("；")
                            }
                        }
                        val compensation = draft.copy(lastError = persistedMessage)
                        // M10-02 residual: no destructive cleanup before the intent is durable;
                        // keep a fail-closed visible ticket and the persisted admission facts intact.
                        instanceBinding.withLock { installPendingCompensationLocked(compensation) }
                        val prefix = if (keepCancelledHistory) {
                            "任务已在启动前取消"
                        } else {
                            failureMessage ?: "任务未启动"
                        }
                        return SubmitResult.PersistenceUnavailable(
                            "$prefix，$persistedMessage",
                            publicId,
                            cancelReason = if (keepCancelledHistory) {
                                exit.source ?: "cancelled_before_start"
                            } else {
                                null
                            },
                        )
                    }
                    afterCompensationIntentPersistHook?.invoke(id)
                }
                if (keepCancelledHistory) {
                    compensationError = abandonCancelledAdmissionUnlocked(
                        receipt,
                        id,
                        exit.source ?: "cancelled_before_start",
                        epoch,
                        instruction = pendingStarts[id]?.instruction
                            ?: instructionForCompensation,
                    )
                    if (compensationError == null) {
                        clearPersistedCompensationLocked(id)
                        clearCancelProtectionEntryAndJournal(id)
                        instanceBinding.withLock {
                            removePendingStartLocked(id)
                            markTerminalInstanceLocked(id, TaskStatus.CANCELLED)
                        }
                    }
                } else if (receipt != null) {
                    compensationError = runCatching {
                        taskAdmission.rollback(
                            receipt,
                            touchIdempotency = touchIdempotency,
                            guard = admissionWriteGuard(atomicEpoch, rejectFrozen = false),
                        )
                    }.exceptionOrNull()
                    if (compensationError == null) {
                        clearPersistedCompensationLocked(id)
                        instanceBinding.withLock { removePendingStartLocked(id) }
                    }
                } else {
                    instanceBinding.withLock { removePendingStartLocked(id) }
                }
            }
            if (compensationError != null) {
                val error = compensationError!!
                val pendingSnapshot = instanceBinding.withLock { pendingStarts[id] }
                val detail = error.message ?: error.javaClass.simpleName
                val prefix = when {
                    keepCancelledHistory -> "任务已在启动前取消，但持久化清理未完成"
                    else -> failureMessage ?: "任务未启动，持久化回滚未完成"
                }
                val compensation = PendingCompensation(
                    internalId = id,
                    externalId = pendingSnapshot?.externalId ?: receipt?.externalId,
                    queueId = pendingSnapshot?.queueId,
                    instruction = pendingSnapshot?.instruction
                        ?: instructionForCompensation.orEmpty(),
                    receipt = receipt,
                    touchIdempotency = touchIdempotency,
                    mode = if (keepCancelledHistory) CompensationMode.FINALIZE_CANCEL
                           else CompensationMode.ROLLBACK_PRE_START,
                    epoch = epoch ?: dataClearEpoch,
                    cancelSource = exit.source ?: "cancelled_before_start",
                    lastError = detail,
                )
                val persistError = instanceBinding.withLock {
                    registerPendingCompensationLocked(compensation)
                }
                val suffix = if (persistError != null) {
                    "；${compensationIntentErrorMessage(persistError)}"
                } else {
                    ""
                }
                return SubmitResult.PersistenceUnavailable(
                    "$prefix：$detail$suffix",
                    publicId,
                    cancelReason = if (keepCancelledHistory) {
                        exit.source ?: "cancelled_before_start"
                    } else {
                        null
                    },
                )
            }
            } // synchronized(dataWriteLock)
            if (retryFreeze) continue
            break
        }
        return when {
            exit.cancelled && !exit.discardHistory -> SubmitResult.Cancelled(
                publicId,
                "任务已在启动前取消",
                exit.source ?: "cancelled_before_start",
            )
            exit.cancelled -> SubmitResult.Error(
                when (exit.source) {
                    "data_cleared" -> "数据已清除，任务未启动"
                    "live_session_revoked" -> "实时指令已结束，任务未启动"
                    else -> "任务已在启动前取消"
                }
            )
            else -> fallback()
        }
    }

    private fun submitInternal(
        instruction: String,
        source: TaskSource,
        clientName: String? = null,
        voiceLine: VoiceLine? = null,
        workflowId: String? = null,
        workflowVersion: Int? = null,
        sessionId: String? = null,
        preferredTaskId: String? = null,
        maxDurationMs: Long? = null,
        idempotencyKey: String? = null,
        clearDeferredOwnerId: String? = null,
        queueStartGuard: (() -> Boolean)? = null,
        /** H7-02/H6-01: late revocation check (data clear generation / dequeued item identity). */
        startGuard: (() -> String?)? = null,
        /** H10-01: generation frozen by the submission entry before reading workflow definitions. */
        frozenEpoch: Long? = null,
        /** H16-04: live-instruction session guard evaluated inside the admission write barrier. */
        liveCommitGuard: (() -> String?)? = null,
        continuedFromTaskId: String? = null,
        contextBlock: String? = null,
        contextIntent: String? = null,
        /** T1 resolver anchor passed through so execution never recomputes a different app stack. */
        resolvedPreviousPackage: String? = null,
    ): SubmitResult {
        // H10-01: freeze the data generation BEFORE reading any persisted workflow definition and
        // never re-acquire it in later stages (pending ticket/admission/runner/first publish).
        if (!attemptLoadDataEpoch()) {
            return SubmitResult.Error("${dataEpochUnavailableMessage()}，任务未启动", retryable = true)
        }
        if (dataClearFrozen) return SubmitResult.Error("数据正在清除，任务未启动", retryable = true)
        val startEpoch = frozenEpoch ?: currentDataEpoch()
        val trimmed = instruction.trim()
        if (trimmed.isBlank()) return SubmitResult.Error("任务内容不能为空")
        if (startEpoch != currentDataEpoch()) return SubmitResult.Error("数据已清除，任务未启动")
        retryPendingCompensations()
        pendingCompensationConflict(preferredTaskId, idempotencyKey)?.let { entry ->
            val publicId = preferredTaskId?.takeIf { it.isNotBlank() }
                ?: entry.externalId ?: entry.internalId
            return SubmitResult.PersistenceUnavailable(
                "启动回滚尚未完成，暂时无法接收同任务：${entry.lastError ?: "持久化不可用"}",
                publicId,
                compensationCancelSource(entry),
            )
        }
        val existing = _current.value
        if (existing != null && existing.isActive) {
            return SubmitResult.Busy(existing.id)
        }
        // M5-03: deferred append cleanup happens only AFTER this submission acquires the execution
        // right and is committed to start (inside instanceBinding.start / onState). Busy/error
        // paths must never clear another instance's already-accepted appends.
        // H3: a user-attention hold (NEEDS_USER / take-over) must not be cleared or bypassed by a
        // queued/direct MCP submission. Non-MCP explicit submissions keep their legacy behavior.
        val attentionHoldBlocker = if (
            McpBusyBlockerPolicy.rejectsMcpStartForAttentionHold(source == TaskSource.MCP, isAttentionHoldActive())
        ) {
            attentionHold.heldTaskId() ?: "needs_user"
        } else {
            null
        }
        if (attentionHoldBlocker != null) return SubmitResult.Busy(attentionHoldBlocker)
        val externalId = preferredTaskId?.takeIf { it.isNotBlank() }
            ?: if (source == TaskSource.MCP) newId("t") else null
        val automationMaxDurationMs = McpAutomationBudgetPolicy.effectiveMaxDurationMs(
            sourceIsMcp = source == TaskSource.MCP,
            requestedMs = maxDurationMs,
        )
        if (workflowId == null) {
            // H10-01/H19-09: read workflow definitions only while the frozen epoch still owns the
            // store; storage exceptions converge to a structured SubmitResult.Error instead of
            // propagating through Compose/UI thread callers.
            val workflowsResult = runCatching {
                withDataEpoch(startEpoch) {
                    val list = db.readWorkflowList()
                    if (list.error != null) throw list.error
                    if (list.corruptedIds.isNotEmpty()) {
                        throw IllegalStateException("自动化流程数据损坏")
                    }
                    list.workflows
                }
            }
            workflowsResult.exceptionOrNull()?.let { error ->
                return SubmitResult.Error(
                    "读取自动化流程失败：${error.message ?: error.javaClass.simpleName}，任务未启动",
                )
            }
            val workflows = workflowsResult.getOrNull()
                ?: return SubmitResult.Error("数据已清除，任务未启动")
            val resolution = AutomationCommandResolver.resolve(trimmed, workflows)
            // H10-01 test hook: exact window after definition resolution, before pending registration.
            beforePendingStartRegisterHook?.let { runCatching { it() } }
            if (startEpoch != currentDataEpoch()) return SubmitResult.Error("数据已清除，任务未启动")
            when (resolution) {
                is AutomationResolution.Run -> {
                    val started = submitAutomation(
                        workflow = resolution.workflow,
                        instruction = trimmed,
                        source = source,
                        clientName = clientName,
                        voiceLine = voiceLine,
                        sessionId = sessionId,
                        maxDurationMs = automationMaxDurationMs,
                        externalId = if (source == TaskSource.MCP) externalId else null,
                        idempotencyKey = idempotencyKey,
                        clearDeferredOwnerId = clearDeferredOwnerId,
                        queueStartGuard = queueStartGuard,
                        startGuard = startGuard,
                        liveCommitGuard = liveCommitGuard,
                        startEpoch = startEpoch,
                    )
                    // M9: MCP automation keeps a stable external task id; the alias/initial record/
                    // idempotency binding were persisted in admission BEFORE the workflow starts.
                    return if (source == TaskSource.MCP && externalId != null) {
                        when (started) {
                            is SubmitResult.Started -> SubmitResult.Started(externalId)
                            is SubmitResult.Cancelled -> SubmitResult.Cancelled(
                                externalId,
                                started.message,
                                started.cancelReason,
                            )
                            else -> started
                        }
                    } else {
                        started
                    }
                }
                is AutomationResolution.Error -> return SubmitResult.Error(resolution.message)
                AutomationResolution.None -> Unit
            }
        }
        val id = externalId ?: newId("t")
        if (!executionGate.tryAcquire("task:$id")) {
            return SubmitResult.Busy(executionGate.owner.orEmpty())
        }
        if (McpBusyBlockerPolicy.rejectsMcpStartForAttentionHold(
                source == TaskSource.MCP,
                isAttentionHoldActive(),
            )
        ) {
            executionGate.release("task:$id")
            return SubmitResult.Busy(attentionHold.heldTaskId() ?: "needs_user")
        }
        executionGate.registerProcessTask(id)
        val now = System.currentTimeMillis()
        val firstLine = voiceLine ?: if (source == TaskSource.VOICE) VoiceLine(trimmed, "instruction") else null
        val initial = ActiveTaskState(
            id = id,
            instruction = trimmed,
            source = source,
            clientName = clientName,
            status = TaskStatus.RUNNING,
            progress = "准备执行",
            voiceTranscripts = if (firstLine != null) listOf(firstLine) else emptyList(),
            createdAt = now,
            startedAt = now,
            workflowId = workflowId,
            workflowVersion = workflowVersion,
            sessionId = sessionId,
            maxDurationMs = maxDurationMs,
            dataEpoch = startEpoch,
            continuedFromTaskId = continuedFromTaskId,
            contextIntent = contextIntent,
        )
        val rec = TaskRecord(
            id = id,
            source = source.wire,
            instruction = trimmed,
            voiceTranscripts = initial.voiceTranscripts,
            status = TaskStatus.RUNNING,
            createdAt = now,
            startedAt = now,
            clientName = clientName,
            workflowId = workflowId,
            workflowVersion = workflowVersion,
            sessionId = sessionId,
            continuedFromTaskId = continuedFromTaskId,
        )
        // H6-02: register per-instance start admission BEFORE the DB pre-publish window; a cancel
        // arriving while admission persists can revoke this exact ticket and mark the row CANCELLED.
        // H7-02/H6-01: a dequeued item that is already invalid (cleared/replaced) must not even
        // register a new ticket or write any task/alias row. H10-01: the ticket carries the frozen
        // submission generation, never a re-read epoch.
        var startGuardRejected: String? = null
        val pendingToken = instanceBinding.withLock {
            if (startEpoch != currentDataEpoch()) {
                -1L
            } else {
                val guard = startGuard?.invoke()
                startGuardRejected = guard
                if (guard != null) {
                    -1L
                } else {
                    beginPendingStartLocked(
                        internalId = id,
                        externalId = if (source == TaskSource.MCP) id else externalId,
                        queueId = null,
                        instruction = trimmed,
                        epoch = startEpoch,
                    )
                }
            }
        }
        if (pendingToken < 0L) {
            executionGate.release("task:$id")
            return SubmitResult.Error(
                when {
                    startEpoch != currentDataEpoch() || startGuardRejected == "data_cleared" ->
                        "数据已清除，任务未启动"
                    startGuardRejected == "live_session_revoked" ->
                        "实时指令已结束，任务未启动"
                    else -> "任务已在启动前取消"
                }
            )
        }
        beforeAdmissionPersistHook?.let { runCatching { it() } }
        testCrashPoint("before_admission_save")
        // N3-H01/M-09: persist the initial task record and idempotency binding BEFORE publishing
        // state or launching the Agent task. Any failure rolls back gate/admission cleanly.
        val admissionExternalId = if (source == TaskSource.MCP) id else externalId
        // H10-03: ALWAYS capture the partial receipt and delegate all rollback/cancel decisions to
        // the unified exit coordinator under dataWriteLock (never roll back internally before the
        // cancellation decision can see the still-persisted row/alias).
        var admissionPartialReceipt: TaskStartAdmission.Receipt? = null
        val admissionReceipt = try {
            taskAdmission.admit(
                record = rec,
                externalId = admissionExternalId,
                internalId = id,
                idempotencyKey = idempotencyKey,
                now = now,
                onAdmissionFailure = { _, partial ->
                    admissionPartialReceipt = partial
                    true
                },
                guard = admissionWriteGuard(startEpoch, liveCommitGuard),
                beforeIdempotencyBind = {
                    beforeIdempotencyBindHook?.let { runCatching { it() } }
                    testCrashPoint("before_idempotency_bind")
                },
            )
        } catch (e: Throwable) {
            if (e is SimulatedProcessCrash) throw e
            val inProgress = e is DataClearInProgressException
            val guardReason = when (e) {
                is LiveInstructionRevokedException -> e.reason
                is DataGenerationClearedException -> "data_cleared"
                is DataClearInProgressException -> null
                else -> startGuard?.invoke()
            }
            val exit = instanceBinding.withLock {
                preparePendingStartExitLocked(id, pendingToken, guardReason)
            }
            val rollbackFailed = e as? AdmissionRollbackFailedException
            val preserved = admissionPartialReceipt ?: rollbackFailed?.receipt
            val original = rollbackFailed?.original ?: e
            val baseMessage = if (inProgress) {
                "数据正在清除，任务未启动"
            } else {
                "保存任务失败：${original.message ?: "未知错误"}"
            }
            val result = settleAbandonedStart(
                id = id,
                preparedExit = exit,
                receipt = preserved,
                epoch = startEpoch,
                publicId = id,
                failureMessage = "保存任务失败且持久化回滚未完成",
            ) { SubmitResult.Error(baseMessage, retryable = inProgress) }
            executionGate.release("task:$id")
            // N3-H01: idempotency occupancy is released ONLY by McpIdempotencyStore.runReserved
            // after the final submit result is known (Busy->queue keeps the occupancy).
            return result
        }
        beforeStartCommitHook?.let { runCatching { it() } }
        testCrashPoint("before_start_commit")
        // H5-03/H6-01/H6-02: final commit and publish are atomic under the instance-binding lock;
        // missing/mismatched/cancelled pending tickets are rejected before any state or action.
        // H18-01: the final commit is also serialized with the clear-all-data write barrier and
        // waits for an in-progress clear to settle (clear failure -> continue; cleared -> abort).
        var commitExit: StartTicketExit? = null
        var committed = false
        while (true) {
            if (!awaitDataClearSettledInternal()) {
                executionGate.release("task:$id")
                return SubmitResult.Error("数据清除状态不可用，任务未启动", retryable = true)
            }
            afterSettleBeforeWriteLockHook?.let { runCatching { it() } }
            var retryCommit = false
            synchronized(dataWriteLock) {
                if (clearFrozenForCaller()) {
                    retryCommit = true
                    return@synchronized
                }
                committed = instanceBinding.withLock {
                    val guardNow = startGuard?.invoke()
                    val queueOk = queueStartGuard?.invoke() ?: true
                    val pending = pendingStarts[id]
                    val valid = pending != null && pending.token == pendingToken && !pending.cancelled &&
                        pending.epoch == dataClearEpoch && startEpoch == dataClearEpoch && !pending.exiting &&
                        !revokedPendingStarts.containsKey(id) && guardNow == null && queueOk
                    if (!valid) {
                        val guardReason = if (startEpoch != dataClearEpoch) "data_cleared"
                            else startGuard?.invoke() ?: guardNow
                            ?: if (!queueOk) (pending?.cancelSource ?: "queue_revoked") else null
                        commitExit = preparePendingStartExitLocked(id, pendingToken, guardReason)
                        false
                    } else {
                        instanceBinding.start(id) {
                            if (clearDeferredOwnerId != null) clearDeferredForInstance(clearDeferredOwnerId)
                            synchronized(stepsLock) {
                                steps.clear()
                                voiceLines.clear()
                                if (firstLine != null) voiceLines += firstLine
                            }
                            cancelRequested = false
                            cancelReason = null
                            taskHandling = "ai"
                            pauseGate.reset()
                            progressBeforePause = null
                            if (source != TaskSource.MCP) clearUserAttentionHold() else attentionHold.invalidateTerminalTokens()
                            runJob = null
                            runJobOwnerId = null
                            record = rec
                            _current.value = initial
                            removePendingStartLocked(id)
                        }
                        true
                    }
                }
            }
            if (!retryCommit) break
        }
        if (!committed) {
            val exit = commitExit ?: StartTicketExit(true, "cancelled_before_start", false)
            val result = settleAbandonedStart(
                id = id,
                preparedExit = exit,
                receipt = admissionReceipt,
                epoch = startEpoch,
                publicId = id,
            ) { SubmitResult.Error("任务已在启动前取消") }
            executionGate.release("task:$id")
            return result
        }
        try {
            // H18-01: actual launch permission is taken under the same clear barrier; a clear
            // that began while the final commit was settling must never start the service/job.
            var launchAllowed = false
            while (true) {
                if (!awaitDataClearSettledInternal()) break
                afterSettleBeforeWriteLockHook?.let { runCatching { it() } }
                var retryLaunch = false
                synchronized(dataWriteLock) {
                    if (clearFrozenForCaller()) {
                        retryLaunch = true
                        return@synchronized
                    }
                    if (dataEpochLoaded && startEpoch == dataClearEpoch) {
                        TaskForegroundService.start(context, "DroidCue · 正在执行", trimmed.take(48), ownerId = id)
                        launchAllowed = true
                    }
                }
                if (!retryLaunch) break
            }
            if (!launchAllowed) {
                instanceBinding.finish(id) {
                    if (_current.value?.id == id) _current.value = null
                    if (record?.id == id) record = null
                    if (runJobOwnerId == id) {
                        runJob = null
                        runJobOwnerId = null
                    }
                }
                executionGate.release("task:$id")
                return if (!dataEpochLoaded) {
                    SubmitResult.Error("数据代次不可用，任务未启动", retryable = true)
                } else if (startEpoch != dataClearEpoch) {
                    SubmitResult.Error("数据已清除，任务未启动")
                } else {
                    SubmitResult.Error("数据正在清除，任务未启动", retryable = true)
                }
            }
            val startedJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                runTask(
                    id = id,
                    instruction = trimmed,
                    source = source,
                    maxDurationMs = maxDurationMs,
                    epoch = startEpoch,
                    sessionId = sessionId,
                    continuedFromTaskId = continuedFromTaskId,
                    contextBlock = contextBlock,
                    contextIntent = contextIntent,
                    resolvedPreviousPackage = resolvedPreviousPackage,
                )
            }
            instanceBinding.withLock {
                if (instanceBinding.activeTaskId() == id) {
                    instanceBinding.attachJob(id, startedJob)
                    val latest = _current.value
                    if (latest != null && latest.id == id && latest.isActive) {
                        runJob = startedJob
                        runJobOwnerId = id
                    }
                }
            }
        } catch (e: Throwable) {
            val cancelledDuringLaunch = instanceBinding.withLock { cancelRequested }
            instanceBinding.finish(id) {
                _current.value = null
                record = null
                if (runJobOwnerId == id) {
                    runJob = null
                    runJobOwnerId = null
                }
            }
            val currentGeneration = startEpoch == dataClearEpoch
            if (cancelledDuringLaunch && !currentGeneration) {
                executionGate.release("task:$id")
                return SubmitResult.Error("数据已清除，任务未启动")
            }
            if (cancelledDuringLaunch) {
                val cancelSource = cancelReason ?: "cancelled_before_start"
                var cleanupError: Throwable? = null
                var cancelledFailureMessage: String? = null
                synchronized(dataWriteLock) {
                    val draft = PendingCompensation(
                        internalId = id,
                        externalId = admissionReceipt.externalId,
                        queueId = null,
                        instruction = trimmed,
                        receipt = admissionReceipt,
                        touchIdempotency = true,
                        mode = CompensationMode.FINALIZE_CANCEL,
                        epoch = startEpoch,
                        cancelSource = cancelSource,
                        lastError = null,
                    )
                    val intentError = if (currentGeneration) {
                        persistCompensationIntentLocked(draft)
                    } else {
                        null
                    }
                    if (intentError != null) {
                        var cancelledMessage = compensationIntentErrorMessage(intentError)
                        if (currentGeneration) {
                            val err = retainCancelProtectionForFailedCompensationLocked(draft)
                            err?.let { detail ->
                                cancelledMessage = listOfNotNull(
                                    cancelledMessage.takeIf { it.isNotBlank() },
                                    detail,
                                ).joinToString("；")
                            }
                        }
                        val compensation = draft.copy(lastError = cancelledMessage)
                        instanceBinding.withLock { installPendingCompensationLocked(compensation) }
                        cleanupError = intentError
                        cancelledFailureMessage = "任务已在启动前取消，$cancelledMessage"
                    } else {
                        if (currentGeneration) afterCompensationIntentPersistHook?.invoke(id)
                        cleanupError = abandonCancelledAdmissionUnlocked(
                            admissionReceipt, id, cancelSource, startEpoch,
                            instruction = trimmed,
                            externalId = admissionReceipt.externalId,
                        )
                        if (cleanupError == null) {
                            if (currentGeneration) {
                                clearPersistedCompensationLocked(id)
                                clearCancelProtectionEntryAndJournal(id)
                            }
                            instanceBinding.withLock { markTerminalInstanceLocked(id, TaskStatus.CANCELLED) }
                        } else {
                            val error = cleanupError!!
                            val detail = error.message ?: error.javaClass.simpleName
                            val compensation = draft.copy(lastError = detail)
                            val persistError = instanceBinding.withLock {
                                registerPendingCompensationLocked(compensation)
                            }
                            val suffix = if (persistError != null) {
                                "；${compensationIntentErrorMessage(persistError)}"
                            } else {
                                ""
                            }
                            cancelledFailureMessage =
                                "任务已在启动前取消，但持久化清理未完成：$detail$suffix"
                        }
                    }
                }
                executionGate.release("task:$id")
                val error = cleanupError
                return if (error == null) {
                    SubmitResult.Cancelled(id, "任务已在启动前取消", cancelSource)
                } else {
                    SubmitResult.PersistenceUnavailable(
                        cancelledFailureMessage ?: "任务已在启动前取消，但持久化清理未完成：${error.message ?: error.javaClass.simpleName}",
                        id,
                        cancelReason = cancelSource,
                    )
                }
            }
            var rollbackError: Throwable? = null
            var intentPersistError: Throwable? = null
            var rollbackFailureMessage: String? = null
            if (currentGeneration) {
                synchronized(dataWriteLock) {
                    val draft = PendingCompensation(
                        internalId = id,
                        externalId = admissionReceipt.externalId,
                        queueId = null,
                        instruction = trimmed,
                        receipt = admissionReceipt,
                        touchIdempotency = true,
                        mode = CompensationMode.ROLLBACK_PRE_START,
                        epoch = startEpoch,
                        lastError = null,
                    )
                    val persistError = persistCompensationIntentLocked(draft)
                    if (persistError != null) {
                        intentPersistError = persistError
                        val intentMessage = compensationIntentErrorMessage(persistError)
                        val compensation = draft.copy(lastError = intentMessage)
                        instanceBinding.withLock { installPendingCompensationLocked(compensation) }
                        rollbackFailureMessage = "启动任务失败且$intentMessage"
                    } else {
                        afterCompensationIntentPersistHook?.invoke(id)
                        rollbackError = runCatching {
                            taskAdmission.rollback(admissionReceipt, guard = admissionWriteGuard(startEpoch))
                        }.exceptionOrNull()
                        if (rollbackError == null) {
                            clearPersistedCompensationLocked(id)
                        } else {
                            val error = rollbackError!!
                            val detail = error.message ?: error.javaClass.simpleName
                            val compensation = draft.copy(lastError = detail)
                            val updateError = instanceBinding.withLock {
                                registerPendingCompensationLocked(compensation)
                            }
                            val suffix = if (updateError != null) {
                                "；${compensationIntentErrorMessage(updateError)}"
                            } else {
                                ""
                            }
                            rollbackFailureMessage = "启动任务失败且持久化回滚未完成：$detail$suffix"
                        }
                    }
                }
            }
            executionGate.release("task:$id")
            val intentFailure = intentPersistError
            val rollbackFailure = rollbackError
            return when {
                intentFailure != null -> SubmitResult.PersistenceUnavailable(
                    rollbackFailureMessage
                        ?: "启动任务失败且${compensationIntentErrorMessage(intentFailure)}",
                    id,
                )
                rollbackFailure != null -> SubmitResult.PersistenceUnavailable(
                    rollbackFailureMessage
                        ?: "启动任务失败且持久化回滚未完成：${rollbackFailure.message ?: rollbackFailure.javaClass.simpleName}",
                    id,
                )
                else -> SubmitResult.Error("启动任务失败：${e.message ?: "未知错误"}")
            }
        }
        return SubmitResult.Started(id)
    }

    private fun submitAutomation(
        workflow: WorkflowDefinition,
        instruction: String,
        source: TaskSource,
        clientName: String?,
        voiceLine: VoiceLine?,
        sessionId: String?,
        maxDurationMs: Long? = null,
        externalId: String? = null,
        idempotencyKey: String? = null,
        clearDeferredOwnerId: String? = null,
        queueStartGuard: (() -> Boolean)? = null,
        /** H7-02/H6-01: late revocation check (data clear generation / dequeued item identity). */
        startGuard: (() -> String?)? = null,
        /** H16-04: live-instruction session guard evaluated inside the admission write barrier. */
        liveCommitGuard: (() -> String?)? = null,
        /** H10-01: generation frozen before reading the persisted workflow definition. */
        startEpoch: Long,
    ): SubmitResult {
        val runner = workflowRunner ?: return SubmitResult.Error("自动化执行器不可用")
        if (!attemptLoadDataEpoch()) return SubmitResult.Error("数据代次不可用，任务未启动", retryable = true)
        if (dataClearFrozen) return SubmitResult.Error("数据正在清除，任务未启动", retryable = true)
        if (startEpoch != currentDataEpoch()) return SubmitResult.Error("数据已清除，任务未启动")
        fun currentBlocker(): String? = if (McpBusyBlockerPolicy.rejectsMcpStartForAttentionHold(
                source == TaskSource.MCP,
                isAttentionHoldActive(),
            )
        ) {
            attentionHold.heldTaskId() ?: "needs_user"
        } else {
            null
        }
        currentBlocker()?.let { return SubmitResult.Busy(it) }
        val now = System.currentTimeMillis()
        val planTotal = workflow.countSteps().takeIf { it > 0 }
        val internalRunId = newId("r")
        val firstLine = voiceLine ?: if (source == TaskSource.VOICE) {
            VoiceLine(instruction, "instruction")
        } else {
            null
        }
        val initialVoice = if (firstLine != null) listOf(firstLine) else emptyList()
        val initialRecord = TaskRecord(
            id = internalRunId,
            source = source.wire,
            instruction = instruction,
            voiceTranscripts = initialVoice,
            status = TaskStatus.RUNNING,
            createdAt = now,
            startedAt = now,
            clientName = clientName,
            workflowId = workflow.id,
            workflowVersion = workflow.version,
            handling = "workflow",
            sessionId = sessionId,
        )
        // H5-03/H6-01: register the exact STARTING ticket before persistence; cancellation and
        // final commit/republication share the instance-binding lock.
        // H7-02/H6-01: an already-revoked drained item never registers a ticket or writes rows.
        // H10-01: the ticket carries the frozen submission generation, never a re-read epoch.
        var startGuardRejected: String? = null
        val pendingToken = instanceBinding.withLock {
            if (startEpoch != currentDataEpoch()) {
                -1L
            } else {
                val guard = startGuard?.invoke()
                startGuardRejected = guard
                if (guard != null) {
                    -1L
                } else {
                    beginPendingStartLocked(
                        internalId = internalRunId,
                        externalId = if (source == TaskSource.MCP) externalId else null,
                        queueId = if (queueStartGuard != null) externalId else null,
                        instruction = instruction,
                        epoch = startEpoch,
                    )
                }
            }
        }
        if (pendingToken < 0L) {
            return SubmitResult.Error(
                when {
                    startEpoch != currentDataEpoch() || startGuardRejected == "data_cleared" ->
                        "数据已清除，任务未启动"
                    startGuardRejected == "live_session_revoked" ->
                        "实时指令已结束，任务未启动"
                    else -> "任务已在启动前取消"
                }
            )
        }
        beforeAdmissionPersistHook?.let { runCatching { it() } }
        testCrashPoint("before_admission_save")
        executionGate.registerProcessTask(internalRunId)
        // N3-H01/M-09: allocate internal runId + persist external alias + initial task record +
        // idempotency binding BEFORE WorkflowRunner may produce any device side effect.
        // H10-03: always defer rollback/cancel decisions to the unified exit coordinator.
        var admissionPartialReceipt: TaskStartAdmission.Receipt? = null
        // H8-01/H8-03: this exit helper must be initialized BEFORE admission can throw (e.g.
        // idempotency binding failure), otherwise the pending STARTING ticket would leak in
        // "exiting" state and shadow the queue terminal receipt forever.
        val finishAbandonedStart: (StartTicketExit, TaskStartAdmission.Receipt?, () -> SubmitResult) -> SubmitResult =
            { exit, receiptForExit, fallback ->
                settleAbandonedStart(
                    id = internalRunId,
                    preparedExit = exit,
                    receipt = receiptForExit,
                    epoch = startEpoch,
                    publicId = externalId?.takeIf { it.isNotBlank() } ?: internalRunId,
                    instructionForCompensation = instruction,
                    fallback = fallback,
                )
            }
        val receipt: TaskStartAdmission.Receipt? = try {
            taskAdmission.admit(
                record = initialRecord,
                externalId = externalId,
                internalId = internalRunId,
                idempotencyKey = idempotencyKey,
                now = now,
                onAdmissionFailure = { _, partial ->
                    admissionPartialReceipt = partial
                    true
                },
                guard = admissionWriteGuard(startEpoch, liveCommitGuard),
                beforeIdempotencyBind = {
                    beforeIdempotencyBindHook?.let { runCatching { it() } }
                    testCrashPoint("before_idempotency_bind")
                },
            )
        } catch (e: Throwable) {
            if (e is SimulatedProcessCrash) throw e
            val guardReason = when (e) {
                is LiveInstructionRevokedException -> e.reason
                is DataGenerationClearedException -> "data_cleared"
                else -> startGuard?.invoke()
            }
            val exit = instanceBinding.withLock {
                preparePendingStartExitLocked(internalRunId, pendingToken, guardReason)
            }
            val rollbackFailed = e as? AdmissionRollbackFailedException
            val preserved = admissionPartialReceipt ?: rollbackFailed?.receipt
            val original = rollbackFailed?.original ?: e
            return finishAbandonedStart(exit, preserved) {
                SubmitResult.Error("保存任务/别名失败：${original.message ?: "未知错误"}")
            }
        }
        val runVoiceLines = AtomicReference(initialVoice)
        val prePublishedTerminal = AtomicReference<AutomationFinalizeCoordinator.PrePublished?>(null)
        val startBound = java.util.concurrent.atomic.AtomicBoolean(false)
        val startCancelled = java.util.concurrent.atomic.AtomicBoolean(false)

        // H-03/N-M02: no shared buffer/state mutation happens before the runner acquires the lock
        // and re-runs the admission check; the first published run state binds the new instance.
        val onState: (ActiveRunState) -> Unit = onState@{ run ->
            // H17-03: automation cancellation must establish its persistent protection before
            // any terminal CANCELLED state becomes visible/cacheable. The runner callback usually
            // prepares it before its own publish; this is the idempotent fallback.
            if (run.status == TaskStatus.CANCELLED) {
                prepareAutomationCancelProtection(
                    runId = run.id,
                    source = run.cancelReason ?: cancelReason ?: "cancelled_by_user",
                    externalId = externalId,
                    instruction = instruction,
                )
            }
            // H18-01/H18-02: first bind and terminal publish of an admitted automation settle
            // against the clear barrier; frozen state participates in the decision.
            var retryApply = true
            while (retryApply) {
                if (!awaitDataClearSettledInternal()) return@onState
                retryApply = false
                synchronized(dataWriteLock) {
                    if (dataClearFrozen) {
                        if (Thread.currentThread() === dataClearOwnerThread) return@onState
                        retryApply = true
                        return@synchronized
                    }
                    instanceBinding.withLock {
                val previous = _current.value
                val bindingId = instanceBinding.activeTaskId()
                // H5-05: terminal state is irreversible per instance; a late non-terminal update or
                // a cancellation notification from an older generation is dropped here.
                if (terminalInstances.containsKey(run.id)) return@withLock
                val generation = run.stateGeneration
                if (generation > 0L) {
                    val seen = seenRunGenerations[run.id]
                    if (seen != null && generation <= seen) return@withLock
                }
                val otherActive = previous != null && previous.id != run.id &&
                    (previous.isActive || (bindingId != null && bindingId != run.id))
                if (!otherActive && (previous == null || previous.id != run.id)) {
                    // H5-03/H6-01: final STARTING commit happens here, after the runner acquired the
                    // execution lock and passed admission, atomically with the first state publish.
                    if (!commitPendingStartLocked(run.id, pendingToken)) {
                        startCancelled.set(true)
                        return@withLock
                    }
                    startGuard?.invoke()?.let { guardReason ->
                        val pending = pendingStarts[run.id]
                        if (pending != null) {
                            pending.cancelled = true
                            if (pending.cancelSource == null) pending.cancelSource = guardReason
                        }
                        startCancelled.set(true)
                        return@withLock
                    }
                    if (queueStartGuard != null && !queueStartGuard()) {
                        val pending = pendingStarts[run.id]
                        if (pending != null) {
                            pending.cancelled = true
                            if (pending.cancelSource == null) pending.cancelSource = cancelReason ?: "queue_revoked"
                        }
                        startCancelled.set(true)
                        return@withLock
                    }
                    // Non-terminal first publishes only; a terminal state must follow its bound instance.
                    if (run.status != TaskStatus.RUNNING) {
                        startCancelled.set(true)
                        return@withLock
                    }
                    if (generation > 0L) rememberGenerationLocked(run.id, generation)
                    instanceBinding.start(run.id) {
                        if (clearDeferredOwnerId != null) clearDeferredForInstance(clearDeferredOwnerId)
                        synchronized(stepsLock) {
                            steps.clear()
                            voiceLines.clear()
                            initialVoice.forEach { voiceLines += it }
                        }
                        if (source != TaskSource.MCP) attentionHold.clearHold() else attentionHold.invalidateTerminalTokens()
                        cancelRequested = false
                        cancelReason = null
                        taskHandling = "workflow"
                        runJob = null
                        runJobOwnerId = null
                        val lines = synchronized(stepsLock) { voiceLines.toList() }
                        runVoiceLines.set(lines)
                        val initial = ActiveTaskState(
                            id = run.id,
                            instruction = instruction,
                            source = source,
                            clientName = clientName,
                            status = run.status,
                            progress = run.progress,
                            steps = run.steps,
                            voiceTranscripts = lines,
                            createdAt = now,
                            startedAt = run.startedAt,
                            workflowId = workflow.id,
                            workflowVersion = workflow.version,
                            sessionId = sessionId,
                            maxDurationMs = maxDurationMs,
                            dataEpoch = startEpoch,
                        )
                        record = initialRecord.copy(voiceTranscripts = lines, startedAt = run.startedAt)
                        _current.value = initial
                        removePendingStartLocked(run.id)
                        startBound.set(true)
                    }
                } else if (!otherActive && previous?.id == run.id) {
                    val prev = previous ?: return@withLock
                    // Non-terminal updates require the exact active instance binding; terminal
                    // updates require an active previous state (never revive a finished task).
                    if (!prev.isActive) return@withLock
                    if (run.status == TaskStatus.RUNNING) {
                        if (bindingId != run.id) return@withLock
                    } else if (bindingId != null && bindingId != run.id) {
                        return@withLock
                    }
                    if (generation > 0L) rememberGenerationLocked(run.id, generation)
                    val total = planTotal
                    val currentStep = if (total != null && run.steps.isNotEmpty()) run.steps.size.coerceAtMost(total) else null
                    val latestLines = synchronized(stepsLock) { voiceLines.toList() }
                    runVoiceLines.set(latestLines)
                    val terminal = run.status != TaskStatus.RUNNING
                    val dismissed = terminal && attentionHold.isDismissed(run.id)
                    val token = if (terminal && !dismissed) attentionHold.beginTerminal(run.id) else null
                    _current.value = prev.copy(
                        status = run.status,
                        progress = run.progress,
                        steps = run.steps,
                        planCurrent = currentStep,
                        planTotal = total,
                        voiceTranscripts = latestLines,
                        resultSummary = if (terminal) run.resultSummary ?: prev.resultSummary else prev.resultSummary,
                        error = if (terminal) run.error else prev.error,
                        errorCode = if (terminal) run.errorCode else prev.errorCode,
                        cancelReason = if (terminal) run.cancelReason ?: prev.cancelReason else prev.cancelReason,
                        pendingVerify = if (terminal) run.pendingVerify else prev.pendingVerify,
                        finishedAt = if (terminal) run.finishedAt ?: System.currentTimeMillis() else prev.finishedAt,
                    )
                    if (terminal) {
                        // N4-H02: stop accepting appends and detach the old instance BEFORE the
                        // execution gate is released / the next run can publish its first state.
                        // Only immutable terminal facts are handed to the delayed DB finalizer.
                        markTerminalInstanceLocked(run.id, run.status)
                        instanceBinding.finish(run.id) {}
                        if (run.status == TaskStatus.FAILED || run.status == TaskStatus.CANCELLED) {
                            discardDeferredForInstance(run.id)
                        }
                        prePublishedTerminal.set(
                            AutomationFinalizeCoordinator.PrePublished(
                                owned = true,
                                token = token,
                                voiceLines = latestLines,
                                dismissedAtPublish = dismissed,
                            )
                        )
                    }
                    }  // else-if branch
                    }  // instanceBinding.withLock
                }  // synchronized(dataWriteLock)
            }  // while (retryApply)
        }  // onState lambda
        val onFinished: (ActiveRunState) -> Unit = { run ->
            finalizeAutomation(
                run = run,
                workflow = workflow,
                instruction = instruction,
                source = source,
                clientName = clientName,
                sessionId = sessionId,
                initialRecord = initialRecord,
                runVoiceLines = runVoiceLines.get(),
                prePublished = prePublishedTerminal.get(),
            )
        }
        beforeStartCommitHook?.let { runCatching { it() } }
        testCrashPoint("before_start_commit")
        currentBlocker()?.let { blocker ->
            val guardReason = startGuard?.invoke()
            val exit = instanceBinding.withLock {
                preparePendingStartExitLocked(internalRunId, pendingToken, guardReason)
            }
            return finishAbandonedStart(exit, receipt) { SubmitResult.Busy(blocker) }
        }
        val mcpAdmissionCheck: (() -> String?)? = if (source == TaskSource.MCP) {
            { currentBlocker() }
        } else {
            null
        }
        val started = try {
            runner.run(
                workflow = workflow,
                triggerType = "instruction",
                recordRun = false,
                onState = onState,
                onFinished = onFinished,
                maxDurationMs = maxDurationMs,
                mcpAdmissionCheck = mcpAdmissionCheck,
                preferredRunId = internalRunId,
                initialStateAccepted = { startBound.get() },
                dataEpoch = startEpoch,
                onCancelledPublishPrepared = { runId, source ->
                    prepareAutomationCancelProtection(
                        runId = runId,
                        source = source,
                        externalId = externalId,
                        instruction = instruction,
                    )
                },
                onCancelledPublishAborted = { runId ->
                    abortAutomationCancelProtection(runId)
                },
            )
        } catch (e: Throwable) {
            val active = workflowRunner?.current?.value
            if (active != null && active.id == internalRunId && active.isActive) {
                return SubmitResult.Started(internalRunId)
            }
            val guardReason = startGuard?.invoke() ?: if (startCancelled.get()) "cancelled_before_start" else null
            val exit = instanceBinding.withLock {
                preparePendingStartExitLocked(
                    internalRunId, pendingToken, guardReason,
                    alreadyBound = startBound.get() && !startCancelled.get(),
                )
            }
            return finishAbandonedStart(exit, receipt) {
                SubmitResult.Error("启动流程失败：${e.message ?: "未知错误"}")
            }
        }
        return when (started) {
            is RunStart.Started -> SubmitResult.Started(started.runId)
            is RunStart.Busy -> {
                // H7-01/H8-01: cancellation/revocation always wins over Busy; never let the outer
                // submitMcp re-enqueue a cancelled automation.
                val guardReason = startGuard?.invoke()
                val exit = instanceBinding.withLock {
                    preparePendingStartExitLocked(
                        internalRunId, pendingToken, guardReason,
                        alreadyBound = startBound.get() && !startCancelled.get(),
                    )
                }
                finishAbandonedStart(exit, receipt) { SubmitResult.Busy(started.owner) }
            }
            is RunStart.Error -> {
                val forceCancelled = startCancelled.get() || started.code == "cancelled_before_start"
                val guardReason = startGuard?.invoke() ?: if (forceCancelled) {
                    pendingStarts[internalRunId]?.cancelSource ?: "cancelled_before_start"
                } else null
                val exit = instanceBinding.withLock {
                    preparePendingStartExitLocked(
                        internalRunId, pendingToken, guardReason,
                        alreadyBound = startBound.get() && !startCancelled.get() && !forceCancelled,
                        forceCancelled = forceCancelled,
                    )
                }
                val effectiveExit = if (forceCancelled && !exit.cancelled) {
                    StartTicketExit(true, exit.source ?: "cancelled_before_start", exit.discardHistory)
                } else exit
                finishAbandonedStart(effectiveExit, receipt) { SubmitResult.Error(started.message) }
            }
        }
    }

    /**
     * H17-03: persist same-instance cancellation protection (row marker or journal + in-progress
     * overlay token) BEFORE an automation CANCELLED terminal is published or cacheable. The token
     * stays active until AutomationFinalizeCoordinator saves the task row or registers failure
     * compensation.
     */
    private fun prepareAutomationCancelProtection(
        runId: String,
        source: String,
        externalId: String?,
        instruction: String,
    ) {
        while (true) {
            // H18-02: an existing task's cancel protection waits for a clear attempt to settle and
            // only takes effect while its generation is still current.
            if (!awaitDataClearSettledInternal()) return
            afterSettleBeforeWriteLockHook?.let { runCatching { it() } }
            var retry = false
            synchronized(dataWriteLock) {
                if (clearFrozenForCaller()) {
                    retry = true
                    return@synchronized
                }
                if (!dataEpochLoaded) return@synchronized
                if (automationCancelTokens.containsKey(runId)) return@synchronized
                val epoch = instanceBinding.withLock { instanceEpochs[runId] }
                if (epoch == null || epoch != dataClearEpoch) return@synchronized
                val effectiveSource = source.ifBlank { "cancelled_by_user" }
                val external = externalId?.takeIf { it.isNotBlank() && it != runId }
                    ?: safeReverseAlias(runId)
                // H18-04: automation finalize always acquires its OWN lifecycle token; an
                // overlapping external cancel token must never substitute for it.
                val token = beginCancellingProtection(
                    internalId = runId,
                    aliases = listOfNotNull(external),
                    source = effectiveSource,
                )
                automationCancelTokens[runId] = token
                persistCancelProtectionLocked(
                    internalId = runId,
                    source = effectiveSource,
                    externalId = external,
                    instruction = instruction,
                    taskSaved = true,
                    allowTerminalCancel = true,
                    memoryTerminal = false,
                )
            }
            if (!retry) return
        }
    }

    private fun abortAutomationCancelProtection(runId: String) {
        val token = synchronized(dataWriteLock) { automationCancelTokens.remove(runId) }
        if (token != null) endCancellingProtection(runId, token)
    }

    private fun finalizeAutomation(
        run: ActiveRunState,
        workflow: WorkflowDefinition,
        instruction: String,
        source: TaskSource,
        clientName: String?,
        sessionId: String?,
        initialRecord: TaskRecord,
        runVoiceLines: List<VoiceLine>,
        prePublished: AutomationFinalizeCoordinator.PrePublished? = null,
    ) {
        // H8-03 path B: a late finalize of a cleared data generation may never publish/save.
        val runEpoch = instanceBinding.withLock { instanceEpochs[run.id] }
        if (runEpoch == null || runEpoch != dataClearEpoch) {
            abortAutomationCancelProtection(run.id)
            return
        }
        if (run.status != TaskStatus.RUNNING) {
            instanceBinding.withLock {
                // M5-08: never downgrade an already accepted CANCELLED terminal fact.
                if (terminalInstances[run.id] != TaskStatus.CANCELLED) {
                    markTerminalInstanceLocked(run.id, run.status)
                }
            }
        }
        automationFinalizer.finish(
            run = run,
            workflow = workflow,
            instruction = instruction,
            source = source,
            clientName = clientName,
            sessionId = sessionId,
            initialRecord = initialRecord,
            runVoiceLines = runVoiceLines,
            prePublished = prePublished,
        )
    }

    fun submitVoice(
        instruction: String,
        sessionId: String? = null,
        frozenEpoch: Long? = null,
        startGuard: (() -> String?)? = null,
        liveCommitGuard: (() -> String?)? = null,
        continuedFromTaskId: String? = null,
        contextBlock: String? = null,
        contextIntent: String? = null,
        resolvedPreviousPackage: String? = null,
    ): SubmitResult =
        submit(
            instruction,
            TaskSource.VOICE,
            voiceLine = VoiceLine(instruction.trim(), "instruction"),
            sessionId = sessionId,
            frozenEpoch = frozenEpoch,
            startGuard = startGuard,
            liveCommitGuard = liveCommitGuard,
            continuedFromTaskId = continuedFromTaskId,
            contextBlock = contextBlock,
            contextIntent = contextIntent,
            resolvedPreviousPackage = resolvedPreviousPackage,
        )

    private suspend fun runTask(
        id: String,
        instruction: String,
        source: TaskSource,
        maxDurationMs: Long? = null,
        epoch: Long? = null,
        sessionId: String? = null,
        continuedFromTaskId: String? = null,
        contextBlock: String? = null,
        contextIntent: String? = null,
        resolvedPreviousPackage: String? = null,
    ) {
        // H18-01/H19-03: first execution entry waits for any in-progress clear transaction to
        // settle and re-checks under the write lock; a provisional freeze (clear may fail) must
        // never convert this task into a cancelled outcome.
        var permitted = false
        var confirmedCleared = false
        var epochUnavailable = false
        while (true) {
            if (!awaitDataClearSettledInternal()) {
                epochUnavailable = true
                break
            }
            afterSettleBeforeWriteLockHook?.let { runCatching { it() } }
            var retryFreeze = false
            synchronized(dataWriteLock) {
                if (clearFrozenForCaller()) {
                    retryFreeze = true
                    return@synchronized
                }
                if (!dataEpochLoaded || epoch == null) {
                    epochUnavailable = true
                } else if (epoch == dataClearEpoch) {
                    permitted = true
                } else {
                    confirmedCleared = true
                }
            }
            if (!retryFreeze) break
        }
        if (!permitted) {
            if (confirmedCleared) {
                finalize(id, AgentOutcome.Cancelled("data_cleared"), epoch)
            } else if (epochUnavailable) {
                finalize(id, AgentOutcome.Failed("data_unavailable", "数据代次不可用，任务未启动"), epoch)
            }
            return
        }
        val parsedIntent = contextIntentOf(contextIntent)
        val continuation = continuedFromTaskId != null || isContinuationIntent(parsedIntent)
        if (epoch != null) {
            runCatching {
                contextState.beginTask(
                    taskId = id,
                    instruction = instruction,
                    source = source.wire,
                    sessionId = sessionId,
                    epoch = epoch,
                    continuation = continuation,
                    intent = parsedIntent,
                    screen = currentContextScreen(),
                    now = System.currentTimeMillis(),
                )
            }
        }
        val callbacks = AgentCallbacks(
            isCancelled = { cancelRequested },
            beforeStep = {
                awaitManualInputHold()
                awaitPauseGate()
            },
            awaitConfirmation = { request ->
                updateProgress("等待你确认：${request.action}")
                val tagged = request.copy(taskId = id)
                val choice = confirmationManager.request(tagged, cancelCheck = {
                    cancelRequested || instanceBinding.activeTaskId() != id
                })
                if (!cancelRequested) updateProgress("继续执行")
                choice
            },
            consumeExtraInstruction = { instanceBinding.consumeExtra(id) },
                    onStep = { step ->
                instanceBinding.ifActive(id) {
                    synchronized(stepsLock) { steps += step }
                    val current = _current.value
                    if (current != null && current.id == id) {
                        _current.value = current.copy(steps = synchronized(stepsLock) { steps.toList() })
                        // A step completing while paused must never overwrite the paused title.
                        if (!current.paused) {
                            TaskForegroundService.update(
                                context, "DroidCue · 正在执行", step.actionSummary.take(64), ownerId = id,
                            )
                        }
                    }
                    if (epoch != null) {
                        runCatching {
                            contextState.fuseStep(
                                taskId = id,
                                instruction = instruction,
                                source = source.wire,
                                sessionId = sessionId,
                                epoch = epoch,
                                step = step,
                                screen = currentContextScreen(),
                                now = System.currentTimeMillis(),
                            )
                        }
                    }
                }
            },
            onProgress = { text -> updateProgress(text) },
            onPlanProgress = { current, total -> updatePlanProgress(current, total) },
            onHandling = { handler ->
                if (handler == "fast" || handler == "ai") taskHandling = handler
            },
            onActionRecorded = { recorded ->
                val currentInstruction = synchronized(stepsLock) {
                    voiceLines.lastOrNull { it.kind != "stop" }?.text?.takeIf { it.isNotBlank() }
                } ?: instruction
                withEpochWrite(epoch) {
                    runCatching {
                        onStepRecorded(
                            RecordedStepEvent(
                                taskId = id,
                                source = source,
                                instruction = currentInstruction,
                                tool = recorded.tool,
                                argsJson = recorded.argsJson,
                                summary = recorded.actionSummary,
                                targetSummary = recorded.targetSummary,
                                packageName = recorded.workflowStep.packageName,
                                workflowStep = recorded.workflowStep,
                            )
                        )
                    }
                }
            },
            onAudit = { actionType, risk, decision, targetApp, summary ->
                withEpochWrite(epoch) {
                    runCatching {
                        db.addAudit(
                            AuditEntry(
                                source = "app",
                                actionType = actionType,
                                riskLevel = risk,
                                decision = decision,
                                targetApp = AuditTargetPolicy.forStorage(actionType, targetApp),
                                summary = summary.take(300),
                            )
                        )
                    }
                }
            },
        )
        val outcome = try {
            agentEngine.run(
                instruction,
                callbacks,
                maxDurationMs ?: AgentLoopPolicy.TASK_MAX_DURATION_MS,
                contextBlock = contextBlock,
                pauseGate = pauseGate,
                resolvedPreviousPackage = resolvedPreviousPackage,
                allowTaskMemory = TaskMemoryPolicy.allowsSource(source),
                dataEpoch = epoch,
            )
        } catch (e: CancellationException) {
            AgentOutcome.Cancelled(cancelReason ?: "cancelled_by_user")
        } catch (e: Throwable) {
            android.util.Log.e("DroidCueTask", "task execution failed: ${e.javaClass.name}: ${e.message}", e)
            AgentOutcome.Failed("internal_error", e.message ?: "执行异常（${e.javaClass.simpleName}）")
        }
        finalize(id, outcome, epoch)
    }

    private fun updateProgress(text: String) {
        beforeProgressUpdateHook?.let { runCatching { it(text) } }
        instanceBinding.withLock {
            val current = _current.value ?: return@withLock
            if (!current.isActive) return@withLock
            if (current.paused) {
                // Keep the paused label visible while suspending; resume restores this progress.
                progressBeforePause = text
                return@withLock
            }
            _current.value = current.copy(progress = text)
            TaskForegroundService.update(
                context, "DroidCue · 正在执行", text.take(64), ownerId = current.id,
            )
        }
    }

    private fun updatePlanProgress(currentStep: Int?, totalSteps: Int?) {
        instanceBinding.withLock {
            val current = _current.value ?: return@withLock
            if (!current.isActive) return@withLock
            _current.value = current.copy(
                planCurrent = currentStep,
                planTotal = totalSteps?.takeIf { it > 0 },
            )
        }
    }

    private fun finalize(
        id: String,
        outcome: AgentOutcome,
        epoch: Long? = instanceBinding.withLock { instanceEpochs[id] },
    ) {
        val finished = System.currentTimeMillis()
        var terminalStatus: TaskStatus
        var summary: String? = null
        var error: String? = null
        var errorCode: String? = null
        var finalCancelReason: String? = null
        var pendingType: String? = null
        var pendingMessage: String? = null
        when (outcome) {
            is AgentOutcome.Success -> {
                terminalStatus = if (outcome.verified) TaskStatus.SUCCEEDED else TaskStatus.DONE_UNVERIFIED
                summary = outcome.summary
            }
            is AgentOutcome.NeedsUser -> {
                if (outcome.type == "screen_scan_incomplete") {
                    // An incomplete sensitive-field scan is a transient screen-read failure, not a
                    // user confirmation. There is no allow/deny action on the phone; reporting
                    // NEEDS_USER made web/overlay say "等待手机确认" with nothing to confirm.
                    terminalStatus = TaskStatus.FAILED
                    error = outcome.message
                    errorCode = "screen_scan_incomplete"
                    summary = outcome.message
                } else {
                    terminalStatus = TaskStatus.NEEDS_USER
                    pendingType = outcome.type
                    pendingMessage = outcome.message
                    summary = outcome.message
                }
            }
            is AgentOutcome.Failed -> {
                terminalStatus = TaskStatus.FAILED
                error = outcome.message
                errorCode = outcome.code
                summary = outcome.message
            }
            is AgentOutcome.Cancelled -> {
                terminalStatus = TaskStatus.CANCELLED
                finalCancelReason = if (outcome.reason == "cancelled_by_user" && cancelReason != null) cancelReason else outcome.reason
                summary = cancelReasonLabel(finalCancelReason)
            }
        }
        var recToSave: TaskRecord? = null
        var token: TaskAttentionHoldGate.TerminalToken? = null
        var published = false
        // H16-02: a cancelled task publishes its in-memory CANCELLED state before the DB save; keep
        // the non-terminal cancellation-in-progress overlay active until the save/closure finishes.
        var terminalCancelToken = 0L
        val generationAlreadyCleared = dataEpochLoaded && epoch != null && epoch != dataClearEpoch
        if (terminalStatus == TaskStatus.CANCELLED && !generationAlreadyCleared) {
            terminalCancelToken = beginCancellingProtection(
                id,
                listOf(safeReverseAlias(id)),
                finalCancelReason ?: cancelReason ?: "cancelled_by_user",
            )
        }
        // N-M02: stop accepting appends AND build the terminal snapshot under the same instance
        // lock. Previously accepted appends are already in voiceLines and are preserved here;
        // later appends see activeId=null and return accepted=false.
        beforeFinalizePublishHook?.let { runCatching { it() } }
        instanceBinding.finish(id) {
            val latest = _current.value
            if (latest != null && latest.id == id) {
                // M19-01: cancel accepted in the publish-window must not be overwritten by an
                // unpublished NEEDS_USER/SUCCESS terminal. Re-arbitrate under the instance lock
                // with accepted cancellation taking precedence.
                val acceptedCancelSource = run {
                    val fromProtection = synchronized(cancelProtectionLock) {
                        cancellingProtectionForLocked(id)?.source
                            ?: pendingProtectionForLocked(id)?.source
                    }
                    when {
                        terminalStatus == TaskStatus.CANCELLED -> finalCancelReason
                        cancelRequested && !cancelReason.isNullOrBlank() -> cancelReason
                        latest.isActive && !latest.cancelReason.isNullOrBlank() &&
                            (latest.progress.startsWith("正在终止") ||
                                fromProtection != null) -> latest.cancelReason
                        fromProtection != null && latest.isActive -> fromProtection
                        else -> null
                    }
                }
                if (acceptedCancelSource != null && terminalStatus != TaskStatus.CANCELLED) {
                    terminalStatus = TaskStatus.CANCELLED
                    finalCancelReason = acceptedCancelSource
                    summary = cancelReasonLabel(acceptedCancelSource)
                    error = null
                    errorCode = null
                    pendingType = null
                    pendingMessage = null
                }
                val stepList = synchronized(stepsLock) { steps.toList() }
                val lines = synchronized(stepsLock) { voiceLines.toList() }
                val recLocal = record?.takeIf { it.id == id }?.copy(
                    voiceTranscripts = lines,
                    status = terminalStatus,
                    cancelReason = finalCancelReason,
                    finishedAt = finished,
                    resultSummary = summary,
                    error = error,
                    errorCode = errorCode,
                    steps = stepList,
                    handling = taskHandling,
                    exploreTree = when (outcome) {
                        is AgentOutcome.Success -> outcome.exploreTree
                        is AgentOutcome.NeedsUser -> outcome.exploreTree
                        is AgentOutcome.Failed -> outcome.exploreTree
                        is AgentOutcome.Cancelled -> outcome.exploreTree
                    },
                )
                recToSave = recLocal
                if (latest.isActive && !attentionHold.isDismissed(id)) {
                    val finishedState = latest.copy(
                        status = terminalStatus,
                        paused = false,
                        progress = when (terminalStatus) {
                            TaskStatus.SUCCEEDED -> "已完成并已回读验证"
                            TaskStatus.DONE_UNVERIFIED -> "已执行"
                            TaskStatus.NEEDS_USER -> "需要你处理"
                            TaskStatus.FAILED -> "执行失败"
                            TaskStatus.CANCELLED -> "已终止"
                            else -> latest.progress
                        },
                        steps = stepList,
                        voiceTranscripts = lines,
                        resultSummary = summary,
                        error = error,
                        errorCode = errorCode,
                        cancelReason = finalCancelReason,
                        finishedAt = finished,
                        pendingUserType = pendingType,
                        pendingUserMessage = pendingMessage,
                    )
                    token = attentionHold.beginTerminal(id)
                    _current.value = finishedState
                    record = recLocal
                    published = true
                }
                markTerminalInstanceLocked(id, terminalStatus)
                if (runJobOwnerId == id) {
                    runJob = null
                    runJobOwnerId = null
                }
                // A terminal instance never leaves a stale pause state for the next task.
                pauseGate.reset()
                progressBeforePause = null
            }
            Unit
        }
        if (terminalStatus == TaskStatus.CANCELLED && terminalCancelToken == 0L && !generationAlreadyCleared) {
            terminalCancelToken = beginCancellingProtection(
                id,
                listOf(safeReverseAlias(id)),
                finalCancelReason ?: cancelReason ?: "cancelled_by_user",
            )
        }
        // M5-08: expose the exact publish -> DB save window for cancellation races; the stale
        // terminal snapshot must never overwrite an accepted CANCELLED row or memory fact.
        beforeFinalizeSaveHook?.let { runCatching { it() } }
        val generationValid = epoch != null && epoch == dataClearEpoch
        // H18-02: an existing task terminal waits for an in-progress clear attempt to settle and
        // persists only when its generation is still current (clear failed -> save; cleared -> drop).
        while (true) {
            if (!awaitDataClearSettledInternal()) break
            afterSettleBeforeWriteLockHook?.let { runCatching { it() } }
            var retryFinalizeSave = false
            synchronized(dataWriteLock) {
                if (clearFrozenForCaller()) {
                    retryFinalizeSave = true
                    return@synchronized
                }
                if (epoch != null && epoch == dataClearEpoch) {
                    recToSave?.let { rec ->
                        val stillTerminalOwner = instanceBinding.withLock {
                            currentTerminalStatusLocked(id) == rec.status
                        }
                        if (stillTerminalOwner) {
                            val wrote = runCatching { db.saveTaskUnlessCancelled(rec) }.getOrDefault(false)
                            if (rec.status == TaskStatus.CANCELLED) {
                                if (wrote) {
                                    ensureCancelProtectionCleared(
                                        internalId = id,
                                        source = rec.cancelReason ?: "cancelled_by_user",
                                        externalId = safeReverseAlias(id),
                                        instruction = rec.instruction,
                                        taskSaved = true,
                                        allowTerminalCancel = true,
                                        memoryTerminal = true,
                                        terminalFactConfirmed = true,
                                    )
                                } else {
                                    registerTerminalCancelProtectionLocked(
                                        internalId = id,
                                        source = rec.cancelReason ?: "cancelled_by_user",
                                        externalId = safeReverseAlias(id),
                                        instruction = rec.instruction,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (!retryFinalizeSave) break
        }
        val contextEpoch = epoch
        val contextScreen = if (contextEpoch != null) currentContextScreen() else null
        if (contextEpoch != null) {
            synchronized(dataWriteLock) {
                if (dataEpochLoaded && contextEpoch == dataClearEpoch) {
                    val rec = recToSave
                    if (rec != null) {
                        runCatching {
                            contextState.fuseTerminal(
                                taskId = id,
                                instruction = rec.instruction,
                                source = rec.source,
                                sessionId = rec.sessionId,
                                epoch = contextEpoch,
                                status = rec.status,
                                errorCode = rec.errorCode ?: pendingType
                                    ?: rec.cancelReason?.takeIf { rec.status == TaskStatus.CANCELLED },
                                error = rec.error
                                    ?: pendingMessage
                                    ?: rec.cancelReason?.takeIf { rec.status == TaskStatus.CANCELLED }
                                        ?.let { cancelReasonLabel(it) },
                                pending = pendingMessage ?: pendingType,
                                screen = contextScreen,
                                now = System.currentTimeMillis(),
                            )
                        }
                    }
                }
            }
        }
        endCancellingProtection(id, terminalCancelToken)
        // L8-01 residual: preliminary terminal status read; the hook exposes the exact
        // read→notification window. This snapshot is never reused for the decision: the final
        // decision and finish() publish re-read terminal status under dataWriteLock, which
        // serializes with cancelNeedsUserInstance and clear-all-data.
        instanceBinding.withLock {
            if (epoch != null && epoch == dataClearEpoch) currentTerminalStatusLocked(id)
        }
        afterTerminalStatusReadHook?.let { runCatching { it() } }
        var finalGenerationValid = false
        var effectiveStatus = terminalStatus
        synchronized(dataWriteLock) {
            finalGenerationValid = epoch != null && epoch == dataClearEpoch
            effectiveStatus = if (finalGenerationValid) {
                instanceBinding.withLock { currentTerminalStatusLocked(id) } ?: terminalStatus
            } else {
                terminalStatus
            }
            runCatching {
                if (!finalGenerationValid) {
                    TaskForegroundService.finish(
                        context, "DroidCue · 已终止", "任务已终止", ownerId = id, postResult = false,
                    )
                } else {
                    val title = when (effectiveStatus) {
                        TaskStatus.SUCCEEDED -> "DroidCue · 已完成"
                        TaskStatus.DONE_UNVERIFIED -> "DroidCue · 已执行"
                        TaskStatus.NEEDS_USER -> "DroidCue · 需要你处理"
                        TaskStatus.FAILED -> "DroidCue · 执行失败"
                        TaskStatus.CANCELLED -> "DroidCue · 已终止"
                        else -> "DroidCue"
                    }
                    val text = when {
                        effectiveStatus == TaskStatus.CANCELLED && terminalStatus != TaskStatus.CANCELLED ->
                            "任务已终止"
                        else -> summary ?: error ?: "任务已结束"
                    }
                    TaskForegroundService.finish(context, title, text.take(180), ownerId = id)
                }
            }
        }
        // H3/N-M01: NEEDS_USER / take_over pauses MCP auto-drain until dismissed; the hold is
        // installed only when the final locked decision still equals this runner's terminal fact.
        val hold = McpAutoDrainPolicy.requiresUserHold(
            status = terminalStatus,
            pendingUserType = pendingType,
            cancelReason = finalCancelReason,
            errorCode = errorCode,
            pendingVerify = false,
        )
        if (finalGenerationValid && effectiveStatus == terminalStatus) {
            token?.let { attentionHold.installHold(it, hold) }
        }
        executionGate.release("task:$id")
        requestMcpQueueDrain()
    }

    /**
     * Called by voice, notification action, app stop button, return-to-app, or MCP.
     * @return true only when a cancellation request was accepted for the exact active instance;
     * callers needing the terminal state must read [statusFor] afterwards.
     */
    /** H19-01: clear-success revocation without observer/barrier-blocking cancel callbacks. */
    private fun revokeActiveForDataClear(expectedId: String) {
        var jobToCancel: kotlinx.coroutines.Job? = null
        synchronized(dataWriteLock) {
            val current = _current.value
            if (current != null && current.id == expectedId) {
                cancelRequested = true
                cancelReason = "data_cleared"
                pauseGate.wake()
                _current.value = current.copy(progress = "正在终止…", cancelReason = "data_cleared")
                if (runJobOwnerId == expectedId) {
                    jobToCancel = runJob
                    runJob = null
                    runJobOwnerId = null
                }
            }
        }
        // Dedicated runner path: revoke the run permit and Job directly, never via a synchronous
        // observer callback that may wait on this clear transaction.
        workflowRunner?.revokeForDataClear(expectedId)
        runCatching { confirmationManager.cancelForTask(expectedId) }
        runCatching { jobToCancel?.cancel() }
        runCatching {
            TaskForegroundService.finish(
                context, "DroidCue · 已终止", "任务已终止", ownerId = expectedId, postResult = false,
            )
        }
    }

    fun cancel(source: String): Boolean = cancelWithReceipt(source).accepted

    /** M16-06: structured cancellation receipt for the active task. */
    fun cancelWithReceipt(source: String): TaskCancelReceipt {
        val current = _current.value
        if (current != null && current.isActive) {
            return cancelExactWithReceipt(current.id, source)
        }
        return if (current != null) {
            cancelTaskByIdWithReceipt(current.id, source)
        } else {
            cancelTaskByIdWithReceipt(null, source)
        }
    }

    /** Cancels only the exact active task id (prevents acting on a newer auto-switched task). */
    private fun cancelExact(expectedId: String, source: String): Boolean =
        cancelExactWithReceipt(expectedId, source).accepted

    private fun inProgressCancelReceipt(
        displayId: String?,
        fallbackSource: String,
        vararg ids: String?,
    ): TaskCancelReceipt? {
        val (actualSource, internalId) = inProgressCancellingSource(*ids) ?: return null
        return TaskCancelReceipt(
            status = TaskCancelStatus.REQUESTED,
            taskId = displayId ?: internalId,
            cancelReason = actualSource.ifBlank { fallbackSource },
            message = "已请求终止，正在取消",
            accepted = false,
            internalTaskId = internalId,
        )
    }

    private fun cancelExactWithReceipt(expectedId: String, source: String): TaskCancelReceipt {
        val displayId = safeReverseAlias(expectedId)?.takeIf { it.isNotBlank() } ?: expectedId
        // H16-02/H17-02: mark the cancellation-in-progress before cancelling the job so a fast
        // finalize/concurrent query can never observe a terminal CANCELLED before persistence
        // finishes. Overlapping callers observe the active operation instead of persisting twice.
        val begin = beginCancellingProtectionOrExisting(expectedId, listOf(displayId), source)
        if (begin.token == 0L) {
            return inProgressCancelReceipt(displayId, source, expectedId, displayId)
                ?: TaskCancelReceipt(
                    status = TaskCancelStatus.REQUESTED,
                    taskId = displayId,
                    cancelReason = begin.existingSource ?: source,
                    message = "已请求终止，正在取消",
                    accepted = false,
                    internalTaskId = begin.existingInternalId ?: expectedId,
                )
        }
        val token = begin.token
        var accepted = false
        // H18-02: never default to success; persistence must actually run and report its result.
        var persisted = false
        var outcomeError: String? = null
        try {
            accepted = taskCancellation.cancelExact(expectedId, source)
            if (!accepted) {
                return resolveCancelStatusReceipt(expectedId, source)
            }
            beforeActiveCancelPersistLockHook?.invoke()
            // H12-03/H14-01/H18-02: an accepted cancel of an existing task waits for any clear
            // attempt to settle, then persists its cancel fact only while the generation is current.
            var cancelPersistDone = false
            while (!cancelPersistDone) {
                if (!awaitDataClearSettledInternal()) {
                    outcomeError = "数据清除状态不可用，取消未持久化"
                    break
                }
                afterSettleBeforeWriteLockHook?.let { runCatching { it() } }
                var retryPersist = false
                synchronized(dataWriteLock) {
                    if (clearFrozenForCaller()) {
                        retryPersist = true
                        return@synchronized
                    }
                    beforeActiveCancelPersistHook?.invoke()
                    val epoch = instanceBinding.withLock { instanceEpochs[expectedId] }
                    if (dataEpochLoaded && epoch != null && epoch == dataClearEpoch) {
                        val current = _current.value?.takeIf { it.id == expectedId }
                        val externalId = safeReverseAlias(expectedId)
                        val instruction = current?.instruction.orEmpty()
                        val outcome = persistCancelProtectionLocked(
                            internalId = expectedId,
                            source = source,
                            externalId = externalId,
                            instruction = instruction,
                            taskSaved = true,
                            allowTerminalCancel = true,
                            memoryTerminal = false,
                        )
                        if (!outcome.dbMarkerPersisted && !outcome.journalPersisted) {
                            // persist already recorded the fail-closed entry; keep flags explicit.
                            rememberCancelProtection(
                                internalId = expectedId,
                                source = source,
                                externalId = externalId,
                                instruction = instruction,
                                taskSaved = true,
                                allowTerminalCancel = true,
                                memoryTerminal = false,
                                dbMarkerPersisted = false,
                                journalPersisted = false,
                                lastError = outcome.error?.message,
                            )
                        }
                        persisted = outcome.durable
                        outcomeError = outcome.error?.message
                        cancelPersistDone = true
                    } else if (!dataEpochLoaded) {
                        outcomeError = dataEpochUnavailableMessage()
                        cancelPersistDone = true
                    } else {
                        // H18-02: generation cleared while this cancel was accepted; the old row
                        // is gone with the cleared data and no current-generation persistence ran.
                        persisted = false
                        outcomeError = "数据已清除，取消未写入当前代次"
                        cancelPersistDone = true
                    }
                }
                if (retryPersist) continue
                if (cancelPersistDone) break
                if (outcomeError != null) break
            }
            if (!persisted) {
                val detail = pendingCancelProtectionError(expectedId)
                    ?: outcomeError
                    ?: "取消持久化失败，可重试"
                return TaskCancelReceipt(
                    status = TaskCancelStatus.PERSISTENCE_PENDING,
                    taskId = displayId,
                    cancelReason = source,
                    message = detail,
                    errorCode = "persistence_unavailable",
                    retryable = true,
                    accepted = false,
                )
            }
            // H19-04: a local cancel receipt must consult the shared failure/in-progress snapshot,
            // never only _current.status; a memory CANCELLED state with a failed terminal save
            // must stay persistence-pending and non-terminal.
            val snapshot = cancelProtectionSnapshotFor(expectedId, displayId)
            snapshot.fault?.let { fault ->
                return TaskCancelReceipt(
                    status = TaskCancelStatus.PERSISTENCE_PENDING,
                    taskId = displayId,
                    cancelReason = fault.source.ifBlank { source },
                    message = fault.lastError?.takeIf { it.isNotBlank() } ?: "取消持久化失败，可重试",
                    errorCode = "persistence_unavailable",
                    retryable = true,
                    accepted = false,
                    internalTaskId = expectedId,
                )
            }
            val otherCancelling = snapshot.cancelling?.tokens?.keys?.any { it != token } == true
            val state = _current.value?.takeIf { it.id == expectedId }
            val memoryStatus = instanceBinding.withLock { currentTerminalStatusLocked(expectedId) }
            val cancelledTerminal = !otherCancelling && (state?.status == TaskStatus.CANCELLED ||
                memoryStatus == TaskStatus.CANCELLED)
            return TaskCancelReceipt(
                status = if (cancelledTerminal) TaskCancelStatus.CANCELLED else TaskCancelStatus.REQUESTED,
                taskId = displayId,
                cancelReason = source,
                message = if (cancelledTerminal) cancelReasonLabel(source) else "已请求终止，正在取消",
                accepted = true,
                internalTaskId = expectedId,
            )
        } finally {
            endCancellingProtection(expectedId, token)
        }
    }

    /** Unified alias resolution: queued MCP task ids map to the workflow run id when redirected. */
    private fun resolveTaskAlias(taskId: String?): String? {
        val requested = taskId?.takeIf { it.isNotBlank() }
            ?: return _current.value?.takeIf { it.isActive }?.id
        // M12-02: alias storage (SQLite) failure must never turn a structured compensation/status
        // receipt into an internal error; fall back to the requested id and let memory/DB checks run.
        return runCatching {
            McpTaskIdentityPolicy.resolveInternalId(requested) { id ->
                synchronized(queueLock) { mcpQueue.redirectTarget(id) }
            }
        }.getOrNull() ?: requested
    }

    private fun safeReverseAlias(internalId: String): String? =
        runCatching {
            synchronized(queueLock) { mcpQueue.externalIdFor(internalId) }
        }.getOrNull()

    /**
     * MCP send_instruction (N-M02): resolves the alias and commits the instruction under the same
     * task-instance lock. If the target task finished (or another task started) before the commit,
     * returns false without touching the new task's buffers/state.
     */
    fun appendInstruction(
        taskId: String?,
        text: String,
        /** H17-07: data generation captured when the live instruction entered routing. */
        frozenEpoch: Long? = null,
        /** H17-07: session/token validity re-checked inside the append commit lock. */
        startGuard: (() -> String?)? = null,
    ): Boolean {
        if (!attemptLoadDataEpoch()) return false
        val trimmed = text.trim()
        if (trimmed.isBlank()) return false
        val entryEpoch = frozenEpoch ?: currentDataEpoch()
        fun guardReason(): String? = when {
            dataClearFrozen -> "data_cleared"
            entryEpoch != currentDataEpoch() -> "data_cleared"
            else -> startGuard?.invoke()
        }
        if (guardReason() != null) return false
        val requested = taskId?.takeIf { it.isNotBlank() }
        val resolved = if (requested != null) {
            resolveTaskAlias(requested) ?: return false
        } else {
            instanceBinding.activeTaskId() ?: return false
        }
        var isWorkflow = false
        insideAppendCommitHook?.let { runCatching { it() } }
        val accepted = instanceBinding.commitAppend(resolved) {
            if (guardReason() != null) return@commitAppend false
            val current = _current.value
            if (current == null || current.id != resolved || !current.isActive) return@commitAppend false
            // H17-07: old-generation active state may never borrow the advanced memory epoch.
            if (current.dataEpoch != entryEpoch) return@commitAppend false
            // Bind to the exact instance generation/id: a finished task A can never mutate B.
            if (instanceBinding.activeTaskId() != resolved) return@commitAppend false
            val line = VoiceLine(trimmed, "append")
            synchronized(stepsLock) { voiceLines += line }
            val updatedLines = synchronized(stepsLock) { voiceLines.toList() }
            isWorkflow = current.workflowId != null
            if (isWorkflow) {
                // N-M02: enqueue under the same instance lock as the validation/state update so a
                // finishing task A cannot enqueue into a newer task's lifecycle.
                synchronized(deferredLock) {
                    deferredInstructions.addLast(
                        QueuedInstruction(
                            // N3-M01/N4-H03: bind every deferred append to its owning instance.
                            ownerInstanceId = resolved,
                            instruction = trimmed,
                            source = current.source,
                            clientName = current.clientName,
                            voiceLine = VoiceLine(trimmed, "instruction"),
                            sessionId = current.sessionId,
                            // H7-02/H17-07: freeze the entry generation across dequeue/submit/requeue.
                            clearEpoch = entryEpoch,
                        )
                    )
                }
                _current.value = current.copy(voiceTranscripts = updatedLines)
            } else {
                instanceBinding.appendExtra(resolved, trimmed)
                _current.value = current.copy(
                    voiceTranscripts = updatedLines,
                    progress = "收到追加指令：${trimmed.take(32)}",
                )
            }
            true
        } ?: false
        if (!accepted) return false
        if (!isWorkflow) {
            TaskForegroundService.update(
                context, "DroidCue · 正在执行", "收到追加指令：${trimmed.take(32)}",
                ownerId = resolved,
            )
        }
        return true
    }

    /** UI-only confirmation actions bound to the currently displayed request instance. */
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

    suspend fun replaceWithNew(
        activeTaskId: String,
        instruction: String,
        source: TaskSource,
        voiceLine: VoiceLine? = null,
        sessionId: String? = null,
        /** H16-04: data generation frozen when the live instruction entered routing. */
        frozenEpoch: Long? = null,
        /** H16-04: session/token validity check re-evaluated across waits and final commit. */
        shouldContinue: () -> Boolean = { true },
        continuedFromTaskId: String? = null,
        contextBlock: String? = null,
        contextIntent: String? = null,
        resolvedPreviousPackage: String? = null,
    ): SubmitResult {
        val routeEpoch = frozenEpoch
            ?: _current.value?.takeIf { it.id == activeTaskId }?.dataEpoch
            ?: currentDataEpoch()
        fun liveGuardReason(): String? = when {
            dataClearFrozen || routeEpoch != currentDataEpoch() -> "data_cleared"
            !shouldContinue() -> "live_session_revoked"
            else -> null
        }
        fun liveCommitGuardReason(): String? = liveGuardReason() ?: run {
            val cur = _current.value
            if (cur != null && cur.isActive && cur.id != activeTaskId) "live_task_changed" else null
        }
        fun rejectReason(): String? = when (val reason = liveGuardReason()) {
            null -> null
            "data_cleared" -> "数据已清除，任务未启动"
            "live_task_changed" -> "手机正在执行其他任务，暂时无法开始新任务"
            else -> "实时指令已结束，指令未执行"
        }
        rejectReason()?.let { return SubmitResult.Error(it) }
        // H7-02/M5-03: explicit replacement revokes the replaced instance's accepted appends
        // immediately — including an append already dequeued by the drainer — so a concurrent
        // Busy/clear can never let it execute or requeue.
        clearDeferredForInstance(activeTaskId)
        val active = _current.value
        if (active != null && active.isActive && active.id == activeTaskId) {
            // N3-M02: cancel only the exact instance validated above; re-reading current would
            // allow a completed A + newly started B to be cancelled as B.
            beforeReplaceCancelHook?.let { runCatching { it() } }
            rejectReason()?.let { return SubmitResult.Error(it) }
            cancelExact(activeTaskId, "live_replaced")
            val deadline = SystemClock.elapsedRealtime() + 1800L
            while (SystemClock.elapsedRealtime() < deadline) {
                // H16-04: a data clear or session end while waiting for the old task to finish
                // must reject the old-generation instruction before any DB write/scheduling.
                rejectReason()?.let { return SubmitResult.Error(it) }
                insideReplaceWaitHook?.let { runCatching { it() } }
                rejectReason()?.let { return SubmitResult.Error(it) }
                val cur = _current.value
                val currentActive = cur != null && cur.isActive
                if (!currentActive && !executionGate.isHeld()) break
                // Another task started while we were cancelling; let submit() report Busy.
                if (currentActive && cur?.id != activeTaskId) break
                delay(20)
            }
        }
        rejectReason()?.let { return SubmitResult.Error(it) }
        // M5-03: only an explicit replacement clears the replaced instance's accepted appends.
        return submitInternal(
            instruction = instruction,
            source = source,
            voiceLine = voiceLine,
            sessionId = sessionId,
            clearDeferredOwnerId = activeTaskId,
            frozenEpoch = routeEpoch,
            startGuard = { liveGuardReason() },
            liveCommitGuard = { liveCommitGuardReason() },
            continuedFromTaskId = continuedFromTaskId,
            contextBlock = contextBlock,
            contextIntent = contextIntent,
            resolvedPreviousPackage = resolvedPreviousPackage,
        )
    }

    fun appendVoiceInstruction(text: String): Boolean = appendInstruction(null, text)

    /**
     * M18-03: records a stop line only for the frozen target instance; a retry bound to a failed
     * task A never appends its stop phrase to a successor task B's voice history.
     */
    fun recordVoiceStopLine(text: String = "终止操作", expectedTaskId: String? = null) {
        instanceBinding.withLock {
            val current = _current.value ?: return@withLock
            if (!expectedTaskId.isNullOrBlank() && current.id != expectedTaskId) return@withLock
            synchronized(stepsLock) { voiceLines += VoiceLine(text, "stop") }
            _current.value = current.copy(voiceTranscripts = synchronized(stepsLock) { voiceLines.toList() })
        }
    }

    fun addVoiceLine(text: String, kind: String = "instruction") {
        instanceBinding.withLock {
            val current = _current.value ?: return@withLock
            synchronized(stepsLock) { voiceLines += VoiceLine(text, kind) }
            _current.value = current.copy(voiceTranscripts = synchronized(stepsLock) { voiceLines.toList() })
        }
    }

    /**
     * N-M01: atomically clears the terminal UI state, records this task id as dismissed and clears
     * its MCP attention hold. A publish→hold race in finalize/finalizeAutomation can no longer
     * re-arm the hold after dismissal.
     */
    fun dismissCurrent() {
        val dismissedId = instanceBinding.withLock {
            val current = _current.value ?: return@withLock null
            if (current.isActive) return@withLock null
            _current.value = null
            attentionHold.dismiss(current.id)
            instanceBinding.finish(current.id) {}
            current.id
        }
        if (dismissedId != null) requestMcpQueueDrain()
    }

    /**
     * H9/H8-03/H12-03: clear all local data atomically. The DB transaction runs first under the
     * shared write barrier; only when it commits does the memory generation advance (after
     * pre-epoch participants such as WorkflowRecorder are frozen/revoked). A failed transaction
     * leaves the epoch, queues, memory tickets and recorder untouched and returns an explicit
     * retryable failure receipt; listeners run after the barrier released so no lock cycle exists.
     */
    fun resetAfterDataCleared(): DataClearReceipt = synchronized(dataClearOperationLock) {
        if (!attemptLoadDataEpoch()) {
            return DataClearReceipt(
                cleared = false,
                error = "${dataEpochUnavailableMessage()}；清除未执行，可重试",
                cleanupPending = false,
            )
        }
        // H17-01/H18-02: block queue drain/idle admission/pre-hook-triggered work for the whole
        // clear transaction and old-generation revocation window.
        beginDataClearFreeze()
        beforeDataClearLockHook?.let { runCatching { it() } }
        var activeId: String? = null
        var cleanupGateSet = false
        var clearAttemptFailed = false
        try {
            var clearFailure: Throwable? = null
            var journalClearFailed = false
            var clearedEpoch: Long? = null
            synchronized(dataWriteLock) {
                clearFailure = try {
                    if (!dataEpochLoaded) throw IllegalStateException(dataEpochUnavailableMessage())
                    clearedEpoch = db.clearAllData()
                    null
                } catch (t: Throwable) {
                    t
                }
                if (clearFailure == null) {
                    // M12-01: freeze new-generation scheduler operations BEFORE advancing the epoch
                    // so cleanup listeners see a stable old snapshot and cannot race a new plan.
                    synchronized(dataClearCleanupLock) {
                        dataClearCleanupPending = true
                        cleanupGateSet = true
                    }
                    // H12-03/H12-02 residual: freeze/revoke recording BEFORE epoch++ so a concurrent
                    // stop() can never write or publish an old-generation draft after the clear.
                    preDataClearHooks.forEach { hook -> runCatching { hook() } }
                    // H7-02/H6-01/H8-03: bump the generation, revoke every in-flight ticket and
                    // terminal memory, clear queues while still inside the barrier so no
                    // stale-generation write can resurrect a task/alias/step/audit after the clear.
                    instanceBinding.withLock {
                        // H16-03: the persisted generation advanced atomically inside the clear
                        // transaction; the in-memory barrier adopts exactly that value.
                        dataClearEpoch = clearedEpoch ?: (dataClearEpoch + 1L)
                        contextState.invalidateForDataClear()
                        activeId = _current.value?.takeIf { it.isActive }?.id
                        clearAllPendingStartsLocked()
                        pendingCompensations.clear()
                        terminalInstances.clear()
                        seenRunGenerations.clear()
                        instanceEpochs.clear()
                        instanceBinding.clearExtras()
                    }
                    synchronized(queueLock) {
                        mcpQueue.clearAfterDataCleared()
                        drainWorkClaimed = false
                        drainClaimedDeferred = null
                        drainRequested = false
                    }
                    synchronized(deferredLock) {
                        deferredInstructions.clear()
                        deferredTerminalOwners.clear()
                        deferredRevokedOwners.clear()
                    }
                    synchronized(cancelProtectionLock) {
                        pendingCancelProtections.clear()
                        cancellingProtections.clear()
                    }
                    synchronized(dataWriteLock) {
                        automationCancelTokens.clear()
                    }
                    synchronized(unassociatedJournalLock) {
                        unknownEpochCancelMarkers.clear()
                    }
                    // H14-04: journal clear commit/exception must be reported as an incomplete
                    // clear (retryable) instead of silently reporting success while old markers
                    // (possibly containing old task identities) remain persisted.
                    journalClearFailed = !journalClearChecked()
                    dataClearFailure = null
                    dataClearListenerError = if (journalClearFailed) "取消保护日志清除失败" else null
                }
            }
            val failure = clearFailure
            if (failure != null) {
                dataClearFailure = failure
                clearAttemptFailed = true
                val detail = failure.message ?: failure.javaClass.simpleName
                return@synchronized DataClearReceipt(
                    cleared = false,
                    error = "清除本地数据失败：$detail；本地数据保持不变，可重试",
                    cleanupPending = false,
                )
            }
            var postError: String? = null
            try {
                attentionHold.reset()
                val active = activeId
                if (active != null) {
                    // H19-01: clear-success path revokes run permission/Job directly and never
                    // enters the synchronous observer/cancel-protection wait path (a frozen clear
                    // must not deadlock against an observer waiting for this transaction).
                    runCatching { revokeActiveForDataClear(active) }.onFailure { t ->
                        postError = "取消旧任务失败：${t.message ?: t.javaClass.simpleName}"
                    }
                    instanceBinding.withLock {
                        if (_current.value?.id == active) _current.value = null
                        if (record?.id == active) record = null
                        instanceBinding.finish(active) {}
                    }
                } else {
                    instanceBinding.withLock {
                        val current = _current.value
                        if (current != null && !current.isActive) {
                            _current.value = null
                        }
                    }
                }
                record = null
                runJob = null
                runJobOwnerId = null
            } catch (t: Throwable) {
                postError = "清理旧任务状态失败：${t.message ?: t.javaClass.simpleName}"
            }
            // H14-04: journal clear failure is tracked separately from listener cleanup so the
            // explicit journal cleanup retry can clear its own queryable fault.
            var listenerCleanupOk = true
            val postErrorFromJournal =
                if (journalClearFailed) "取消保护日志尚未清除，可重试" else null
            // H10-02/M12-01: reset scheduler/other local state after the shared barrier has been
            // released (listeners must never acquire the shared barrier in reverse lock order).
            beforeDataClearListenersHook?.let { runCatching { it() } }
            dataClearListeners.forEach { listener ->
                val result = runCatching { listener() }
                if (result.isFailure) {
                    listenerCleanupOk = false
                    if (postError == null) {
                        val t = result.exceptionOrNull()
                        postError = "本地清理异常：${t?.message ?: t?.javaClass?.simpleName ?: "未知错误"}"
                    }
                } else if (result.getOrNull() == false) {
                    listenerCleanupOk = false
                    if (postError == null) postError = "本地清理尚未完成，将自动重试"
                }
            }
            val overallOk = listenerCleanupOk && !journalClearFailed
            val receiptError = listOfNotNull(postError, postErrorFromJournal).joinToString("；")
                .ifBlank { if (overallOk) null else "本地清理尚未完成，将自动重试" }
            dataClearListenerError = if (listenerCleanupOk) null else postError
            DataClearReceipt(
                cleared = true,
                error = receiptError,
                cleanupPending = !overallOk,
            )
        } finally {
            if (cleanupGateSet) {
                synchronized(dataClearCleanupLock) {
                    dataClearCleanupPending = false
                    (dataClearCleanupLock as Object).notifyAll()
                }
            }
            endDataClearFreeze()
            // H18-02: after a failed clear the old generation is still authoritative: retry
            // retained cancel protection/compensation persistence and resume scheduled work.
            if (clearAttemptFailed) {
                runCatching { retryPendingCompensations() }
                runCatching { retryPendingCancelJournalCleanupIfNeeded() }
            }
            val drainPending = synchronized(queueLock) {
                val pending = drainRequestedAfterFreeze
                drainRequestedAfterFreeze = false
                pending
            }
            if (clearAttemptFailed || drainPending) {
                runCatching { requestMcpQueueDrain() }
            }
        }
    }

    private sealed class OmittedTaskTarget {
        data class Active(val state: ActiveTaskState) : OmittedTaskTarget()
        data class Pending(val pending: PendingStart) : OmittedTaskTarget()
        data class Compensation(val entry: PendingCompensation) : OmittedTaskTarget()
        data class QueueStarting(val id: String) : OmittedTaskTarget()
        data class Cancelling(val id: String) : OmittedTaskTarget()
        data class Protected(val id: String) : OmittedTaskTarget()
        data class CurrentTerminal(val state: ActiveTaskState) : OmittedTaskTarget()
        data object None : OmittedTaskTarget()
    }

    /**
     * H6-02/M7-03: omitted task_id resolution order — active instance -> latest revocable
     * starting/pending instance -> historical terminal. MUST be called under the instance lock.
     */
    private fun resolveOmittedTaskTargetLocked(): OmittedTaskTarget {
        val current = _current.value
        if (current != null && current.isActive) return OmittedTaskTarget.Active(current)
        val cancellingId = latestCancellingOrProtectedId()
        if (cancellingId != null) {
            val inProgress = synchronized(cancelProtectionLock) {
                cancellingProtectionForLocked(cancellingId) != null
            }
            return if (inProgress) OmittedTaskTarget.Cancelling(cancellingId)
            else OmittedTaskTarget.Protected(cancellingId)
        }
        val pending = pendingStarts.values
            .asSequence()
            .filter {
                !it.cancelled && !it.compensationPending &&
                    !revokedPendingStarts.containsKey(it.internalId)
            }
            .maxByOrNull { it.token }
        if (pending != null) return OmittedTaskTarget.Pending(pending)
        val compensation = pendingCompensations.values.lastOrNull()
        if (compensation != null) return OmittedTaskTarget.Compensation(compensation)
        val queueStarting = mcpQueue.startingTaskId()
        if (queueStarting != null) return OmittedTaskTarget.QueueStarting(queueStarting)
        if (current != null) return OmittedTaskTarget.CurrentTerminal(current)
        return OmittedTaskTarget.None
    }

    private fun cancelPendingStartReceipt(pending: PendingStart, source: String): TaskCancelReceipt {
        synchronized(dataWriteLock) {
            val canonical = pending.internalId
            val displayId = pending.externalId ?: pending.queueId ?: canonical
            val precheck = instanceBinding.withLock {
                val current = pendingStarts[canonical]
                if (current == null || current.token != pending.token || current.committed) null else current
            }
            if (precheck == null) {
                return resolveCancelStatusReceipt(displayId, source)
            }
            // H16-02: begin in-progress protection BEFORE pending.cancelled becomes visible.
            val token = beginCancellingProtection(
                canonical,
                listOf(pending.externalId, pending.queueId, displayId),
                source,
            )
            try {
                val live = instanceBinding.withLock {
                    val current = pendingStarts[canonical]
                    if (current == null || current.token != pending.token || current.committed) {
                        null
                    } else {
                        current.cancelled = true
                        if (current.cancelSource == null) current.cancelSource = source
                        current
                    }
                } ?: return resolveCancelStatusReceipt(displayId, source)
                if (live.queueId != null) {
                    synchronized(queueLock) {
                        mcpQueue.cancelQueuedTicket(live.queueId, source, cancelReasonLabel(source))
                    }
                }
                val persisted = if (live.epoch == dataClearEpoch) {
                    persistPendingStartCancelDurablyLocked(live, live.cancelSource ?: source)
                } else {
                    true
                }
                return if (persisted) {
                    TaskCancelReceipt(
                        status = TaskCancelStatus.CANCELLED,
                        taskId = live.externalId ?: live.queueId ?: canonical,
                        cancelReason = live.cancelSource ?: source,
                        message = cancelReasonLabel(live.cancelSource ?: source),
                        accepted = true,
                    )
                } else {
                    pendingReceiptFor(canonical, live.externalId ?: live.queueId ?: canonical, source)
                }
            } finally {
                endCancellingProtection(canonical, token)
            }
        }
    }

    /**
     * H12-03/H14-01: a pending-start cancellation must ALWAYS persist a durable fact, including
     * when the initial task row has not been inserted yet. Order: cancel active row -> create
     * CANCELLED placeholder + alias -> fall back to fail-closed cancel marker/protection journal.
     * Caller MUST hold [dataWriteLock].
     */
    private fun persistPendingStartCancelDurablyLocked(pending: PendingStart, source: String): Boolean {
        if (pending.epoch != dataClearEpoch) return false
        val effectiveSource = source.ifBlank {
            pending.cancelSource?.takeIf { it.isNotBlank() } ?: "cancelled_before_start"
        }
        testCrashPoint("after_pending_cancel_mark")
        val external = pending.externalId?.takeIf { it.isNotBlank() && it != pending.internalId }
        // H19-05: journal success is ONLY a crash-recovery basis. The complete fact (task row
        // CANCELLED + alias + idempotency closure + cleanup intent) must be confirmed before
        // reporting cancellation success; otherwise install a queryable FINALIZE_CANCEL ticket.
        val journalError = try {
            cancelMarkerJournal.put(
                DurableCancelMarker(
                    taskId = pending.internalId,
                    source = effectiveSource,
                    externalId = external,
                    dataEpoch = dataClearEpoch,
                )
            )
            null
        } catch (t: Throwable) {
            t
        }
        val rowResult = runCatching { db.getTask(pending.internalId) }
        val rowReadError = rowResult.exceptionOrNull()
        if (rowReadError != null) {
            installStartingCancelCompensationLocked(
                internalId = pending.internalId,
                source = effectiveSource,
                externalId = external,
                queueId = pending.queueId,
                instruction = pending.instruction,
                taskSaved = false,
                cause = IllegalStateException(
                    "取消任务行读取失败：${rowReadError.message ?: rowReadError.javaClass.simpleName}",
                ),
            )
            return false
        }
        val row = rowResult.getOrNull()
        if (row != null && row.status != TaskStatus.CANCELLED && !row.status.isTerminal) {
            val updated = runCatching {
                db.cancelTaskIfActive(
                    id = pending.internalId,
                    source = effectiveSource,
                    finishedAt = System.currentTimeMillis(),
                    summary = cancelReasonLabel(effectiveSource),
                )
            }.getOrDefault(false)
            if (!updated) {
                val latestResult = runCatching { db.getTask(pending.internalId) }
                val latestError = latestResult.exceptionOrNull()
                if (latestError != null) {
                    installStartingCancelCompensationLocked(
                        internalId = pending.internalId,
                        source = effectiveSource,
                        externalId = external,
                        queueId = pending.queueId,
                        instruction = pending.instruction,
                        taskSaved = true,
                        cause = IllegalStateException(
                            "取消任务行复读失败：${latestError.message ?: latestError.javaClass.simpleName}",
                        ),
                    )
                    return false
                }
                if (latestResult.getOrNull()?.status != TaskStatus.CANCELLED) {
                    installStartingCancelCompensationLocked(
                        internalId = pending.internalId,
                        source = effectiveSource,
                        externalId = external,
                        queueId = pending.queueId,
                        instruction = pending.instruction,
                        taskSaved = true,
                        cause = IllegalStateException("取消任务行尚未收口为 CANCELLED"),
                    )
                    return false
                }
            }
        } else if (row != null && row.status != TaskStatus.CANCELLED) {
            // Existing terminal non-cancel row: cannot be turned into a cancellation success.
            installStartingCancelCompensationLocked(
                internalId = pending.internalId,
                source = effectiveSource,
                externalId = external,
                queueId = pending.queueId,
                instruction = pending.instruction,
                taskSaved = true,
                cause = IllegalStateException("取消目标任务行已处于其他终态"),
            )
            return false
        }
        // Row absent (first INSERT not executed), RUNNING cancelled above, or already CANCELLED:
        // share the same complete closure check (creates CANCELLED placeholder/alias when absent).
        // H19-05: taskSaved reflects whether a row already existed; a placeholder created here is
        // part of the confirmed fact, but a still-pending admission must not claim it inserted one.
        val completed = completeStartingCancelFactLocked(
            internalId = pending.internalId,
            source = effectiveSource,
            externalId = external,
            queueId = pending.queueId,
            instruction = pending.instruction,
            taskSaved = row != null,
        )
        return completed
    }

    /**
     * H14-01/M16-01: durable FINALIZE_CANCEL cleanup intent for a cancelled STARTING instance. On
     * restart this resumes idempotent row/alias closure and clears any late-bound idempotency
     * owner. Failures are returned (never swallowed) so callers keep compensation/marker intact.
     */
    private fun persistStartCancelCleanupIntentLocked(
        internalId: String,
        externalId: String?,
        queueId: String?,
        instruction: String,
        source: String,
        taskSaved: Boolean = true,
    ): Throwable? {
        val external = externalId?.takeIf { it.isNotBlank() && it != internalId }
        return runCatching {
            val idem = db.loadMcpIdempotencyRecords().firstOrNull {
                it.internalId == internalId ||
                    (external != null && it.internalId == null && it.taskId == external)
            }
            db.saveTaskCompensation(
                TaskCompensationRecord(
                    internalId = internalId,
                    externalId = external,
                    queueId = queueId?.takeIf { it.isNotBlank() },
                    instruction = instruction,
                    receipt = TaskCompensationReceipt(
                        recordId = internalId,
                        externalId = external,
                        internalId = internalId,
                        idempotencyKey = idem?.key,
                        aliasWritten = external != null,
                        taskSaved = taskSaved,
                        idempotencyBound = idem?.internalId == internalId,
                    ),
                    touchIdempotency = true,
                    mode = CompensationMode.FINALIZE_CANCEL.name,
                    cancelSource = source,
                    lastError = null,
                )
            )
        }.exceptionOrNull()
    }

    private fun persistStartCancelCleanupIntentLocked(pending: PendingStart, source: String): Throwable? =
        persistStartCancelCleanupIntentLocked(
            internalId = pending.internalId,
            externalId = pending.externalId,
            queueId = pending.queueId,
            instruction = pending.instruction,
            source = source,
        )

    /**
     * H18-07: complete cancellation fact closure = row CANCELLED + alias/idempotency repair +
     * durable cleanup intent. Journal success alone is only a crash-recovery basis; any failure
     * installs a queryable FINALIZE_CANCEL ticket and keeps the instance non-terminal.
     */
    private fun completeStartingCancelFactLocked(
        internalId: String,
        source: String,
        externalId: String?,
        queueId: String?,
        instruction: String,
        taskSaved: Boolean,
    ): Boolean {
        var failure: Throwable? = null
        // H19-05/M10-02: persist the cleanup intent BEFORE any destructive fact cleanup
        // (idempotency internal-binding release / row+alias rewrite). A failed intent leaves the
        // original row/alias/idempotency binding reconstructible and installs a retryable ticket.
        val intentError = persistStartCancelCleanupIntentLocked(
            internalId = internalId,
            externalId = externalId,
            queueId = queueId,
            instruction = instruction,
            source = source,
            taskSaved = taskSaved,
        )
        if (intentError != null) {
            failure = intentError
        } else {
            try {
                completeCancelledTaskFactLocked(
                    internalId = internalId,
                    externalId = externalId?.takeIf { it.isNotBlank() && it != internalId },
                    source = source,
                    instruction = instruction,
                    receipt = null,
                )
            } catch (t: Throwable) {
                failure = t
            }
        }
        if (failure == null) {
            val cleared = ensureCancelProtectionCleared(
                internalId = internalId,
                source = source,
                externalId = externalId?.takeIf { it.isNotBlank() && it != internalId },
                instruction = instruction,
                taskSaved = taskSaved,
                allowTerminalCancel = true,
                memoryTerminal = true,
                terminalFactConfirmed = true,
            )
            if (cleared) {
                // Full fact + protection closure confirmed: the crash-recovery intent is no
                // longer needed and must not resurrect as a pending compensation after restart.
                runCatching { db.deleteTaskCompensation(internalId) }
            }
            return cleared
        }
        installStartingCancelCompensationLocked(
            internalId = internalId,
            source = source,
            externalId = externalId,
            queueId = queueId,
            instruction = instruction,
            taskSaved = taskSaved,
            cause = failure,
        )
        return false
    }

    /**
     * H18-07: immediately install a queryable in-memory FINALIZE_CANCEL ticket plus fail-closed
     * protection when the first complete cancel fact cannot be confirmed. Journal persistence is
     * retained as crash-recovery evidence but no longer reports success by itself.
     */
    private fun installStartingCancelCompensationLocked(
        internalId: String,
        source: String,
        externalId: String?,
        queueId: String?,
        instruction: String,
        taskSaved: Boolean,
        cause: Throwable,
    ): Boolean {
        val effectiveSource = source.ifBlank { "cancelled_before_start" }
        val external = externalId?.takeIf { it.isNotBlank() && it != internalId }
        // Best-effort DB row marker before the journal basis (row update may legitimately fail).
        if (taskSaved) runCatching { db.markTaskCancelRequested(internalId, effectiveSource) }
        val journalOk = persistCancelFallbackJournalProtectionLocked(
            internalId = internalId,
            source = effectiveSource,
            externalId = external,
            instruction = instruction,
            taskSaved = taskSaved,
            cause = cause,
        )
        val draft = PendingCompensation(
            internalId = internalId,
            externalId = external,
            queueId = queueId?.takeIf { it.isNotBlank() },
            instruction = instruction,
            receipt = TaskStartAdmission.Receipt(
                recordId = internalId,
                externalId = external,
                internalId = internalId,
                idempotencyKey = null,
                aliasWritten = external != null,
                taskSaved = taskSaved,
                idempotencyBound = false,
            ),
            touchIdempotency = true,
            mode = CompensationMode.FINALIZE_CANCEL,
            epoch = dataClearEpoch,
            cancelSource = effectiveSource,
            lastError = null,
            retainPendingStart = true,
        )
        val existing = instanceBinding.withLock { pendingCompensations[internalId] }
        if (existing == null || existing.mode != CompensationMode.FINALIZE_CANCEL) {
            val persistError = persistCompensationIntentLocked(draft)
            val message = listOfNotNull(
                "取消收口未完成：${cause.message ?: cause.javaClass.simpleName}",
                if (journalOk) null else "取消保护日志写入失败",
                persistError?.let { compensationIntentErrorMessage(it) },
            ).joinToString("；")
            instanceBinding.withLock {
                installPendingCompensationLocked(draft.copy(lastError = message))
            }
            updateCancelProtection(internalId) { entry ->
                entry.closurePending = true
                entry.allowTerminalCancel = entry.allowTerminalCancel || taskSaved
                entry.lastError = message
            }
        } else {
            updateCancelProtection(internalId) { entry ->
                entry.closurePending = true
                entry.lastError = "取消收口未完成：${cause.message ?: cause.javaClass.simpleName}"
            }
        }
        return journalOk
    }

    /**
     * M16-01/H18-07: persist the atomic journal fallback and keep a fail-closed retryable protection
     * entry when alias/idempotency/row completion failed. The journal being durable is only a
     * crash-recovery basis; [closurePending] keeps the instance non-terminal until full closure.
     */
    private fun persistCancelFallbackJournalProtectionLocked(
        internalId: String,
        source: String,
        externalId: String?,
        instruction: String,
        taskSaved: Boolean,
        cause: Throwable,
        closurePending: Boolean = true,
    ): Boolean {
        val external = externalId?.takeIf { it.isNotBlank() && it != internalId }
        val journalError = try {
            cancelMarkerJournal.put(
                DurableCancelMarker(
                    taskId = internalId,
                    source = source,
                    externalId = external,
                    dataEpoch = dataClearEpoch,
                )
            )
            null
        } catch (t: Throwable) {
            t
        }
        val errorText = buildString {
            append("取消保护持久化失败：${cause.message ?: cause.javaClass.simpleName}")
            journalError?.let {
                append("；取消保护日志写入失败：${it.message ?: it.javaClass.simpleName}")
            }
        }
        rememberCancelProtection(
            internalId = internalId,
            source = source,
            externalId = externalId,
            instruction = instruction,
            taskSaved = taskSaved,
            allowTerminalCancel = false,
            memoryTerminal = false,
            dbMarkerPersisted = false,
            journalPersisted = journalError == null,
            lastError = errorText,
            closurePending = closurePending,
        )
        return journalError == null
    }

    /**
     * H14-01: a STARTING queue head may be cancelled before its TaskEngine pending ticket is even
     * registered. Persist a durable cancellation fact keyed by the queue/task id so a restart
     * cannot lose the accepted cancellation. Caller MUST hold [dataWriteLock].
     */
    private fun persistTasklessStartingCancelLocked(id: String, source: String): Boolean {
        if (id.isBlank()) return false
        val effectiveSource = source.ifBlank { "cancelled_before_start" }
        val row = runCatching { db.getTask(id) }.getOrNull()
        if (row?.status == TaskStatus.CANCELLED) {
            val external = row?.let { runCatching { db.getMcpTaskExternalId(id) }.getOrNull() }
                ?.takeIf { it.isNotBlank() && it != id }
            return completeStartingCancelFactLocked(
                internalId = id,
                source = effectiveSource,
                externalId = external,
                queueId = null,
                instruction = "",
                taskSaved = true,
            )
        }
        if (row != null && !row.status.isTerminal) {
            val updated = runCatching {
                db.cancelTaskIfActive(id, effectiveSource, System.currentTimeMillis(), cancelReasonLabel(effectiveSource))
            }.getOrDefault(false)
            if (updated) {
                val external = runCatching { db.getMcpTaskExternalId(id) }.getOrNull()
                    ?.takeIf { it.isNotBlank() && it != id }
                return completeStartingCancelFactLocked(
                    internalId = id,
                    source = effectiveSource,
                    externalId = external,
                    queueId = null,
                    instruction = "",
                    taskSaved = true,
                )
            }
        }
        val placeholderError = try {
            completeCancelledTaskFactLocked(id, null, effectiveSource, "", receipt = null)
            null
        } catch (t: Throwable) {
            t
        }
        if (placeholderError == null) {
            return completeStartingCancelFactLocked(
                internalId = id,
                source = effectiveSource,
                externalId = null,
                queueId = null,
                instruction = "",
                taskSaved = true,
            )
        }
        installStartingCancelCompensationLocked(
            internalId = id,
            source = effectiveSource,
            externalId = null,
            queueId = null,
            instruction = "",
            taskSaved = row != null,
            cause = placeholderError,
        )
        return false
    }

    /**
     * H8-06: local exact-instance cancel. In-memory instances (active/pending/queue/NEEDS_USER)
     * are cancelled without waiting for startup recovery; only the DB fallback depends on it.
     */
    fun cancelLocalTaskById(taskId: String?, source: String): Boolean =
        cancelLocalTaskByIdWithReceipt(taskId, source).accepted

    /** M16-06: structured local cancellation receipt (in-memory first, DB fallback). */
    fun cancelLocalTaskByIdWithReceipt(taskId: String?, source: String): TaskCancelReceipt {
        retryPendingCompensations()
        val requested = taskId?.takeIf { it.isNotBlank() }
        val resolved = requested?.let { resolveTaskAlias(it) ?: it }
        if (requested != null) afterCancelResolveAliasHook?.let { runCatching { it() } }
        val local = cancelInMemoryById(requested, resolved, source)
        if (local != null) return local
        return cancelTaskByIdWithReceipt(requested, source)
    }

    fun cancelTaskById(taskId: String?, source: String): Boolean =
        cancelTaskByIdWithReceipt(taskId, source).accepted

    /** M16-06/H16-02: structured cancellation receipt consumed by MCP/voice/web callers. */
    fun cancelTaskByIdWithReceipt(taskId: String?, source: String): TaskCancelReceipt {
        if (attemptStartupRecovery().not()) {
            // M14-02: even while startup recovery is unavailable, retry accepted-cancel
            // persistence under the write barrier; storage recovery can then close CANCELLED.
            retryPendingCompensations()
            if (attemptStartupRecovery().not()) {
                // In-memory local cancels still work (H8-06) while recovery is unavailable.
                val requested = taskId?.takeIf { it.isNotBlank() }
                val resolved = requested?.let { resolveTaskAlias(it) ?: it }
                return cancelInMemoryById(requested, resolved, source)
                    ?: TaskCancelReceipt(TaskCancelStatus.NOT_FOUND, taskId = requested, cancelReason = source)
            }
        }
        retryPendingCompensations()
        return cancelTaskByIdUnlockedReceipt(taskId, source)
    }

    private fun cancelTaskByIdUnlockedReceipt(taskId: String?, source: String): TaskCancelReceipt {
        val requested = taskId?.takeIf { it.isNotBlank() }
        val resolved = requested?.let { resolveTaskAlias(it) ?: it }
        if (requested != null) afterCancelResolveAliasHook?.let { runCatching { it() } }
        val local = cancelInMemoryById(requested, resolved, source)
        if (local != null) return local
        if (requested == null) return resolveCancelStatusReceipt(null, source)
        val effectiveId = resolved ?: requested
        // M5-08/N3-H01: atomic conditional UPDATE (only non-terminal rows can become CANCELLED).
        // A DB-only cancellation is acknowledged only after this persisted update succeeds.
        val updated = synchronized(dataWriteLock) {
            runCatching {
                db.cancelTaskIfActive(
                    id = effectiveId,
                    source = source,
                    finishedAt = System.currentTimeMillis(),
                    summary = cancelReasonLabel(source),
                )
            }.getOrDefault(false)
        }
        if (updated) {
            return TaskCancelReceipt(
                status = TaskCancelStatus.CANCELLED,
                taskId = requested,
                cancelReason = source,
                message = cancelReasonLabel(source),
                accepted = true,
                internalTaskId = effectiveId,
            )
        }
        val row = runCatching { db.getTask(effectiveId) }.getOrNull()
        if (row?.status == TaskStatus.CANCELLED) {
            return TaskCancelReceipt(
                status = TaskCancelStatus.CANCELLED,
                taskId = requested,
                cancelReason = row.cancelReason ?: source,
                message = cancelReasonLabel(row.cancelReason ?: source),
                accepted = false,
                internalTaskId = effectiveId,
            )
        }
        return cancelProtectionPendingReceipt(effectiveId, requested, source)
            ?: resolveCancelStatusReceipt(effectiveId, source)
    }

    private fun pendingCancelProtectionReceipt(
        internalId: String,
        displayId: String?,
        source: String,
    ): TaskCancelReceipt? {
        val entry = synchronized(cancelProtectionLock) {
            pendingProtectionForLocked(internalId)?.takeIf { isFaultProtectionEntry(it) }?.copy()
        } ?: return null
        return TaskCancelReceipt(
            status = TaskCancelStatus.PERSISTENCE_PENDING,
            taskId = displayId ?: entry.externalId ?: internalId,
            cancelReason = entry.source.ifBlank { source },
            message = entry.lastError?.takeIf { it.isNotBlank() } ?: "取消持久化失败，可重试",
            errorCode = "persistence_unavailable",
            retryable = true,
            accepted = false,
            internalTaskId = internalId,
        )
    }

    private fun pendingReceiptFor(internalId: String, displayId: String?, source: String): TaskCancelReceipt =
        pendingCancelProtectionReceipt(internalId, displayId, source) ?: TaskCancelReceipt(
            status = TaskCancelStatus.PERSISTENCE_PENDING,
            taskId = displayId,
            cancelReason = source,
            message = "取消持久化失败，可重试",
            errorCode = "persistence_unavailable",
            retryable = true,
            accepted = false,
        )

    private fun cancelProtectionPendingReceipt(
        internalId: String,
        displayId: String?,
        source: String,
    ): TaskCancelReceipt? = pendingCancelProtectionReceipt(internalId, displayId, source)

    private fun resolveCancelStatusReceipt(
        id: String?,
        source: String,
        alreadyRetried: Boolean = false,
    ): TaskCancelReceipt {
        if (!alreadyRetried) runCatching { retryPendingCompensations() }
        val status = if (id != null) statusFor(id) else statusFor(null)
        if (status != null) {
            val reason = status.cancelReason ?: source
            if (status.terminal && status.status == TaskStatus.CANCELLED.wire) {
                return TaskCancelReceipt(
                    status = TaskCancelStatus.CANCELLED,
                    taskId = status.taskId,
                    cancelReason = reason,
                    message = status.summary ?: cancelReasonLabel(reason),
                    accepted = false,
                )
            }
            if (status.compensationPending || status.errorCode == "persistence_unavailable") {
                return TaskCancelReceipt(
                    status = TaskCancelStatus.PERSISTENCE_PENDING,
                    taskId = status.taskId,
                    cancelReason = reason,
                    message = status.summary ?: status.error ?: "取消持久化失败，可重试",
                    errorCode = "persistence_unavailable",
                    retryable = true,
                    accepted = false,
                )
            }
        }
        val protectedId = id ?: latestCancellingOrProtectedId()
        if (protectedId != null) {
            pendingCancelProtectionReceipt(protectedId, protectedId, source)?.let { return it }
            inProgressCancelReceipt(id ?: protectedId, source, id, protectedId)?.let { return it }
        }
        return TaskCancelReceipt(
            status = TaskCancelStatus.NOT_FOUND,
            taskId = id,
            cancelReason = source,
            accepted = false,
        )
    }

    /**
     * M17-05: terminal receipts must never mask an existing failure protection or an in-progress
     * cancellation, and must report the instance's real cancel reason rather than this call's
     * source.
     */
    private fun terminalCancelReceipt(
        internalId: String?,
        requestedId: String?,
        source: String,
        memoryStatus: TaskStatus,
        memoryReason: String? = null,
    ): TaskCancelReceipt {
        val snapshot = cancelProtectionSnapshotFor(internalId, requestedId)
        val fault = snapshot.fault
        if (fault != null) {
            val id = internalId ?: requestedId
            pendingCancelProtectionReceipt(id ?: "", requestedId ?: id, source)?.let { return it }
            return TaskCancelReceipt(
                status = TaskCancelStatus.PERSISTENCE_PENDING,
                taskId = requestedId ?: fault.externalId ?: id,
                cancelReason = fault.source.ifBlank { source },
                message = fault.lastError?.takeIf { it.isNotBlank() } ?: "取消持久化失败，可重试",
                errorCode = "persistence_unavailable",
                retryable = true,
                accepted = false,
            )
        }
        snapshot.cancelling?.let { cancelling ->
            inProgressCancelReceipt(
                requestedId ?: internalId ?: cancelling.internalId,
                cancelling.source,
                internalId,
                requestedId,
                cancelling.internalId,
            )?.let { return it }
            return TaskCancelReceipt(
                status = TaskCancelStatus.REQUESTED,
                taskId = requestedId ?: internalId ?: cancelling.internalId,
                cancelReason = cancelling.source,
                message = "已请求终止，正在取消",
                accepted = false,
            )
        }
        val cancelled = memoryStatus == TaskStatus.CANCELLED
        val actualReason = if (cancelled) {
            memoryReason?.takeIf { it.isNotBlank() }
                ?: internalId?.let { runCatching { db.getTask(it)?.cancelReason }.getOrNull() }
                    ?.takeIf { it.isNotBlank() }
                ?: source
        } else {
            null
        }
        return TaskCancelReceipt(
            status = if (cancelled) TaskCancelStatus.CANCELLED else TaskCancelStatus.NOT_FOUND,
            taskId = requestedId ?: internalId,
            cancelReason = actualReason,
            message = if (cancelled) cancelReasonLabel(actualReason ?: source) else null,
            accepted = false,
            internalTaskId = internalId,
        )
    }

    /** Returns null when no in-memory instance matched (caller may fall back to DB). */
    private fun cancelInMemoryById(
        requested: String?,
        resolved: String?,
        source: String,
    ): TaskCancelReceipt? {
        if (requested == null) {
            // H6-02/M7-03: omitted id freezes one exact target under the instance lock:
            // active instance -> latest revocable starting instance -> historical terminal.
            val target = instanceBinding.withLock { resolveOmittedTaskTargetLocked() }
            afterOmittedCancelTargetResolveHook?.let { runCatching { it() } }
            val targetIds = when (target) {
                is OmittedTaskTarget.Active -> listOf(target.state.id)
                is OmittedTaskTarget.Pending ->
                    listOf(target.pending.internalId, target.pending.externalId, target.pending.queueId)
                is OmittedTaskTarget.Compensation ->
                    listOf(target.entry.internalId, target.entry.externalId, target.entry.queueId)
                is OmittedTaskTarget.QueueStarting -> listOf(target.id)
                is OmittedTaskTarget.Cancelling -> listOf(target.id)
                is OmittedTaskTarget.Protected -> listOf(target.id)
                is OmittedTaskTarget.CurrentTerminal -> listOf(target.state.id)
                OmittedTaskTarget.None -> emptyList()
            }
            inProgressCancelReceipt(
                targetIds.firstOrNull { it?.isNotBlank() == true },
                source,
                *targetIds.toTypedArray(),
            )?.let { return it }
            return when (target) {
                is OmittedTaskTarget.Active -> cancelExactWithReceipt(target.state.id, source)
                is OmittedTaskTarget.Pending -> cancelPendingStartReceipt(target.pending, source)
                is OmittedTaskTarget.Compensation -> TaskCancelReceipt(
                    status = TaskCancelStatus.PERSISTENCE_PENDING,
                    taskId = compensationDisplayId(target.entry, null),
                    cancelReason = compensationCancelSource(target.entry),
                    message = target.entry.lastError ?: "任务启动回滚尚未完成，暂时无法取消",
                    errorCode = "persistence_unavailable",
                    retryable = true,
                    accepted = false,
                )
                is OmittedTaskTarget.QueueStarting -> {
                    val receipt = cancelQueuedWithPendingReceipt(target.id, source)
                    if (receipt != null) return receipt
                    // M17-03: never re-resolve the latest omitted target (could be a successor B);
                    // fall back only on the exact frozen target id.
                    cancelInMemoryById(target.id, resolveTaskAlias(target.id) ?: target.id, source)
                        ?: resolveCancelStatusReceipt(target.id, source)
                }
                is OmittedTaskTarget.Cancelling -> cancelInMemoryById(target.id, target.id, source)
                    ?: resolveCancelStatusReceipt(target.id, source)
                is OmittedTaskTarget.Protected -> resolveCancelStatusReceipt(target.id, source)
                is OmittedTaskTarget.CurrentTerminal ->
                    if (target.state.status == TaskStatus.NEEDS_USER) {
                        cancelNeedsUserInstanceReceipt(target.state.id, source)
                    } else {
                        terminalCancelReceipt(
                            target.state.id, null, source, target.state.status, target.state.cancelReason,
                        )
                    }
                OmittedTaskTarget.None -> resolveCancelStatusReceipt(null, source)
            }
        }
        val effectiveId = resolved ?: requested
        inProgressCancelReceipt(requested, source, requested, effectiveId)?.let { return it }
        val compensation = instanceBinding.withLock {
            findPendingCompensationLocked(requested) ?: findPendingCompensationLocked(effectiveId)
        }
        if (compensation != null) {
            return TaskCancelReceipt(
                status = TaskCancelStatus.PERSISTENCE_PENDING,
                taskId = compensationDisplayId(compensation, requested),
                cancelReason = compensationCancelSource(compensation),
                message = compensation.lastError ?: "任务启动回滚尚未完成，暂时无法取消",
                errorCode = "persistence_unavailable",
                retryable = true,
                accepted = false,
            )
        }
        var ticketInternalId: String? = null
        var ticketAliases: List<String> = emptyList()
        synchronized(dataWriteLock) {
            val pendingSnapshot = instanceBinding.withLock {
                findPendingStartLocked(requested) ?: findPendingStartLocked(effectiveId)
            }
            ticketInternalId = pendingSnapshot?.internalId
            ticketAliases = listOfNotNull(
                pendingSnapshot?.internalId,
                pendingSnapshot?.externalId,
                pendingSnapshot?.queueId,
            )
            val initialCanonical = pendingSnapshot?.internalId ?: requested
            val aliases = buildList {
                add(requested); add(effectiveId)
                pendingSnapshot?.let {
                    add(it.internalId); add(it.externalId); add(it.queueId)
                }
            }
            // H16-02: register the non-terminal in-progress protection BEFORE the queue publishes
            // its CANCELLED terminal or pending.cancelled becomes visible.
            var activeCanonical = initialCanonical
            var token = beginCancellingProtection(activeCanonical, aliases, source)
            var ended = false
            try {
                fun ensureCanonical(internalId: String, extraAliases: Collection<String?>) {
                    // H18-03: migrate the token + full alias set atomically (never end->begin).
                    val merged = aliases + extraAliases.filterNotNull() +
                        listOf(requested, effectiveId, activeCanonical, internalId)
                    token = migrateCancellingProtectionLocked(
                        currentInternalId = activeCanonical,
                        token = token,
                        targetInternalId = internalId,
                        extraAliases = merged,
                        fallbackSource = source,
                    )
                    activeCanonical = internalId
                }
                fun finishInProgress() {
                    if (!ended) {
                        endCancellingProtection(activeCanonical, token)
                        ended = true
                    }
                }
                val queueCancel = synchronized(queueLock) {
                    mcpQueue.cancelQueuedTicket(requested, source, cancelReasonLabel(source))
                }
                afterQueueCancelHook?.let { runCatching { it() } }
                when (queueCancel) {
                    is McpQueueCancelOutcome.Waiting -> {
                        finishInProgress()
                        return TaskCancelReceipt(
                            status = TaskCancelStatus.CANCELLED,
                            taskId = requested,
                            cancelReason = source,
                            message = cancelReasonLabel(source),
                            accepted = true,
                        )
                    }
                    is McpQueueCancelOutcome.Starting -> {
                        // H16-01: frozen Starting ticket type — never re-read `starting` later.
                        // H18-03: extend/migrate the cancellation protection to the internal id
                        // BEFORE pending.cancelled becomes visible (no unprotected window).
                        val pendingCandidate = instanceBinding.withLock {
                            val pending = findPendingStartLocked(requested) ?: findPendingStartLocked(effectiveId)
                            if (pending != null && !pending.committed && !pending.compensationPending) pending else null
                        }
                        if (pendingCandidate != null) {
                            ensureCanonical(
                                pendingCandidate.internalId,
                                listOf(pendingCandidate.externalId, pendingCandidate.queueId),
                            )
                        }
                        val pendingCancelled = pendingCandidate?.let { candidate ->
                            instanceBinding.withLock {
                                val pending = pendingStarts[candidate.internalId]
                                if (pending != null && pending.token == candidate.token &&
                                    !pending.committed && !pending.compensationPending &&
                                    !pending.cancelled
                                ) {
                                    pending.cancelled = true
                                    if (pending.cancelSource == null) pending.cancelSource = source
                                    pending
                                } else {
                                    null
                                }
                            }
                        } ?: pendingCandidate?.takeIf { it.cancelled }
                        val persisted = when {
                            pendingCancelled != null && pendingCancelled.epoch == dataClearEpoch ->
                                persistPendingStartCancelDurablyLocked(
                                    pendingCancelled,
                                    pendingCancelled.cancelSource ?: source,
                                )
                            pendingCancelled != null -> true
                            else -> persistTasklessStartingCancelLocked(requested, source)
                        }
                        finishInProgress()
                        val displayId = pendingCancelled?.externalId ?: requested
                        return if (persisted) {
                            TaskCancelReceipt(
                                status = TaskCancelStatus.CANCELLED,
                                taskId = displayId,
                                cancelReason = pendingCancelled?.cancelSource ?: source,
                                message = cancelReasonLabel(pendingCancelled?.cancelSource ?: source),
                                accepted = true,
                            )
                        } else {
                            pendingReceiptFor(activeCanonical, displayId, source)
                        }
                    }
                    is McpQueueCancelOutcome.NotFound, McpQueueCancelOutcome.StartingCommitted -> {
                        // M17-03: a committed ticket's identity chain (external/queue -> internal
                        // run id) must stay bound for the fallback below; never rely on the stale
                        // external id alone.
                        val ticketPending = instanceBinding.withLock {
                            findPendingStartLocked(requested) ?: findPendingStartLocked(effectiveId)
                        }
                        ticketPending?.let { pending ->
                            ticketInternalId = pending.internalId
                            ticketAliases = ticketAliases + listOfNotNull(
                                pending.internalId, pending.externalId, pending.queueId,
                            )
                        }
                        // H5-03/H6-01/H6-02/H8-01: explicit STARTING/exiting ticket cancellation
                        // while the exit decision and rollback share this barrier. If the ticket
                        // is not cancelable here, fall through to active/terminal/DB handling.
                        val pendingEligible = ticketPending?.takeIf {
                            !it.committed && !it.compensationPending
                        }
                        if (pendingEligible != null) {
                            // H18-03: protect internal+aliases BEFORE marking the ticket cancelled.
                            ensureCanonical(
                                pendingEligible.internalId,
                                listOf(pendingEligible.externalId, pendingEligible.queueId),
                            )
                        }
                        val pendingCancel = pendingEligible?.let { candidate ->
                            instanceBinding.withLock {
                                val pending = pendingStarts[candidate.internalId]
                                if (pending != null && pending.token == candidate.token &&
                                    !pending.committed && !pending.compensationPending
                                ) {
                                    if (!pending.cancelled) {
                                        pending.cancelled = true
                                        if (pending.cancelSource == null) pending.cancelSource = source
                                    }
                                    pending
                                } else {
                                    candidate.takeIf { it.cancelled }
                                }
                            }
                        }
                        if (pendingCancel != null) {
                            if (pendingCancel.queueId != null) {
                                synchronized(queueLock) {
                                    mcpQueue.cancelQueuedTicket(
                                        pendingCancel.queueId, source, cancelReasonLabel(source),
                                    )
                                }
                            }
                            val persisted = if (pendingCancel.epoch == dataClearEpoch) {
                                persistPendingStartCancelDurablyLocked(
                                    pendingCancel,
                                    pendingCancel.cancelSource ?: source,
                                )
                            } else {
                                true
                            }
                            finishInProgress()
                            val displayId = pendingCancel.externalId ?: requested
                            return if (persisted) {
                                TaskCancelReceipt(
                                    status = TaskCancelStatus.CANCELLED,
                                    taskId = displayId,
                                    cancelReason = pendingCancel.cancelSource ?: source,
                                    message = cancelReasonLabel(pendingCancel.cancelSource ?: source),
                                    accepted = true,
                                )
                            } else {
                                pendingReceiptFor(activeCanonical, displayId, source)
                            }
                        }
                        finishInProgress()
                    }
                }
            } finally {
                if (!ended) endCancellingProtection(activeCanonical, token)
            }
        }
        // M5-08/M17-03: in-memory state/generation is authoritative, but the target must be the
        // exact frozen ticket/alias identity chain (never re-selected by latest active instance).
        val candidateIds = LinkedHashSet<String>()
        candidateIds += requested
        candidateIds += effectiveId
        ticketInternalId?.takeIf { it.isNotBlank() }?.let { candidateIds += it }
        ticketAliases.filter { it.isNotBlank() }.forEach { candidateIds += it }
        runCatching { resolveTaskAlias(requested) }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { candidateIds += it }
        runCatching { resolveTaskAlias(effectiveId) }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { candidateIds += it }
        var memoryState: ActiveTaskState? = null
        var memoryTerminalStatus: TaskStatus? = null
        var memoryTerminalInternalId: String? = null
        instanceBinding.withLock {
            val current = _current.value
            if (current != null && candidateIds.any { it == current.id }) {
                memoryState = current
            }
            candidateIds.asSequence()
                .mapNotNull { id -> currentTerminalStatusLocked(id)?.let { id to it } }
                .firstOrNull()
                ?.let { (id, status) ->
                    memoryTerminalInternalId = id
                    memoryTerminalStatus = status
                }
            if (memoryTerminalStatus == null) {
                memoryState?.takeIf { !it.isActive }?.let {
                    memoryTerminalStatus = it.status
                    memoryTerminalInternalId = it.id
                }
            }
        }
        val state = memoryState
        if (state != null) {
            if (state.isActive) return cancelExactWithReceipt(state.id, source)
            if (state.status == TaskStatus.NEEDS_USER) {
                return cancelNeedsUserInstanceReceipt(state.id, source)
            }
            return terminalCancelReceipt(
                state.id, requested, source, state.status, state.cancelReason,
            )
        }
        if (memoryTerminalStatus != null) {
            val internal = memoryTerminalInternalId
            if (memoryTerminalStatus == TaskStatus.NEEDS_USER && internal != null) {
                return cancelNeedsUserInstanceReceipt(internal, source)
            }
            return terminalCancelReceipt(
                internal, requested, source, memoryTerminalStatus!!, null,
            )
        }
        return null
    }

    private fun cancelQueuedWithPendingReceipt(id: String, source: String): TaskCancelReceipt? {
        synchronized(dataWriteLock) {
            val pendingSnapshot = instanceBinding.withLock { findPendingStartLocked(id) }
            val initialCanonical = pendingSnapshot?.internalId ?: id
            val aliases = buildList {
                add(id)
                pendingSnapshot?.let {
                    add(it.internalId); add(it.externalId); add(it.queueId)
                }
            }
            var activeCanonical = initialCanonical
            var token = beginCancellingProtection(activeCanonical, aliases, source)
            var ended = false
            fun finishInProgress() {
                if (!ended) {
                    endCancellingProtection(activeCanonical, token)
                    ended = true
                }
            }
            fun switchCanonical(internalId: String, extra: Collection<String?>) {
                // H18-03: atomic token + alias migration under one cancelProtectionLock hold.
                token = migrateCancellingProtectionLocked(
                    currentInternalId = activeCanonical,
                    token = token,
                    targetInternalId = internalId,
                    extraAliases = aliases + extra.filterNotNull() +
                        listOf(id, activeCanonical, internalId),
                    fallbackSource = source,
                )
                activeCanonical = internalId
            }
            try {
                val outcome = synchronized(queueLock) {
                    mcpQueue.cancelQueuedTicket(id, source, cancelReasonLabel(source))
                }
                afterQueueCancelHook?.let { runCatching { it() } }
                if (outcome is McpQueueCancelOutcome.Waiting) {
                    finishInProgress()
                    return TaskCancelReceipt(
                        status = TaskCancelStatus.CANCELLED,
                        taskId = id,
                        cancelReason = source,
                        message = cancelReasonLabel(source),
                        accepted = true,
                    )
                }
                if (outcome !is McpQueueCancelOutcome.Starting) {
                    val pendingCandidate = instanceBinding.withLock {
                        val pending = findPendingStartLocked(id)
                        if (pending != null && !pending.committed && !pending.compensationPending) pending else null
                    }
                    if (pendingCandidate == null) {
                        finishInProgress()
                        return null
                    }
                    switchCanonical(
                        pendingCandidate.internalId,
                        listOf(pendingCandidate.externalId, pendingCandidate.queueId),
                    )
                    val pendingOnly = instanceBinding.withLock {
                        val pending = pendingStarts[pendingCandidate.internalId]
                        if (pending != null && pending.token == pendingCandidate.token &&
                            !pending.committed && !pending.compensationPending && !pending.cancelled
                        ) {
                            pending.cancelled = true
                            if (pending.cancelSource == null) pending.cancelSource = source
                            pending
                        } else {
                            pendingCandidate.takeIf { it.cancelled }
                        }
                    } ?: pendingCandidate
                    val persisted = if (pendingOnly.epoch == dataClearEpoch) {
                        persistPendingStartCancelDurablyLocked(pendingOnly, pendingOnly.cancelSource ?: source)
                    } else {
                        true
                    }
                    finishInProgress()
                    val displayId = pendingOnly.externalId ?: id
                    return if (persisted) {
                        TaskCancelReceipt(
                            status = TaskCancelStatus.CANCELLED,
                            taskId = displayId,
                            cancelReason = pendingOnly.cancelSource ?: source,
                            message = cancelReasonLabel(pendingOnly.cancelSource ?: source),
                            accepted = true,
                        )
                    } else {
                        pendingReceiptFor(activeCanonical, displayId, source)
                    }
                }
                // H16-01: frozen Starting ticket type drives taskless persistence even if
                // completeStart() clears the physical ticket before persistence finishes.
                val pendingStartingCandidate = instanceBinding.withLock {
                    val pending = findPendingStartLocked(id)
                    if (pending != null && !pending.committed && !pending.compensationPending) pending else null
                }
                if (pendingStartingCandidate != null) {
                    switchCanonical(
                        pendingStartingCandidate.internalId,
                        listOf(pendingStartingCandidate.externalId, pendingStartingCandidate.queueId),
                    )
                }
                val pendingCancelled = pendingStartingCandidate?.let { candidate ->
                    instanceBinding.withLock {
                        val pending = pendingStarts[candidate.internalId]
                        if (pending != null && pending.token == candidate.token &&
                            !pending.committed && !pending.compensationPending && !pending.cancelled
                        ) {
                            pending.cancelled = true
                            if (pending.cancelSource == null) pending.cancelSource = source
                            pending
                        } else {
                            candidate.takeIf { it.cancelled }
                        }
                    }
                } ?: pendingStartingCandidate
                val persisted = when {
                    pendingCancelled != null && pendingCancelled.epoch == dataClearEpoch ->
                        persistPendingStartCancelDurablyLocked(pendingCancelled, pendingCancelled.cancelSource ?: source)
                    pendingCancelled != null -> true
                    else -> persistTasklessStartingCancelLocked(id, source)
                }
                finishInProgress()
                val displayId = pendingCancelled?.externalId ?: id
                return if (persisted) {
                    TaskCancelReceipt(
                        status = TaskCancelStatus.CANCELLED,
                        taskId = displayId,
                        cancelReason = pendingCancelled?.cancelSource ?: source,
                        message = cancelReasonLabel(pendingCancelled?.cancelSource ?: source),
                        accepted = true,
                    )
                } else {
                    pendingReceiptFor(activeCanonical, displayId, source)
                }
            } finally {
                if (!ended) endCancellingProtection(activeCanonical, token)
            }
        }
    }

    /**
     * M5-08/M7-04: cancel a NEEDS_USER instance atomically with its hold/confirmation/UI state.
     * The full terminal record (executed steps, voice lines, handling) is persisted as CANCELLED
     * from the frozen snapshot so cancellation can never shrink the history row to status fields.
     */
    private fun cancelNeedsUserInstance(expectedId: String, source: String): Boolean {
        val now = System.currentTimeMillis()
        var cleared = false
        synchronized(dataWriteLock) {
            val epoch = instanceBinding.withLock { instanceEpochs[expectedId] }
            if (epoch == null || epoch != dataClearEpoch) return@synchronized
            // M10-04: persisted/terminal facts make cancellation independent of whether the UI
            // still displays this exact instance (dismissCurrent may clear _current concurrently).
            val persisted = runCatching { db.getTask(expectedId) }.getOrNull()
            val cancelledRecord = instanceBinding.withLock {
                val currentRaw = _current.value
                val current = currentRaw?.takeIf { it.id == expectedId }
                val terminalStatus = currentTerminalStatusLocked(expectedId)
                if (currentRaw != null && currentRaw.isActive) return@withLock null
                if (current != null && current.status != TaskStatus.NEEDS_USER &&
                    terminalStatus != TaskStatus.NEEDS_USER
                ) {
                    return@withLock null
                }
                val cancellable = current?.status == TaskStatus.NEEDS_USER ||
                    terminalStatus == TaskStatus.NEEDS_USER ||
                    persisted?.status == TaskStatus.NEEDS_USER
                if (!cancellable) return@withLock null
                val sameDisplayed = currentRaw?.id == expectedId
                val liveSteps = if (sameDisplayed) synchronized(stepsLock) { steps.toList() } else emptyList()
                val liveLines = if (sameDisplayed) synchronized(stepsLock) { voiceLines.toList() } else emptyList()
                val base = record?.takeIf { it.id == expectedId }
                    ?: persisted?.takeIf { it.id == expectedId }
                    ?: current?.let { state ->
                        TaskRecord(
                            id = expectedId,
                            source = state.source.wire,
                            instruction = state.instruction,
                            voiceTranscripts = liveLines.ifEmpty { state.voiceTranscripts },
                            status = TaskStatus.NEEDS_USER,
                            createdAt = state.createdAt,
                            startedAt = state.startedAt,
                            clientName = state.clientName,
                            workflowId = state.workflowId,
                            workflowVersion = state.workflowVersion,
                            sessionId = state.sessionId,
                            handling = taskHandling,
                        )
                    }
                    ?: return@withLock null
                val stepList = liveSteps.ifEmpty { base.steps }
                val lines = liveLines.ifEmpty { base.voiceTranscripts }
                base.copy(
                    status = TaskStatus.CANCELLED,
                    voiceTranscripts = lines,
                    cancelReason = source,
                    finishedAt = now,
                    resultSummary = cancelReasonLabel(source),
                    error = null,
                    errorCode = null,
                    steps = stepList,
                    handling = if (base.handling.isBlank()) taskHandling else base.handling,
                )
            } ?: return@synchronized
            // M10-04 test hook: exact window after snapshot/release of the instance lock and
            // before the DB CANCELLED save (UI dismissal interleaving).
            beforeNeedsUserCancelSaveHook?.let { runCatching { it() } }
            val wrote = runCatching { db.saveTaskUnlessCancelled(cancelledRecord) }.getOrDefault(false)
            if (!wrote) {
                val row = runCatching { db.getTask(expectedId) }.getOrNull()
                if (row?.status != TaskStatus.CANCELLED) return@synchronized
            }
            // M10-04/L8-01: update the terminal fact for this exact instance identity regardless
            // of whether the UI still shows it, under the same dataWriteLock as finalize's final
            // status decision + notification publish.
            instanceBinding.withLock {
                val current = _current.value
                if (current != null && current.id == expectedId && current.status == TaskStatus.NEEDS_USER) {
                    _current.value = null
                }
                instanceBinding.finish(expectedId) {}
                attentionHold.dismiss(expectedId)
                markTerminalInstanceLocked(expectedId, TaskStatus.CANCELLED)
                cleared = true
            }
            // Replace an already published NEEDS_USER result notification only when it belongs to
            // this exact task; a successor task's result notification is never touched.
            runCatching {
                NotificationHelper.replaceResultForOwner(
                    context,
                    expectedId,
                    "DroidCue · 已终止",
                    cancelReasonLabel(source).take(180),
                )
            }
        }
        if (!cleared) return false
        confirmationManager.cancelForTask(expectedId)
        discardDeferredForInstance(expectedId)
        requestMcpQueueDrain()
        return true
    }

    private fun cancelNeedsUserInstanceReceipt(expectedId: String, source: String): TaskCancelReceipt {
        val displayId = safeReverseAlias(expectedId)?.takeIf { it.isNotBlank() } ?: expectedId
        val token = beginCancellingProtection(expectedId, listOf(displayId), source)
        val ok = try {
            cancelNeedsUserInstance(expectedId, source)
        } finally {
            endCancellingProtection(expectedId, token)
        }
        if (ok) {
            return TaskCancelReceipt(
                status = TaskCancelStatus.CANCELLED,
                taskId = displayId,
                cancelReason = source,
                message = cancelReasonLabel(source),
                accepted = true,
                internalTaskId = expectedId,
            )
        }
        return resolveCancelStatusReceipt(expectedId, source)
    }

    private fun compensationDisplayId(entry: PendingCompensation, requestedId: String?): String {
        val external = entry.externalId?.takeIf { it.isNotBlank() }
        if (requestedId != null && requestedId != entry.internalId) return requestedId
        if (external != null) return external
        // M12-02: reverse alias lookup is only a last resort and must tolerate SQLite failures.
        return safeReverseAlias(entry.internalId) ?: entry.internalId
    }

    private fun compensationCancelSource(entry: PendingCompensation): String? =
        if (entry.mode == CompensationMode.FINALIZE_CANCEL) {
            entry.cancelSource
                ?: runCatching { db.getTask(entry.internalId)?.cancelReason }.getOrNull()
                ?: "cancelled_before_start"
        } else {
            runCatching { db.getTask(entry.internalId)?.cancelReason }.getOrNull()
        }

    private fun buildCompensationStatus(entry: PendingCompensation, requestedId: String?): McpTaskStatus {
        val display = compensationDisplayId(entry, requestedId)
        val detail = entry.lastError ?: "持久化不可用"
        val cancelled = entry.mode == CompensationMode.FINALIZE_CANCEL
        return McpTaskStatus(
            taskId = display,
            status = TaskStatus.FAILED.wire,
            instruction = entry.instruction,
            progressStep = 0,
            lastAction = if (cancelled) "取消收口未完成，等待补偿清理" else "启动回滚未完成，等待补偿清理",
            app = null,
            summary = if (cancelled) {
                "任务已在启动前取消，但持久化清理未完成：$detail"
            } else {
                "任务未启动，持久化回滚未完成：$detail"
            },
            error = "持久化不可用：$detail",
            errorCode = "persistence_unavailable",
            cancelReason = compensationCancelSource(entry),
            pendingUserActionType = null,
            pendingUserMessage = null,
            stepCount = 0,
            elapsedMs = 0L,
            createdAt = System.currentTimeMillis(),
            // M10-03: temporary compensation state is never a cacheable long-lived terminal.
            terminal = false,
            compensationPending = true,
        )
    }

    private fun buildStateStatus(active: ActiveTaskState, requestedId: String?): McpTaskStatus {
        val internalId = active.id
        val taskId = McpTaskIdentityPolicy.displayId(requestedId, internalId) { id ->
            safeReverseAlias(id)
        }
        val last = active.steps.lastOrNull()
        return McpTaskStatus(
            taskId = taskId,
            // Paused is a non-terminal wire state while the task keeps its execution lock.
            status = if (active.paused) PAUSED_WIRE_STATUS else taskStatusWire(active.status),
            instruction = active.instruction,
            progressStep = active.steps.size,
            lastAction = last?.actionSummary ?: active.progress,
            app = last?.targetSummary?.takeIf { it.isNotBlank() },
            summary = active.resultSummary,
            error = active.error,
            errorCode = active.errorCode,
            cancelReason = active.cancelReason,
            pendingUserActionType = active.pendingUserType,
            pendingUserMessage = active.pendingUserMessage,
            stepCount = active.steps.size,
            elapsedMs = ((active.finishedAt ?: System.currentTimeMillis()) - (active.startedAt ?: active.createdAt)).coerceAtLeast(0),
            createdAt = active.createdAt,
            terminal = active.status.isTerminal || active.status == TaskStatus.NEEDS_USER,
        )
    }

    private fun buildTaskStatus(task: TaskRecord, requestedId: String?): McpTaskStatus {
        val taskId = McpTaskIdentityPolicy.displayId(requestedId, task.id) { id ->
            safeReverseAlias(id)
        }
        val last = task.steps.lastOrNull()
        return McpTaskStatus(
            taskId = taskId,
            status = taskStatusWire(task.status),
            instruction = task.instruction,
            progressStep = task.steps.size,
            lastAction = last?.actionSummary,
            app = last?.targetSummary?.takeIf { it.isNotBlank() },
            summary = task.resultSummary,
            error = task.error,
            errorCode = task.errorCode,
            cancelReason = task.cancelReason,
            pendingUserActionType = if (task.status == TaskStatus.NEEDS_USER) "password" else null,
            pendingUserMessage = if (task.status == TaskStatus.NEEDS_USER) task.resultSummary else null,
            stepCount = task.steps.size,
            elapsedMs = ((task.finishedAt ?: System.currentTimeMillis()) - (task.startedAt ?: task.createdAt)).coerceAtLeast(0),
            createdAt = task.createdAt,
            terminal = task.status.isTerminal || task.status == TaskStatus.NEEDS_USER,
        )
    }

    private data class EpochValue<T>(val value: T)

    private fun pendingDisplayId(pending: PendingStart, requestedId: String?): String {
        val external = pending.externalId?.takeIf { it.isNotBlank() }
        if (requestedId != null && requestedId != pending.internalId) return requestedId
        if (external != null) return external
        return safeReverseAlias(pending.internalId) ?: pending.internalId
    }

    /** M8-04: omitted and explicit status queries share this pending mapping and external identity. */
    private fun buildPendingStatus(pending: PendingStart, requestedId: String?): McpTaskStatus {
        val display = pendingDisplayId(pending, requestedId)
        if (pending.compensationPending) {
            return buildCompensationStatus(
                PendingCompensation(
                    internalId = pending.internalId,
                    externalId = pending.externalId,
                    queueId = pending.queueId,
                    instruction = pending.instruction,
                    receipt = null,
                    touchIdempotency = false,
                    mode = CompensationMode.ROLLBACK_PRE_START,
                    epoch = pending.epoch,
                    cancelSource = pending.cancelSource,
                    lastError = pending.compensationError,
                ),
                requestedId,
            )
        }
        val cancelled = pending.cancelled
        val source = pending.cancelSource
        if (cancelled) {
            return McpTaskStatus(
                taskId = display,
                status = TaskStatus.CANCELLED.wire,
                instruction = pending.instruction,
                progressStep = 0,
                lastAction = if (isDiscardRevocationSource(source)) "任务已在启动前取消" else cancelReasonLabel(source),
                app = null,
                summary = cancelReasonLabel(source),
                error = null,
                errorCode = null,
                cancelReason = source ?: "cancelled_before_start",
                pendingUserActionType = null,
                pendingUserMessage = null,
                stepCount = 0,
                elapsedMs = 0L,
                createdAt = System.currentTimeMillis(),
                terminal = true,
            )
        }
        val queueStateId = pending.queueId ?: pending.externalId ?: pending.internalId
        synchronized(queueLock) { mcpQueue.stateFor(queueStateId) }?.let { state ->
            if (state is McpQueueState.Queued && state.starting) {
                return McpQueueStatusMapper.toStatus(state).copy(
                    taskId = display,
                    instruction = pending.instruction.ifBlank { state.task.instruction },
                )
            }
        }
        val saved = runCatching { db.getTask(pending.internalId) }.getOrNull()
        if (saved != null) {
            return buildTaskStatus(saved, null).copy(taskId = display)
        }
        return McpTaskStatus(
            taskId = display,
            status = TaskStatus.RUNNING.wire,
            instruction = pending.instruction,
            progressStep = 0,
            lastAction = if (pending.exiting) "正在结束启动" else "正在启动",
            app = null,
            summary = null,
            error = null,
            errorCode = null,
            cancelReason = null,
            pendingUserActionType = null,
            pendingUserMessage = null,
            stepCount = 0,
            elapsedMs = 0L,
            createdAt = System.currentTimeMillis(),
            terminal = false,
        )
    }

    fun statusFor(taskId: String?): McpTaskStatus? {
        // M5-09: if startup recovery cannot close persisted orphans, never expose stale RUNNING;
        // retry recovery on every query and report unavailable (null; MCP adds explicit error).
        if (attemptStartupRecovery().not()) {
            // M14-02: try accepted-cancel protection persistence under the write barrier first;
            // once storage recovers this closes CANCELLED and unblocks ordinary recovery.
            retryPendingCompensations()
            if (attemptStartupRecovery().not()) {
                retryPendingCancelJournalCleanupIfNeeded()
                if (attemptStartupRecovery().not()) return null
            }
        }
        retryPendingCompensations()
        val requestedId = taskId?.takeIf { it.isNotBlank() }
        if (requestedId == null) {
            val target = instanceBinding.withLock { resolveOmittedTaskTargetLocked() }
            return when (target) {
                is OmittedTaskTarget.Active ->
                    withCancelProtectionFaultFor(
                        listOfNotNull(target.state.id, target.state.sessionId),
                        buildStateStatus(target.state, null),
                    )
                is OmittedTaskTarget.Pending ->
                    withCancelProtectionFaultFor(
                        listOfNotNull(
                            target.pending.internalId, target.pending.externalId, target.pending.queueId,
                        ),
                        buildPendingStatus(target.pending, null),
                    )
                is OmittedTaskTarget.Compensation -> buildCompensationStatus(target.entry, null)
                is OmittedTaskTarget.QueueStarting ->
                    synchronized(queueLock) { mcpQueue.stateFor(target.id) }
                        ?.let {
                            withCancelProtectionFaultFor(
                                listOfNotNull(target.id),
                                McpQueueStatusMapper.toStatus(it),
                            )
                        } ?: statusFor(target.id)
                is OmittedTaskTarget.Cancelling -> statusFor(target.id)
                is OmittedTaskTarget.Protected -> statusFor(target.id)
                is OmittedTaskTarget.CurrentTerminal -> {
                    val latest = db.listTasks(1).firstOrNull()
                    if (latest != null && latest.id != target.state.id &&
                        latest.createdAt > target.state.createdAt
                    ) {
                        db.getTask(latest.id)?.let {
                            return withCancelProtectionFault(it.id, buildTaskStatus(it, null))
                        }
                    }
                    withCancelProtectionFault(target.state.id, buildStateStatus(target.state, null))
                }
                OmittedTaskTarget.None -> {
                    val latest = db.listTasks(1).firstOrNull() ?: return null
                    val task = db.getTask(latest.id) ?: return null
                    withCancelProtectionFault(task.id, buildTaskStatus(task, null))
                }
            }
        }
        // M12-02: prefer memory pending/compensation tickets (their own external/internal ids)
        // BEFORE any alias-store lookup so a SQLite alias failure can never discard a structured
        // compensation receipt.
        instanceBinding.withLock { findPendingStartLocked(requestedId) }?.let { pending ->
            if (pending.compensationPending) {
                instanceBinding.withLock {
                    findPendingCompensationLocked(pending.internalId)
                }?.let { return buildCompensationStatus(it, requestedId) }
            }
            if (!pending.committed) {
                return withCancelProtectionFaultFor(
                    listOfNotNull(
                        pending.internalId, pending.externalId, pending.queueId, requestedId,
                    ),
                    buildPendingStatus(pending, requestedId),
                )
            }
        }
        instanceBinding.withLock { findPendingCompensationLocked(requestedId) }?.let {
            return buildCompensationStatus(it, requestedId)
        }
        // M8-04: explicit ids (including internal ids frozen by awaitStatus) resolve the same
        // pending ticket and stable external identity as the omitted path.
        val resolvedId = resolveTaskAlias(requestedId) ?: requestedId
        instanceBinding.withLock {
            findPendingStartLocked(resolvedId)
        }?.let { pending ->
            if (pending.compensationPending) {
                instanceBinding.withLock {
                    findPendingCompensationLocked(pending.internalId)
                }?.let { return buildCompensationStatus(it, requestedId) }
            }
            if (!pending.committed) {
                return withCancelProtectionFaultFor(
                    listOfNotNull(
                        pending.internalId, pending.externalId, pending.queueId,
                        requestedId, resolvedId,
                    ),
                    buildPendingStatus(pending, requestedId),
                )
            }
        }
        instanceBinding.withLock {
            findPendingCompensationLocked(requestedId) ?: findPendingCompensationLocked(resolvedId)
        }?.let { return buildCompensationStatus(it, requestedId) }
        mcpQueue.stateFor(requestedId)?.let {
            return withCancelProtectionFaultFor(
                listOfNotNull(requestedId, resolvedId),
                McpQueueStatusMapper.toStatus(it),
            )
        }
        val active = _current.value
        if (active != null && (active.id == resolvedId || active.id == requestedId)) {
            return withCancelProtectionFaultFor(
                listOfNotNull(active.id, requestedId, resolvedId),
                buildStateStatus(active, requestedId),
            )
        }
        val task = runCatching { db.getTask(resolvedId) }.getOrNull()
        if (task == null) {
            // H16-02/H17-02: one atomic snapshot decides failed/in-progress/none even before any
            // task row exists.
            beforeCancelProtectionSnapshotHook?.invoke(resolvedId)
            val snapshot = cancelProtectionSnapshotFor(resolvedId, requestedId)
            if (snapshot.fault != null || snapshot.cancelling != null) {
                val source = snapshot.fault?.source ?: snapshot.cancelling?.source
                val base = McpTaskStatus(
                    taskId = requestedId,
                    status = TaskStatus.RUNNING.wire,
                    cancelReason = source,
                    terminal = false,
                )
                return applyCancelProtectionSnapshot(snapshot, base)
            }
            return null
        }
        return withCancelProtectionFaultFor(
            listOfNotNull(task.id, requestedId, resolvedId),
            buildTaskStatus(task, requestedId),
        )
    }

    /**
     * H12-03/H17-02: apply one immutable protection snapshot. Failure protection always takes
     * precedence over the in-progress overlay so queries can never miss a failed persistence.
     */
    private fun applyCancelProtectionSnapshot(
        snapshot: CancelProtectionSnapshot,
        base: McpTaskStatus,
    ): McpTaskStatus {
        val entry = snapshot.fault
        if (entry != null) {
            val detail = entry.lastError?.takeIf { it.isNotBlank() } ?: "取消保护尚未持久化"
            return base.copy(
                status = TaskStatus.FAILED.wire,
                lastAction = "取消保护待持久化",
                summary = "取消已接受，但持久化不可用：$detail",
                error = "持久化不可用：$detail",
                errorCode = "persistence_unavailable",
                cancelReason = base.cancelReason ?: entry.source,
                terminal = false,
                compensationPending = true,
            )
        }
        val cancelling = snapshot.cancelling ?: return base
        return base.copy(
            status = TaskStatus.RUNNING.wire,
            lastAction = "正在取消，等待持久化取消记录",
            summary = "取消已接受，正在持久化取消记录",
            error = null,
            errorCode = null,
            cancelReason = base.cancelReason ?: cancelling.source,
            pendingUserActionType = null,
            pendingUserMessage = null,
            terminal = false,
            compensationPending = false,
        )
    }

    private fun withCancelProtectionFault(internalId: String, base: McpTaskStatus): McpTaskStatus {
        beforeCancelProtectionSnapshotHook?.invoke(internalId)
        return applyCancelProtectionSnapshot(cancelProtectionSnapshot(internalId), base)
    }

    /** H18-03: pending/identity queries inspect internal, external and queue ids in one snapshot. */
    private fun withCancelProtectionFaultFor(ids: List<String?>, base: McpTaskStatus): McpTaskStatus {
        val primary = ids.firstOrNull { !it.isNullOrBlank() } ?: ""
        beforeCancelProtectionSnapshotHook?.invoke(primary)
        return applyCancelProtectionSnapshot(cancelProtectionSnapshotFor(*ids.toTypedArray()), base)
    }

    /**
     * M18-02: lock-free in-progress cancellation snapshot for an exact/frozen target. Never
     * triggers compensation retries or waits on dataWriteLock; used by stop_task for a fast
     * repeated receipt while another operation holds the write barrier.
     */
    internal fun inProgressStopStatusFor(taskId: String?): McpTaskStatus? {
        val requested = taskId?.takeIf { it.isNotBlank() }
        val candidateIds: List<String?>
        val displayId: String?
        if (requested == null) {
            // H19-07: omitted id freezes the omitted target first, then reads only that target's
            // in-progress snapshot (never blocking on the global write lock).
            val target = instanceBinding.withLock { resolveOmittedTaskTargetLocked() }
            val ids = when (target) {
                is OmittedTaskTarget.Active -> listOfNotNull(target.state.id)
                is OmittedTaskTarget.Pending -> listOfNotNull(
                    target.pending.internalId, target.pending.externalId, target.pending.queueId,
                )
                is OmittedTaskTarget.Compensation -> listOfNotNull(
                    target.entry.internalId, target.entry.externalId, target.entry.queueId,
                )
                is OmittedTaskTarget.QueueStarting -> listOfNotNull(target.id)
                is OmittedTaskTarget.Cancelling -> listOfNotNull(target.id)
                is OmittedTaskTarget.Protected -> listOfNotNull(target.id)
                is OmittedTaskTarget.CurrentTerminal -> listOfNotNull(target.state.id)
                OmittedTaskTarget.None -> emptyList()
            }
            candidateIds = ids
            displayId = ids.firstOrNull()
        } else {
            // Explicit request: only the exact requested id and aliases proven to belong to the
            // same instance/pending ticket are inspected; an active A can never lend its cancel
            // protection to a request for B or an unknown id.
            val resolved = resolveTaskAlias(requested) ?: requested
            val pendingStart = instanceBinding.withLock {
                findPendingStartLocked(requested) ?: findPendingStartLocked(resolved)
            }
            val pendingCompensation = if (pendingStart == null) {
                instanceBinding.withLock {
                    findPendingCompensationLocked(requested) ?: findPendingCompensationLocked(resolved)
                }
            } else {
                null
            }
            val ids = LinkedHashSet<String>()
            ids += requested
            ids += resolved
            pendingStart?.let {
                ids += it.internalId
                it.externalId?.takeIf { ext -> ext.isNotBlank() }?.let { ext -> ids += ext }
                it.queueId?.takeIf { q -> q.isNotBlank() }?.let { q -> ids += q }
            }
            pendingCompensation?.let {
                ids += it.internalId
                it.externalId?.takeIf { ext -> ext.isNotBlank() }?.let { ext -> ids += ext }
                it.queueId?.takeIf { q -> q.isNotBlank() }?.let { q -> ids += q }
            }
            candidateIds = ids.toList()
            displayId = requested
        }
        if (candidateIds.isEmpty()) return null
        val snapshot = cancelProtectionSnapshotFor(*candidateIds.toTypedArray())
        // Only an active in-progress cancellation token justifies skipping the retry path; a bare
        // failed-protection entry must stay retryable once storage recovers.
        val cancelling = snapshot.cancelling ?: return null
        val internalId = cancelling.internalId
        val active = _current.value?.takeIf { task -> candidateIds.any { it == task.id } || task.id == internalId }
        val base = McpTaskStatus(
            taskId = displayId ?: internalId,
            status = active?.let { taskStatusWire(it.status) } ?: TaskStatus.RUNNING.wire,
            instruction = active?.instruction.orEmpty(),
            progressStep = active?.steps?.size ?: 0,
            cancelReason = snapshot.fault?.source ?: snapshot.cancelling?.source,
            terminal = false,
        )
        return applyCancelProtectionSnapshot(snapshot, base)
    }

    /** M12-02: memory-only compensation status lookup (no alias-store/DB resolution required). */
    internal fun pendingCompensationStatusFor(taskId: String?): McpTaskStatus? {
        val requested = taskId?.takeIf { it.isNotBlank() }
        val entry = instanceBinding.withLock {
            if (requested == null) pendingCompensations.values.lastOrNull()
            else findPendingCompensationLocked(requested)
        } ?: return null
        return runCatching { buildCompensationStatus(entry, requested) }.getOrNull()
    }

    internal fun isCompensationPendingFor(taskId: String?): Boolean {
        val requested = taskId?.takeIf { it.isNotBlank() }
        return instanceBinding.withLock {
            if (requested == null) pendingCompensations.isNotEmpty()
            else findPendingCompensationLocked(requested) != null
        }
    }

    /** H18-03 test accessor: internal identity of a registered STARTING ticket by any alias. */
    internal fun pendingInternalIdForTest(alias: String?): String? {
        val key = alias?.takeIf { it.isNotBlank() } ?: return null
        return instanceBinding.withLock { findPendingStartLocked(key)?.internalId }
    }

    internal fun pendingCompensationCancelReasonFor(taskId: String?): String? {
        val requested = taskId?.takeIf { it.isNotBlank() }
        val pair = instanceBinding.withLock {
            val comp = if (requested == null) pendingCompensations.values.lastOrNull()
                       else findPendingCompensationLocked(requested)
            val pending = if (requested == null) null else findPendingStartLocked(requested)
            comp to pending
        }
        pair.first?.let { return compensationCancelSource(it) }
        pair.second?.let { return it.cancelSource }
        val current = _current.value
        if (current != null && (requested == null || current.id == requested)) return current.cancelReason
        return runCatching {
            val resolved = requested?.let { resolveTaskAlias(it) } ?: return@runCatching null
            db.getTask(resolved)?.cancelReason
        }.getOrNull()
    }

    private fun omittedTargetIdForAwait(): String? {
        val target = instanceBinding.withLock { resolveOmittedTaskTargetLocked() }
        return when (target) {
            is OmittedTaskTarget.Active -> target.state.id
            is OmittedTaskTarget.Pending -> target.pending.internalId
            is OmittedTaskTarget.Compensation -> target.entry.internalId
            is OmittedTaskTarget.QueueStarting -> target.id
            is OmittedTaskTarget.Cancelling -> target.id
            is OmittedTaskTarget.Protected -> target.id
            is OmittedTaskTarget.CurrentTerminal -> target.state.id
            OmittedTaskTarget.None -> null
        }
    }

    suspend fun awaitStatus(taskId: String?, waitSeconds: Int): McpTaskStatus? =
        awaitMcpTaskStatus(
            taskId = taskId,
            waitSeconds = waitSeconds,
            currentTaskId = { omittedTargetIdForAwait() },
            latestStoredTaskId = { runCatching { db.listTasks(1).firstOrNull()?.id }.getOrNull() },
            statusFor = { statusFor(it) },
        )

    private data class QueuedInstruction(
        val ownerInstanceId: String,
        val instruction: String,
        val source: TaskSource,
        val clientName: String?,
        val voiceLine: VoiceLine?,
        val sessionId: String?,
        val clearEpoch: Long = 0L,
    )

    companion object {
        private const val IDLE_DISPATCH_MAX_LOOPS = 64
        private const val DEFERRED_TERMINAL_OWNER_LIMIT = 128
        /** User-facing progress label while a task is paused. */
        const val PAUSED_PROGRESS = "已暂停 · 可说继续/取消任务"
        /** McpTaskStatus wire value for a paused (non-terminal) active task. */
        const val PAUSED_WIRE_STATUS = "paused"
        /** Cancel reason when a paused task is superseded by a new live instruction. */
        const val PAUSED_SUPERSEDED_REASON = "paused_superseded_by_new_instruction"

        fun taskStatusWire(status: TaskStatus): String = status.wire

        fun cancelReasonLabel(reason: String?): String = when (reason) {
            "voice_stop" -> "你说了「终止操作」"
            "notification_stop" -> "通知栏终止"
            "app_stop" -> "页面终止"
            "overlay_stop" -> "悬浮窗终止"
            "returned_to_app" -> "返回 DroidCue 自动终止"
            "mcp_stop" -> "MCP 远程终止"
            "web_stop" -> "网页终止"
            "web_live_exit" -> "退出网页实时指令"
            "voice_exit" -> "退出实时指令"
            "live_replaced" -> "实时新指令替换了当前任务"
            PAUSED_SUPERSEDED_REASON -> "暂停后收到新指令，任务已终止"
            "confirmation_rejected" -> "你拒绝了确认"
            "confirmation_timeout" -> "60 秒未确认，已自动拒绝"
            "take_over" -> "已交给你自己操作"
            "cancelled_by_user" -> "你已终止"
            "protected_app" -> "命中微信硬保护名单"
            else -> reason?.let { "已终止（$it）" } ?: "已终止"
        }
    }
}
