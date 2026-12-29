package dev.droidcue.app

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.LiveTargetScope
import dev.droidcue.app.accessibility.PageContextEvidence
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.TargetLookupStatus
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.agent.PlannedTargetResolver
import dev.droidcue.app.agent.TextPlanner
import dev.droidcue.app.agent.WorkflowAiRepairRunner
import dev.droidcue.app.agent.WorkflowRepairCallbacks
import dev.droidcue.app.agent.WorkflowRepairOutcome
import dev.droidcue.app.agent.WorkflowRepairRequest
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.RepeatSpec
import dev.droidcue.app.data.RunRecord
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.LiveWindowObservation
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.execution.RelockController
import dev.droidcue.app.execution.UnlockExecutor
import dev.droidcue.app.mcp.DbMcpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.mcp.McpServer
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.realtime.LiveActionExecutor
import dev.droidcue.app.realtime.LiveBounds
import dev.droidcue.app.realtime.LiveCallCoordinator
import dev.droidcue.app.realtime.LiveExecutionResult
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveToolBridge
import dev.droidcue.app.realtime.LiveToolContext
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.RealtimeConnectionState
import dev.droidcue.app.task.CancelMarkerJournal
import dev.droidcue.app.task.DataClearReceipt
import dev.droidcue.app.task.TaskCancelReceipt
import dev.droidcue.app.task.TaskCancelStatus
import dev.droidcue.app.task.DurableCancelMarker
import dev.droidcue.app.task.LiveSessionReservation
import dev.droidcue.app.task.SharedPrefsCancelMarkerJournal
import dev.droidcue.app.realtime.RealtimeSession
import dev.droidcue.app.realtime.RealtimeSessionConfig
import dev.droidcue.app.realtime.RealtimeSessionManager
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.realtime.RealtimeToolElement
import dev.droidcue.app.realtime.toLiveExecutionResult
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.record.SegmentSink
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.service.ControlReceiver
import dev.droidcue.app.service.NotificationHelper
import dev.droidcue.app.service.TaskForegroundService
import dev.droidcue.app.voice.SpeechModelManager
import dev.droidcue.app.voice.VoiceManager
import dev.droidcue.app.web.WebLiveSession
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.DbMcpTaskAliasStore
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.McpQueueStart
import dev.droidcue.app.task.McpQueueState
import dev.droidcue.app.task.McpSubmitResult
import dev.droidcue.app.task.McpTaskAliasStore
import dev.droidcue.app.task.McpTaskQueue
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.QueuedMcpTask
import dev.droidcue.app.task.QueuedMcpTaskOutcome
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.ui.UiDataSnapshots
import dev.droidcue.app.ui.WorkflowUiActions
import dev.droidcue.app.ui.WorkflowsSnapshot
import dev.droidcue.app.workflow.ActiveRunState
import dev.droidcue.app.workflow.RunStart
import dev.droidcue.app.workflow.ScheduleHost
import dev.droidcue.app.workflow.ScheduleReceiver
import dev.droidcue.app.workflow.ScheduledRetryCredential
import dev.droidcue.app.workflow.ScheduledRetryPersistence
import dev.droidcue.app.workflow.ScheduledRetryPolicy
import dev.droidcue.app.workflow.ScheduledTriggerInstance
import dev.droidcue.app.workflow.ScheduledTriggerPersistence
import dev.droidcue.app.workflow.ScheduledTriggerReadResult
import dev.droidcue.app.workflow.ScheduledRunConstraintChecker
import dev.droidcue.app.workflow.SharedPrefsScheduledRetryPersistence
import dev.droidcue.app.workflow.SharedPrefsScheduledTriggerPersistence
import dev.droidcue.app.workflow.WorkflowFallbackPolicy
import dev.droidcue.app.workflow.WorkflowFallbackResolution
import dev.droidcue.app.workflow.WorkflowFallbackSession
import dev.droidcue.app.workflow.WorkflowFallbackState
import dev.droidcue.app.workflow.WorkflowMissedRunPolicy
import dev.droidcue.app.workflow.WorkflowMissedRunWorker
import dev.droidcue.app.workflow.WorkflowRecorder
import dev.droidcue.app.workflow.WorkflowRunner
import dev.droidcue.app.workflow.WorkflowScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 11 review closure tests (H7-01..H7-05, M7-01..M7-09 and residuals).
 * Uses real Robolectric SQLite + real threads/locks + controllable clocks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Round11ReviewFixTest {
    private val createdScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
        createdScopes.forEach { runCatching { it.cancel() } }
        TaskForegroundService.resetStateForTest()
    }

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private fun resultNotification(context: Application): Notification? {
        val nm = context.getSystemService(NotificationManager::class.java)
        return Shadows.shadowOf(nm).getNotification(NotificationHelper.RESULT_ID)
    }

    /** Extracts the JSON tool payload from a JSON-RPC MCP test receipt. */
    private fun mcpPayload(receipt: String): JsonObject {
        val envelope = Json.parseToJsonElement(receipt).jsonObject
        val text = envelope["result"]?.jsonObject?.get("content")?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
            ?: error("missing MCP tool payload in $receipt")
        return Json.parseToJsonElement(text).jsonObject
    }

    private class ScriptedProvider(
        private val script: List<() -> ModelDecision>,
        private val completeScript: List<() -> String> = emptyList(),
    ) : ModelProvider {
        val completeCalls = AtomicInteger(0)
        override val displayName: String = "scripted"
        private var index = 0
        val decideCalls = AtomicInteger(0)
        private var completeIndex = 0

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            decideCalls.incrementAndGet()
            val next = script.getOrNull(index) ?: script.last()
            index++
            return next()
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String {
            completeCalls.incrementAndGet()
            val next = completeScript.getOrNull(completeIndex) ?: completeScript.lastOrNull()
                ?: error("complete script not configured")
            completeIndex++
            return next()
        }
    }

    private class NoRelock : RelockController {
        override fun isAdminActive(): Boolean = false
        override fun lockNow(): Boolean = false
    }

    class FakeService : DroidCueAccessibilityService() {
        @Volatile var current: UiSnapshot = defaultSnapshot()
        @Volatile var captureOverride: (() -> CaptureResult)? = null
        @Volatile var actionHook: ((String) -> Unit)? = null
        @Volatile var actionFailure: ((String) -> ActionResult?)? = null
        @Volatile var foregroundOverride: String? = null
        @Volatile var deadlineClock: (() -> Long)? = null
        @Volatile var lastCaptureDeadline: Long? = null
        @Volatile var beforeReturnToForegroundHook: (() -> Unit)? = null
        val captureCount = AtomicInteger(0)
        val actions = CopyOnWriteArrayList<String>()
        val typeCalls = CopyOnWriteArrayList<String>()
        val restoreCalls = CopyOnWriteArrayList<RestoreCall>()
        val notificationTextsAtCapture = CopyOnWriteArrayList<String?>()

        data class RestoreCall(
            val packageName: String,
            val timeoutMs: Long,
            val guardDeadline: Long?,
            val deadlineElapsedMs: Long?,
            val guardExpired: Boolean,
            val guardCancelled: Boolean,
        )

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String = foregroundOverride ?: current.packageName
        override fun visibleWindowPackages(): List<String> = current.windowPackages
        override fun readVisibleWindowPackages(): dev.droidcue.app.accessibility.VisibleWindowPackages =
            dev.droidcue.app.accessibility.VisibleWindowPackages(true, current.windowPackages)

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult {
            captureCount.incrementAndGet()
            lastCaptureDeadline = deadlineElapsedMs
            notificationTextsAtCapture += TaskForegroundService.lastNotifiedText
            if (deadlineElapsedMs != null && deadlineClock?.invoke()?.let { it >= deadlineElapsedMs } == true) {
                return CaptureResult.Error("任务剩余时间不足")
            }
            return captureOverride?.invoke() ?: CaptureResult.Ok(current)
        }

        override suspend fun performGlobalAction(
            key: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            val kind = "key:$key"
            actions += kind
            actionHook?.invoke(kind)
            actionFailure?.invoke(kind)?.let { return it }
            return ActionResult.Success("已执行按键 $key", dispatched = true)
        }

        override suspend fun performSetToggle(
            element: ScreenElement,
            expectedChecked: Boolean,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            val kind = "toggle:${element.readableName}:$expectedChecked"
            actions += kind
            actionHook?.invoke(kind)
            actionFailure?.invoke(kind)?.let { return it }
            current = current.copy(
                elements = current.elements.map { if (it.id == element.id) it.copy(checked = expectedChecked) else it },
            )
            return ActionResult.Success("已切换开关", dispatched = true)
        }

        override suspend fun performTapAt(
            x: Float,
            y: Float,
            guard: ActionDispatchGuard?,
            approvedTargets: List<ElementTargetSpec>?,
            requireUnidentifiedPoint: Boolean,
            secureState: SecureScreenState,
        ): ActionResult {
            val kind = "tapAt:$x,$y"
            actions += kind
            actionHook?.invoke(kind)
            actionFailure?.invoke(kind)?.let { return it }
            return ActionResult.Success("已点击", dispatched = true)
        }

        override suspend fun performTapElement(
            element: ScreenElement,
            preferGesture: Boolean,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            val kind = "tapElement:${element.readableName}"
            actions += kind
            actionHook?.invoke(kind)
            actionFailure?.invoke(kind)?.let { return it }
            return ActionResult.Success("已点击", dispatched = true)
        }

        override suspend fun performTypeText(
            element: ScreenElement,
            text: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            val kind = "type:${element.readableName}:$text"
            actions += kind
            typeCalls += kind
            actionHook?.invoke(kind)
            actionFailure?.invoke(kind)?.let { return it }
            current = current.copy(
                elements = current.elements.map { if (it.id == element.id) it.copy(text = text) else it },
            )
            return ActionResult.Success("已输入文字", dispatched = true)
        }

        override suspend fun launchApp(
            packageName: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            val kind = "launch:$packageName"
            actions += kind
            actionHook?.invoke(kind)
            actionFailure?.invoke(kind)?.let { return it }
            current = current.copy(
                id = "snap-$packageName",
                packageName = packageName,
                windowPackages = listOf(packageName),
                windowIdentity = "id=3|title=$packageName|class=Activity",
                fingerprint = "fp-$packageName",
                contentVersion = current.contentVersion + 1,
            )
            return ActionResult.Success("已启动 $packageName", dispatched = true)
        }

        override suspend fun returnToForeground(
            packageName: String,
            timeoutMs: Long,
            guard: ActionDispatchGuard?,
            deadlineElapsedMs: Long?,
        ): Boolean {
            beforeReturnToForegroundHook?.let { runCatching { it() } }
            restoreCalls += RestoreCall(
                packageName = packageName,
                timeoutMs = timeoutMs,
                guardDeadline = guard?.deadlineElapsedMs,
                deadlineElapsedMs = deadlineElapsedMs,
                guardExpired = guard?.isBudgetExpired?.invoke() == true,
                guardCancelled = guard?.isCancelled?.invoke() == true,
            )
            val expired = (deadlineElapsedMs != null &&
                deadlineClock?.invoke()?.let { it >= deadlineElapsedMs } == true) ||
                guard?.isBudgetExpired?.invoke() == true ||
                guard?.isCancelled?.invoke() == true
            if (expired) return false
            foregroundOverride = packageName
            return true
        }

        override fun observeLiveWindowIdentity(expectedPackage: String): LiveWindowObservation? {
            val snap = current
            if (expectedPackage.isNotBlank() && snap.packageName != expectedPackage) return null
            return LiveWindowObservation(snap.packageName, snap.windowIdentity.ifBlank { "id=1|title=Main|class=MainActivity" })
        }

        override suspend fun observePageContextEvidence(
            expectedPackage: String,
            target: ElementTargetSpec?,
        ): PageContextEvidence? {
            val snap = current
            if (expectedPackage.isNotBlank() && snap.packageName != expectedPackage) return null
            return pageContextEvidence(snap.packageName, snap.elements, target, true)
        }

        override suspend fun resolveLiveTargetScope(selector: Selector?): LiveTargetScope {
            val snap = current
            val target = selector?.let { snap.find(it) }
            val status = when {
                selector == null -> TargetLookupStatus.NOT_FOUND
                target != null -> TargetLookupStatus.FOUND
                else -> TargetLookupStatus.NOT_FOUND
            }
            return LiveTargetScope(
                status, target, snap.elements, snap.packageName,
                snap.windowVersion, snap.contentVersion, snap.windowIdentity,
            )
        }
    }

    private class FakeRealtimeSession(
        val listener: RealtimeSession.Listener,
    ) : RealtimeSession {
        override val state = MutableStateFlow(RealtimeConnectionState.IDLE)
        var connectCalls = 0
        override fun connect() {
            connectCalls++
            state.value = RealtimeConnectionState.CONNECTING
        }
        override fun sendAudio(pcm16: ByteArray): Boolean = true
        override fun sendFrame(jpegBase64: String): Boolean = true
        override fun sendText(text: String): Boolean = true
        override fun sendToolResponse(functionResponses: List<JsonObject>): Boolean = true
        override fun close() {
            state.value = RealtimeConnectionState.CLOSED
        }
    }

    private fun liveSnapshotWithButton(label: String = "发送") = LiveScreenSnapshot(
        snapshotId = "A1",
        packageName = "com.demo",
        fingerprint = "fp1",
        hasSensitiveField = false,
        secureBlocked = false,
        summary = "[界面快照] snapshot_id=A1 前台=com.demo",
        elements = listOf(
            RealtimeToolElement(
                id = 1,
                label = label,
                bounds = LiveBounds(10, 10, 90, 90),
                clickable = true,
            )
        ),
        width = 1000,
        height = 1000,
        windowIdentity = "id=1|title=Demo|class=MainActivity",
    )

    private fun realtimeManagerForTest(
        h: Harness,
        elapsed: AtomicLong,
        nano: AtomicLong,
        sessions: MutableList<FakeRealtimeSession>,
    ): RealtimeSessionManager {
        val context = h.context
        h.settings.update {
            it.copy(
                provider = "gemini",
                realtimeEnabled = true,
                realtimeModel = "gemini-2.0-flash-live-001",
                realtimeModality = "TEXT",
                confirmSend = true,
                confirmSecurity = true,
                confirmChange = true,
                confirmDelete = true,
                confirmMoney = true,
            )
        }
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        createdScopes += scope
        val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
        val webLive = WebLiveSession(
            taskEngine = h.taskEngine,
            recordingController = RecordingController(SegmentSink {}),
            confirmationManager = h.confirmation,
        )
        val manager = RealtimeSessionManager(
            context = context,
            settingsStore = h.settings,
            secureStore = h.secure,
            confirmationManager = h.confirmation,
            safetyGate = SafetyGate(),
            agentEngine = h.agent,
            taskEngine = h.taskEngine,
            workflowRunner = h.runner,
            voiceManager = voice,
            webLiveSession = webLive,
            executionGate = h.gate,
            liveReservation = LiveSessionReservation(),
            scope = scope,
            clock = { nano.get() },
            sessionFactory = { _, listener ->
                FakeRealtimeSession(listener).also { sessions += it }
            },
            elapsedRealtimeClock = { elapsed.get() },
        )
        manager.liveApiKeyForTest = "test-live-key"
        return manager
    }

    private data class Harness(
        val context: Application,
        val db: AppDatabase,
        val settings: SettingsStore,
        val secure: SecureStore,
        val confirmation: ConfirmationManager,
        val gate: ExecutionGate,
        val service: FakeService,
        val provider: ScriptedProvider,
        val agent: AgentEngine,
        val runner: WorkflowRunner,
        val taskEngine: TaskEngine,
        val idempotency: McpIdempotencyStore,
        val aliasStore: McpTaskAliasStore,
        val mcpServer: McpServer,
    )

    private fun harness(
        provider: ScriptedProvider = ScriptedProvider(listOf({ finishDecision() })),
        database: AppDatabase? = null,
        elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
        pause: suspend (Long) -> Unit = { delay(it) },
        idempotencyPersistence: McpIdempotencyPersistence? = null,
        aliasStoreOverride: McpTaskAliasStore? = null,
        cancelMarkerJournal: CancelMarkerJournal? = null,
    ): Harness {
        val context = app()
        val db = database ?: AppDatabase(context)
        val settings = SettingsStore(context)
        val secure = SecureStore(context)
        val confirmation = ConfirmationManager(clock = elapsedClock)
        val gate = ExecutionGate()
        val lockManager = LockCredentialManager(context, secure, settings, db)
        val unlock = UnlockExecutor(context, lockManager)
        val service = Robolectric.buildService(FakeService::class.java).create().get()
        service.current = defaultSnapshot()
        service.deadlineClock = elapsedClock
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val agent = AgentEngine(
            settings, secure, SafetyGate(), factory, null,
            elapsedClock = elapsedClock,
            pause = pause,
        )
        val runner = WorkflowRunner(
            context = context,
            db = db,
            settingsStore = settings,
            safetyGate = SafetyGate(),
            confirmationManager = confirmation,
            executionGate = gate,
            unlockExecutor = unlock,
            relockController = NoRelock(),
            repairRunner = agent,
            elapsedClock = elapsedClock,
            pause = pause,
        )
        val aliasStore: McpTaskAliasStore = aliasStoreOverride ?: DbMcpTaskAliasStore(db)
        val idempotency = McpIdempotencyStore(
            persistence = idempotencyPersistence ?: DbMcpIdempotencyPersistence(db),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        createdScopes += scope
        val taskEngine = TaskEngine(
            context = context,
            db = db,
            settingsStore = settings,
            confirmationManager = confirmation,
            agentEngine = agent,
            executionGate = gate,
            scope = scope,
            workflowRunner = runner,
            mcpAliasStore = aliasStore,
            mcpIdempotencyStore = idempotency,
            cancelMarkerJournal = cancelMarkerJournal ?: SharedPrefsCancelMarkerJournal(context),
        )
        runner.onRunFinalized = { taskEngine.requestMcpQueueDrain() }
        runner.onDismissed = { taskEngine.requestMcpQueueDrain() }
        gate.onReleased = { taskEngine.requestMcpQueueDrain() }
        val mcpServer = McpServer(db, taskEngine, settings, secure, idempotency)
        return Harness(context, db, settings, secure, confirmation, gate, service, provider, agent, runner, taskEngine, idempotency, aliasStore, mcpServer)
    }

    private fun finishDecision(summary: String = "完成"): ModelDecision =
        ModelDecision(null, listOf(ModelToolCall("finish_1", "finish", buildJsonObject { put("summary", summary) })))

    private fun pressKeyDecision(key: String = "back"): ModelDecision =
        ModelDecision(
            null,
            listOf(
                ModelToolCall(
                    "key_1", "press_key",
                    buildJsonObject { put("snapshotId", "s1"); put("key", key) },
                )
            ),
        )

    private fun reserveAndSubmit(
        h: Harness,
        key: String,
        instruction: String,
        queueIfBusy: Boolean = true,
    ): String = h.idempotency.runReserved<String>(
        key = key,
        submit = { preferred ->
            val result = h.taskEngine.submitMcp(
                instruction = instruction,
                queueIfBusy = queueIfBusy,
                idempotencyKey = key,
                preferredTaskId = preferred,
            )
            when (result) {
                is McpSubmitResult.Started -> "started:${result.taskId}"
                is McpSubmitResult.Queued -> "queued:${result.taskId}"
                is McpSubmitResult.Cancelled -> "cancelled:${result.taskId}"
                is McpSubmitResult.Busy -> "busy:${result.blockerId}"
                is McpSubmitResult.QueueFull -> "full:${result.limit}"
                is McpSubmitResult.Error -> "error:${result.message}"
                is McpSubmitResult.PersistenceUnavailable ->
                    "persistence_unavailable:${result.taskId ?: "none"}:${result.message}"
            }
        },
        taskIdOf = { value ->
            if (value.startsWith("started:") || value.startsWith("queued:") ||
                value.startsWith("cancelled:")
            ) value.substringAfter(':') else null
        },
        findStatus = { id -> h.taskEngine.statusFor(id) },
        onReuse = { id, status -> "reused:$id:${status?.status}" },
        onUnavailable = { id -> "unavailable:$id" },
    )

    private fun assertCompensationReceiptFields(
        body: JsonObject,
        expectedTaskId: String,
        label: String,
        expectedCancelReason: String? = null,
    ) {
        assertEquals("$label status", "failed", body["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals("$label task_id", expectedTaskId, body["task_id"]?.jsonPrimitive?.contentOrNull)
        val result = body["result"]?.jsonObject ?: error("$label missing result: $body")
        assertEquals("$label error_code", "persistence_unavailable",
            result["error_code"]?.jsonPrimitive?.contentOrNull)
        assertEquals("$label compensation_pending", "true",
            result["compensation_pending"]?.jsonPrimitive?.contentOrNull)
        assertTrue("$label summary must be explicit",
            !result["summary"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())
        if (expectedCancelReason != null) {
            assertEquals("$label cancel_reason", expectedCancelReason,
                result["cancel_reason"]?.jsonPrimitive?.contentOrNull)
        }
    }

    /**
     * M10-02 residual crash-window fixture: real automation submission with cancellation accepted
     * before the task row save, then a simulated process crash right after the FINALIZE_CANCEL
     * compensation intent is persisted and BEFORE destructive cleanup. Returns the still-open DB
     * with an un-updated RUNNING task row, alias, idempotency binding and durable intent.
     */
    private fun prepareFinalizeCancelCrashState(
        workflow: WorkflowDefinition,
        key: String,
        externalId: String,
        threadName: String,
    ): Pair<AppDatabase, String> {
        val context = app()
        val db = AppDatabase(context)
        db.saveWorkflow(workflow)
        val now = System.currentTimeMillis()
        db.saveMcpIdempotencyRecord(
            dev.droidcue.app.mcp.McpIdempotencyRecord(
                key = key,
                taskId = externalId,
                createdAt = now,
                expiresAt = now + 24 * 3600_000L,
            )
        )
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })), database = db)
        val atCommit = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        h.taskEngine.beforeStartCommitHook = {
            if (Thread.currentThread().name == threadName) {
                atCommit.countDown()
                if (!releaseCommit.await(5, TimeUnit.SECONDS)) error("crash fixture commit timeout")
            }
        }
        h.taskEngine.afterCompensationIntentPersistHook = {
            if (Thread.currentThread().name == threadName) {
                throw IllegalStateException("simulated crash after compensation intent persist")
            }
        }
        val failure = AtomicReference<Throwable?>()
        val thread = Thread({
            try {
                h.taskEngine.submitMcp(
                    instruction = "执行 ${workflow.name}",
                    clientName = "client-m1002-crash",
                    queueIfBusy = false,
                    idempotencyKey = key,
                    preferredTaskId = externalId,
                )
                failure.set(IllegalStateException("submit returned instead of simulated crash"))
            } catch (t: Throwable) {
                failure.set(t)
            }
        }, threadName).apply { isDaemon = true; start() }
        var triggerInstalled = false
        try {
            // M10-02/H19-05 crash fixture: admission has persisted the RUNNING row + alias +
            // idempotency binding and pauses before commit. Cancellation update is fault-injected
            // so the accepted cancel keeps a fail-closed FINALIZE_CANCEL ticket; releasing the
            // starter then crashes right after the compensation intent is durable.
            assertTrue("admission must pause before commit", atCommit.await(3, TimeUnit.SECONDS))
            val internalId = db.getMcpTaskInternalId(externalId) ?: error("alias missing after admission")
            db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_task_cancel_fixture BEFORE UPDATE OF status ON tasks " +
                    "WHEN NEW.status = 'cancelled' " +
                    "BEGIN SELECT RAISE(ABORT, 'cancel update blocked'); END",
            )
            triggerInstalled = true
            val cancelReceipt = h.taskEngine.cancelTaskByIdWithReceipt(externalId, "mcp_stop")
            assertFalse("fault-injected cancel must stay pending", cancelReceipt.accepted)
            assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, cancelReceipt.status)
            releaseCommit.countDown()
            thread.join(5_000)
            assertFalse(thread.isAlive)
            val crash = failure.get()
            assertTrue("expected simulated crash, got=$crash",
                crash?.message?.contains("simulated crash") == true)
            db.writableDatabase.execSQL("DROP TRIGGER fail_task_cancel_fixture")
            triggerInstalled = false
            val row = db.getTask(internalId) ?: error("task row missing after admission")
            assertEquals("crash window leaves row RUNNING", TaskStatus.RUNNING, row.status)
            val intents = db.loadTaskCompensations()
            assertEquals("exactly one durable intent", 1, intents.size)
            assertEquals(internalId, intents.single().internalId)
            assertEquals("FINALIZE_CANCEL", intents.single().mode)
            assertEquals("mcp_stop", intents.single().cancelSource)
            assertEquals(internalId,
                db.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            return db to internalId
        } finally {
            h.taskEngine.beforeStartCommitHook = null
            h.taskEngine.afterCompensationIntentPersistHook = null
            if (triggerInstalled) {
                runCatching { db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_cancel_fixture") }
            }
            releaseCommit.countDown()
            thread.join(2_000)
        }
    }

    private fun clearScheduledPrefs(context: Application) {
        val trigger = SharedPrefsScheduledTriggerPersistence(context)
        trigger.snapshot().keys.forEach(trigger::remove)
        val retry = SharedPrefsScheduledRetryPersistence(context)
        retry.snapshot().keys.forEach(retry::remove)
    }

    private fun scheduleHostFor(h: Harness, scheduler: WorkflowScheduler): ScheduleHost =
        object : ScheduleHost {
            override val db: AppDatabase get() = h.db
            override val scheduler: WorkflowScheduler get() = scheduler
            override val scheduledRunConstraintChecker: ScheduledRunConstraintChecker =
                ScheduledRunConstraintChecker(h.context, gateHeld = { h.gate.isHeld() })
            override val lockCredentialManager: LockCredentialManager =
                LockCredentialManager(h.context, h.secure, h.settings, h.db)
            override val workflowRunner: WorkflowRunner get() = h.runner
            override val taskEngine: TaskEngine get() = h.taskEngine
        }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) error("condition timeout after ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }

    private fun awaitTaskTerminal(h: Harness, taskId: String, timeoutMs: Long = 10_000L): String {
        waitUntil(timeoutMs) {
            h.taskEngine.statusFor(taskId)?.terminal == true ||
                h.db.getTask(taskId)?.status?.isTerminal == true
        }
        return h.taskEngine.statusFor(taskId)?.status ?: h.db.getTask(taskId)?.status?.wire ?: error("no status")
    }

    private fun assertSuccessTerminal(status: String) {
        assertTrue("expected success/done_unverified, got=$status", status == "succeeded" || status == "done_unverified")
    }


    private fun addLauncherActivity(context: Application, pkg: String, label: String) {
        val pm = context.packageManager
        val shadowPm = Shadows.shadowOf(pm)
        val component = ComponentName(pkg, "$pkg.MainActivity")
        val info = ActivityInfo().apply {
            packageName = pkg
            name = component.className
            enabled = true
            exported = true
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                nonLocalizedLabel = label
            }
        }
        shadowPm.addOrUpdateActivity(info)
        val filter = IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        shadowPm.addIntentFilterForActivity(component, filter)
    }

    // ------------------------------------------------------------------
    // H7-01: cancelled direct named automation must not re-queue/execute on Busy
    // ------------------------------------------------------------------

    @Test
    fun h701CancelledAutomationWinsOverBusyAndNeverRequeuesOrExecutes() {
        val bDecideEntered = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val provider = ScriptedProvider(
            listOf({
                bDecideEntered.countDown()
                if (!releaseB.await(5, TimeUnit.SECONDS)) error("B decide release timeout")
                finishDecision("B完成")
            })
        )
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h701", name = "取消队列流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val aHookEntered = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        h.runner.beforeGateCheckHook = {
            if (Thread.currentThread().name == "submit-h701-a") {
                aHookEntered.countDown()
                if (!releaseA.await(5, TimeUnit.SECONDS)) error("A gate hook release timeout")
            }
        }
        val aResult = AtomicReference<McpSubmitResult?>()
        val aThread = Thread({
            aResult.set(
                h.taskEngine.submitMcp(
                    "执行 ${wf.name}",
                    queueIfBusy = true,
                    preferredTaskId = "t_h701_a",
                )
            )
        }, "submit-h701-a").apply { isDaemon = true; start() }
        var bThread: Thread? = null
        try {
            assertTrue("A must pause before gate check", aHookEntered.await(3, TimeUnit.SECONDS))
            val before = h.taskEngine.statusFor(null)
            assertNotNull("omitted status must resolve pending A", before)
            assertEquals("t_h701_a", before!!.taskId)
            assertEquals("running", before.status)

            val receipt = h.mcpServer.stopTaskForTest(null)
            assertTrue("stop receipt must accept cancel: $receipt", receipt.contains("\"cancel_accepted\":true"))
            assertTrue("stop receipt must be cancelled: $receipt", receipt.contains("\"status\":\"cancelled\""))
            assertTrue("stop receipt must be terminal: $receipt", receipt.contains("\"terminal\":true"))

            // B acquires the execution gate while A is still paused before its gate check.
            bThread = Thread({
                h.taskEngine.submit("任务B", TaskSource.APP)
            }, "submit-h701-b").apply { isDaemon = true; start() }
            assertTrue("B must enter decide", bDecideEntered.await(3, TimeUnit.SECONDS))
            val idB = h.taskEngine.current.value?.id
            assertNotNull("B must be active", idB)
            assertTrue(h.gate.isHeld())

            releaseA.countDown()
            aThread.join(5_000)
            assertFalse("A submit thread must finish", aThread.isAlive)
            val cancelledResult = aResult.get()
            assertTrue(
                "cancelled A must return explicit cancelled with stable id instead of Busy/Queued, got=$cancelledResult",
                cancelledResult is McpSubmitResult.Cancelled &&
                    cancelledResult.taskId == "t_h701_a",
            )
            val afterCancel = h.taskEngine.statusFor("t_h701_a")
            assertEquals("cancelled", afterCancel?.status)
            assertTrue(afterCancel?.terminal == true)
            val dbTask = h.db.listTasks().firstOrNull { it.instruction == "执行 ${wf.name}" }
            assertEquals("CANCELLED row must be preserved", TaskStatus.CANCELLED, dbTask?.status)
            assertNotNull("stable external alias must be preserved", h.aliasStore.resolveInternalId("t_h701_a"))

            releaseB.countDown()
            bThread?.join(5_000)
            assertSuccessTerminal(awaitTaskTerminal(h, idB!!))
            // Give any erroneous queue drain a chance to run A.
            Thread.sleep(150)
            assertEquals("only B may call the model", 1, provider.decideCalls.get())
            assertTrue("cancelled workflow A must never dispatch: ${h.service.actions}", h.service.actions.isEmpty())
            assertEquals("cancelled A must stay terminal", "cancelled", h.taskEngine.statusFor("t_h701_a")?.status)
        } finally {
            h.runner.beforeGateCheckHook = null
            releaseA.countDown()
            releaseB.countDown()
            aThread.join(2_000)
            bThread?.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // H7-02 / M5-03: dequeued deferred append vs clear / explicit replacement
    // ------------------------------------------------------------------

    @Test
    fun h702DequeuedDeferredAppendRevokedByClearWritesNoHistory() {
        val provider = ScriptedProvider(listOf({ finishDecision("D不应执行") }))
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h702_clear", name = "清理追加流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val actionEntered = CountDownLatch(1)
        val releaseAction = CountDownLatch(1)
        val firstAction = AtomicBoolean(true)
        h.service.actionHook = { kind ->
            if (kind == "key:back" && firstAction.compareAndSet(true, false)) {
                actionEntered.countDown()
                if (!releaseAction.await(5, TimeUnit.SECONDS)) error("action release timeout")
            }
        }
        val submitA = Thread({
            h.taskEngine.submit("执行 ${wf.name}", TaskSource.AUTOMATION)
        }, "submit-h702-A").apply { isDaemon = true; start() }
        assertTrue(actionEntered.await(3, TimeUnit.SECONDS))
        val idA = h.taskEngine.current.value?.id
        assertNotNull(idA)
        assertTrue("append must be accepted", h.taskEngine.appendInstruction(idA, "追加任务D"))

        val dequeued = CountDownLatch(1)
        val releaseDequeue = CountDownLatch(1)
        val drainFinished = CountDownLatch(1)
        h.taskEngine.afterDeferredDequeueHook = {
            dequeued.countDown()
            if (!releaseDequeue.await(5, TimeUnit.SECONDS)) error("dequeue release timeout")
        }
        h.taskEngine.afterDrainFinishedHook = { drainFinished.countDown() }
        try {
            releaseAction.countDown()
            submitA.join(5_000)
            assertTrue("drainer must dequeue the deferred append", dequeued.await(3, TimeUnit.SECONDS))

            // Clear all data while the append is taken out but not yet submitted.
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()

            releaseDequeue.countDown()
            assertTrue("drainer must finish", drainFinished.await(3, TimeUnit.SECONDS))
            Thread.sleep(100)

            assertEquals("deferred append must not call the model", 0, provider.decideCalls.get())
            assertTrue("only A's pre-clear action may exist: ${h.service.actions}", h.service.actions == listOf("key:back"))
            assertTrue("no task rows may be resurrected after clear: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
            assertTrue("no audit may be written after clear: ${h.db.listAudit()}", h.db.listAudit().isEmpty())
            assertFalse("gate must be released", h.gate.isHeld())
            assertNull(h.taskEngine.statusFor(null))
        } finally {
            h.taskEngine.afterDeferredDequeueHook = null
            h.taskEngine.afterDrainFinishedHook = null
            h.service.actionHook = null
            releaseAction.countDown()
            releaseDequeue.countDown()
        }
    }

    @Test
    fun h702ExplicitReplacementRevokesTakenOutAppendEvenWhenReplacementIsBusy() {
        val bDecideEntered = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val provider = ScriptedProvider(
            listOf(
                {
                    bDecideEntered.countDown()
                    if (!releaseB.await(5, TimeUnit.SECONDS)) error("B decide release timeout")
                    finishDecision("B完成")
                },
                { finishDecision("替换完成") },
                { finishDecision("D不应执行") },
            )
        )
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h702_replace", name = "替换追加流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val actionEntered = CountDownLatch(1)
        val releaseAction = CountDownLatch(1)
        val firstAction = AtomicBoolean(true)
        h.service.actionHook = { kind ->
            if (kind == "key:back" && firstAction.compareAndSet(true, false)) {
                actionEntered.countDown()
                if (!releaseAction.await(5, TimeUnit.SECONDS)) error("action release timeout")
            }
        }
        val submitA = Thread({
            h.taskEngine.submit("执行 ${wf.name}", TaskSource.AUTOMATION)
        }, "submit-h702r-A").apply { isDaemon = true; start() }
        assertTrue(actionEntered.await(3, TimeUnit.SECONDS))
        val idA = h.taskEngine.current.value?.id
        assertNotNull(idA)
        assertTrue(h.taskEngine.appendInstruction(idA, "追加任务D"))

        val dequeued = CountDownLatch(1)
        val releaseDequeue = CountDownLatch(1)
        val busyRequeueHook = CountDownLatch(1)
        val releaseBusyHook = CountDownLatch(1)
        val replaceResult = AtomicReference<SubmitResult?>()
        val drainFinished = CountDownLatch(1)
        h.taskEngine.afterDeferredDequeueHook = {
            dequeued.countDown()
            if (!releaseDequeue.await(5, TimeUnit.SECONDS)) error("dequeue release timeout")
        }
        val replacementDone = CountDownLatch(1)
        h.taskEngine.beforeDeferredBusyRequeueHook = {
            busyRequeueHook.countDown()
            replaceResult.set(
                runBlocking { h.taskEngine.replaceWithNew(idA!!, "替换指令C", TaskSource.WEB) },
            )
            replacementDone.countDown()
            if (!releaseBusyHook.await(5, TimeUnit.SECONDS)) error("busy hook release timeout")
        }
        h.taskEngine.afterDrainFinishedHook = { drainFinished.countDown() }
        var submitB: Thread? = null
        try {
            releaseAction.countDown()
            submitA.join(5_000)
            assertTrue("drainer must dequeue deferred append", dequeued.await(3, TimeUnit.SECONDS))
            submitB = Thread({
                h.taskEngine.submit("任务B", TaskSource.APP)
            }, "submit-h702r-B").apply { isDaemon = true; start() }
            assertTrue("B must enter decide", bDecideEntered.await(3, TimeUnit.SECONDS))

            // Release D: gate is held by B -> D gets Busy, and explicit replacement revokes A
            // before the Busy requeue can put D back into the deferred container.
            releaseDequeue.countDown()
            assertTrue("deferred busy requeue hook must run", busyRequeueHook.await(3, TimeUnit.SECONDS))
            assertTrue("replacement must run inside requeue hook", replacementDone.await(3, TimeUnit.SECONDS))
            assertTrue("replacement must return Busy while B holds the gate", replaceResult.get() is SubmitResult.Busy)
            releaseBusyHook.countDown()
            assertTrue("drainer must finish", drainFinished.await(3, TimeUnit.SECONDS))

            releaseB.countDown()
            submitB?.join(5_000)
            val idB = h.taskEngine.current.value?.id ?: error("B missing")
            assertSuccessTerminal(awaitTaskTerminal(h, idB))
            // D must not have been requeued: trigger another drain and verify no D execution.
            h.taskEngine.requestMcpQueueDrain()
            Thread.sleep(100)
            assertEquals("D must never call the model", 1, provider.decideCalls.get())
            assertTrue(
                "D task row must never be created: ${h.db.listTasks().map { it.instruction }}",
                h.db.listTasks().none { it.instruction == "追加任务D" },
            )

            // A later explicit replacement starts normally.
            val replaced = runBlocking { h.taskEngine.replaceWithNew(idA!!, "替换指令C2", TaskSource.WEB) }
            assertTrue("replacement should start once idle, got=$replaced", replaced is SubmitResult.Started)
            val replacementId = (replaced as SubmitResult.Started).taskId
            assertSuccessTerminal(awaitTaskTerminal(h, replacementId))
            assertTrue(h.db.listTasks().any {
                it.instruction == "替换指令C2" &&
                    (it.status == TaskStatus.SUCCEEDED || it.status == TaskStatus.DONE_UNVERIFIED)
            })
            assertTrue(h.db.listTasks().none { it.instruction == "追加任务D" })
        } finally {
            h.taskEngine.afterDeferredDequeueHook = null
            h.taskEngine.beforeDeferredBusyRequeueHook = null
            h.taskEngine.afterDrainFinishedHook = null
            h.service.actionHook = null
            releaseAction.countDown()
            releaseDequeue.countDown()
            releaseBusyHook.countDown()
            releaseB.countDown()
            submitA.join(2_000)
            submitB?.join(2_000)
        }
    }

    @Test
    fun h601QueueHeadClearBetweenTakeAndAdmissionWritesNothing() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        assertTrue(h.gate.tryAcquire("blocker"))
        val queued = h.taskEngine.submitMcp("队列任务", queueIfBusy = true, preferredTaskId = "t_h601_take")
        assertTrue("queued=$queued", queued is McpSubmitResult.Queued)
        h.gate.onReleased = null
        h.gate.release("blocker")

        val taken = CountDownLatch(1)
        val releaseTake = CountDownLatch(1)
        val drainFinished = CountDownLatch(1)
        h.taskEngine.afterQueueTakeHook = {
            if (Thread.currentThread().name == "drain-h601-take") {
                taken.countDown()
                if (!releaseTake.await(5, TimeUnit.SECONDS)) error("take hook release timeout")
            }
        }
        h.taskEngine.afterDrainFinishedHook = { drainFinished.countDown() }
        val drainDone = CountDownLatch(1)
        val drain = Thread({
            try {
                h.taskEngine.requestMcpQueueDrain()
            } finally {
                drainDone.countDown()
            }
        }, "drain-h601-take").apply { isDaemon = true; start() }
        try {
            assertTrue("head must be taken before admission", taken.await(3, TimeUnit.SECONDS))
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            releaseTake.countDown()
            assertTrue(drainDone.await(3, TimeUnit.SECONDS))
            drain.join(2_000)
            assertTrue(drainFinished.await(3, TimeUnit.SECONDS))
            assertTrue("no action after clear: ${h.service.actions}", h.service.actions.isEmpty())
            assertEquals(0, provider.decideCalls.get())
            assertTrue("no task rows after clear: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
            assertTrue("no aliases after clear", h.aliasStore.resolveInternalId("t_h601_take") == null)
            assertTrue("no audits after clear: ${h.db.listAudit()}", h.db.listAudit().isEmpty())
            assertTrue("no idempotency rows after clear", h.db.loadMcpIdempotencyRecords().isEmpty())
            assertNull(h.taskEngine.statusFor("t_h601_take"))
            assertNull(h.taskEngine.statusFor(null))
            assertFalse(h.gate.isHeld())
        } finally {
            h.taskEngine.afterQueueTakeHook = null
            h.taskEngine.afterDrainFinishedHook = null
            releaseTake.countDown()
            drain.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // M5-02 / M7-06: empty drainer idle check must not report Busy
    // ------------------------------------------------------------------

    @Test
    fun m502EmptyQueueDrainerDoesNotBlockOnBusyRejectDirectStart() {
        val provider = ScriptedProvider(listOf({ finishDecision("直接完成") }))
        val h = harness(provider)
        val claimed = CountDownLatch(1)
        val releaseClaim = CountDownLatch(1)
        h.taskEngine.afterDrainClaimHook = {
            if (Thread.currentThread().name == "drain-empty-m502") {
                claimed.countDown()
                if (!releaseClaim.await(5, TimeUnit.SECONDS)) error("claim release timeout")
            }
        }
        val drainDone = CountDownLatch(1)
        val drain = Thread({
            try {
                h.taskEngine.requestMcpQueueDrain()
            } finally {
                drainDone.countDown()
            }
        }, "drain-empty-m502").apply { isDaemon = true; start() }
        try {
            assertTrue("empty drain must reach claim hook", claimed.await(3, TimeUnit.SECONDS))
            val direct = h.taskEngine.submitMcp("直接任务", queueIfBusy = false)
            assertTrue("idle empty-queue drain window must allow direct start, got=$direct", direct is McpSubmitResult.Started)
            releaseClaim.countDown()
            assertTrue(drainDone.await(3, TimeUnit.SECONDS))
            val id = (direct as McpSubmitResult.Started).taskId
            assertSuccessTerminal(awaitTaskTerminal(h, id))
        } finally {
            h.taskEngine.afterDrainClaimHook = null
            releaseClaim.countDown()
            drain.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // H6-02 / M7-03: omitted task_id prefers pending B over displayed history A
    // ------------------------------------------------------------------

    @Test
    fun h602OmittedStopTaskCancelsPendingBWhileHistoryAStillDisplayed() {
        val provider = ScriptedProvider(listOf({ finishDecision("A完成") }))
        val h = harness(provider)
        val submittedA = h.taskEngine.submit("任务A", TaskSource.APP)
        assertTrue(submittedA is SubmitResult.Started)
        val idA = (submittedA as SubmitResult.Started).taskId
        assertSuccessTerminal(awaitTaskTerminal(h, idA))
        assertEquals("A remains the displayed terminal history", idA, h.taskEngine.current.value?.id)
        assertTrue(h.taskEngine.current.value?.status?.isTerminal == true)

        val atBind = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        h.taskEngine.beforeIdempotencyBindHook = {
            atBind.countDown()
            if (!releaseBind.await(5, TimeUnit.SECONDS)) error("bind hook timeout")
        }
        val bResult = AtomicReference<String?>()
        val bThread = Thread({
            bResult.set(reserveAndSubmit(h, "K_h602_omitted", "任务B", queueIfBusy = false))
        }, "submit-h602-B").apply { isDaemon = true; start() }
        try {
            assertTrue("B must pause in DB pre-publish window", atBind.await(3, TimeUnit.SECONDS))
            val target = h.taskEngine.statusFor(null)
            assertNotNull("omitted status must resolve starting B, not history A", target)
            assertTrue("B id must differ from history A", target!!.taskId != idA)
            assertEquals("running", target.status)

            val receipt = h.mcpServer.stopTaskForTest(null)
            assertTrue("receipt=$receipt", receipt.contains("\"cancel_accepted\":true"))
            assertTrue("receipt=$receipt", receipt.contains("\"status\":\"cancelled\""))
            assertTrue("receipt=$receipt", receipt.contains("\"terminal\":true"))
            assertTrue("receipt=$receipt", receipt.contains("\"task_id\":\"${target.taskId}\""))

            releaseBind.countDown()
            bThread.join(5_000)
            assertFalse(bThread.isAlive)
            assertEquals(
                "B cancelled before start must report the original external task id",
                "cancelled:${target.taskId}",
                bResult.get(),
            )
            waitUntil(5_000L) { h.db.getTask(target.taskId)?.status == TaskStatus.CANCELLED }
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(target.taskId)?.status)
            assertEquals("cancelled", h.taskEngine.statusFor(target.taskId)?.status)
            val savedA = h.db.getTask(idA)
            assertTrue("history A must remain completed: ${savedA?.status}",
                savedA?.status == TaskStatus.SUCCEEDED || savedA?.status == TaskStatus.DONE_UNVERIFIED)
            assertEquals("only history A may call the model", 1, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())
        } finally {
            h.taskEngine.beforeIdempotencyBindHook = null
            releaseBind.countDown()
            bThread.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // M7-04 / M5-08: NEEDS_USER cancel in publish->save window keeps full record
    // ------------------------------------------------------------------

    @Test
    fun m704NeedsUserCancelInPublishSaveWindowKeepsStepsAndAppends() {
        val provider = ScriptedProvider(listOf({ pressKeyDecision("back") }, { finishDecision("fallback") }))
        val h = harness(provider)
        val normal = defaultSnapshot()
        val sensitive = normal.copy(id = "s-sensitive", hasSensitiveField = true, fingerprint = "fp-sensitive")
        val actionEntered = CountDownLatch(1)
        val releaseAction = CountDownLatch(1)
        val firstAction = AtomicBoolean(true)
        h.service.actionHook = { kind ->
            if (kind == "key:back" && firstAction.compareAndSet(true, false)) {
                actionEntered.countDown()
                if (!releaseAction.await(5, TimeUnit.SECONDS)) error("action release timeout")
            }
        }
        h.service.captureOverride = {
            if (h.service.captureCount.get() >= 2) CaptureResult.Ok(sensitive)
            else CaptureResult.Ok(normal)
        }
        val atSave = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        h.taskEngine.beforeFinalizeSaveHook = {
            atSave.countDown()
            if (!releaseSave.await(5, TimeUnit.SECONDS)) error("save hook timeout")
        }
        val submitResult = AtomicReference<SubmitResult?>()
        val submitThread = Thread({
            submitResult.set(h.taskEngine.submit("先执行一步再进入需用户处理", TaskSource.APP))
        }, "submit-m704").apply { isDaemon = true; start() }
        try {
            assertTrue("first action must block", actionEntered.await(3, TimeUnit.SECONDS))
            val id = h.taskEngine.current.value?.id ?: error("active task missing")
            assertTrue("append must be accepted before NEEDS_USER", h.taskEngine.appendInstruction(id, "追加记录"))
            releaseAction.countDown()
            assertTrue("finalize publish->save hook must run", atSave.await(5, TimeUnit.SECONDS))
            assertEquals(
                "status=${h.taskEngine.current.value?.status} steps=${h.taskEngine.current.value?.steps} " +
                    "decide=${provider.decideCalls.get()} complete=${provider.completeCalls.get()} " +
                    "captures=${h.service.captureCount.get()}",
                TaskStatus.NEEDS_USER,
                h.taskEngine.current.value?.status,
            )

            assertTrue("NEEDS_USER cancel must be accepted in publish->save window", h.taskEngine.cancelTaskById(id, "mcp_stop"))
            assertEquals("cancel must persist full CANCELLED row immediately", TaskStatus.CANCELLED, h.db.getTask(id)?.status)
            releaseSave.countDown()
            submitThread.join(5_000)
            assertTrue(submitResult.get() is SubmitResult.Started)
            waitUntil(5_000L) { !h.gate.isHeld() }
            val saved = h.db.getTask(id)!!
            assertEquals(TaskStatus.CANCELLED, saved.status)
            assertEquals("mcp_stop", saved.cancelReason)
            assertEquals("cancel label summary", "MCP 远程终止", saved.resultSummary)
            assertTrue(
                "executed step must survive cancel: ${saved.steps}",
                saved.steps.any { it.actionJson.contains("press_key") },
            )
            assertTrue(
                "appended voice record must survive cancel: ${saved.voiceTranscripts}",
                saved.voiceTranscripts.any { it.text == "追加记录" },
            )
            assertTrue("handling must survive", saved.handling.isNotBlank())
            assertNull("cancelled NEEDS_USER clears current memory state", h.taskEngine.current.value)
            val status = h.taskEngine.statusFor(id)
            assertEquals("cancelled", status?.status)
            assertTrue(status?.terminal == true)
            assertTrue("only one model decision before sensitive screen", provider.decideCalls.get() <= 1)
            assertEquals("normal -> sensitive captures: db steps count", 1, saved.steps.size)
            // L8-01: result notification follows the final CANCELLED decision, never stale NEEDS_USER.
            val notification = resultNotification(app())
            assertNotNull("cancelled result notification must be posted", notification)
            val title = notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            assertTrue("title=$title text=$text must show cancelled",
                title.contains("已终止") || text.contains("已终止"))
            assertFalse("title=$title text=$text must not publish stale NEEDS_USER",
                title.contains("需要你处理") || text.contains("需要你处理"))
        } finally {
            h.taskEngine.beforeFinalizeSaveHook = null
            h.service.actionHook = null
            releaseAction.countDown()
            releaseSave.countDown()
            submitThread.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // L8-01 residual: cancel after effectiveStatus read suppresses stale NEEDS_USER
    // ------------------------------------------------------------------

    @Test
    fun l801rCancelAfterTerminalStatusReadSuppressesStaleNeedsUserNotification() {
        TaskForegroundService.resetStateForTest()
        val context = app()
        val shadowApp = Shadows.shadowOf(context)
        shadowApp.clearStartedServices()
        val foregroundController = Robolectric.buildService(TaskForegroundService::class.java).create()
        val foregroundService = foregroundController.get()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        h.service.current = defaultSnapshot(hasSensitiveField = true)
        val atRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        h.taskEngine.afterTerminalStatusReadHook = {
            atRead.countDown()
            if (!releaseRead.await(5, TimeUnit.SECONDS)) error("terminal status read hook timeout")
        }
        val submitted = AtomicReference<SubmitResult?>()
        val submitThread = Thread({
            submitted.set(h.taskEngine.submit("敏感页等待用户", TaskSource.APP))
        }, "submit-l801r").apply { isDaemon = true; start() }
        try {
            assertTrue("finalize must pause after effectiveStatus read", atRead.await(5, TimeUnit.SECONDS))
            val id = h.taskEngine.current.value?.id ?: error("NEEDS_USER task missing")
            assertEquals(TaskStatus.NEEDS_USER, h.taskEngine.current.value?.status)
            assertEquals(TaskStatus.NEEDS_USER, h.db.getTask(id)?.status)
            // Bring the real foreground service to running so finish()'s stop is observable.
            var startIndex = 1
            while (true) {
                val intent = shadowApp.nextStartedService ?: break
                foregroundService.onStartCommand(intent, 0, startIndex++)
            }
            assertEquals(id, TaskForegroundService.currentOwner())

            assertTrue("NEEDS_USER cancel must be accepted in read→publish window",
                h.taskEngine.cancelTaskById(id, "mcp_stop"))
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(id)?.status)
            releaseRead.countDown()
            submitThread.join(5_000)
            assertFalse(submitThread.isAlive)
            assertTrue("submit must return Started", submitted.get() is SubmitResult.Started)
            waitUntil(5_000L) { !h.gate.isHeld() }

            val notification = resultNotification(context)
            assertNotNull("cancelled result notification must be posted", notification)
            val title = notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            assertTrue("title=$title text=$text must show cancelled",
                title.contains("已终止") || text.contains("已终止"))
            assertFalse("title=$title text=$text must not publish stale NEEDS_USER",
                title.contains("需要你处理") || text.contains("需要你处理"))
            assertNull("foreground owner must be cleared by finish", TaskForegroundService.currentOwner())
            val stopped = shadowApp.nextStoppedService
            assertNotNull("foreground service stop must be requested", stopped)
            assertEquals(TaskForegroundService::class.java.name, stopped?.component?.className)
            val saved = h.db.getTask(id) ?: error("cancelled terminal row missing")
            assertEquals(TaskStatus.CANCELLED, saved.status)
            assertEquals("mcp_stop", saved.cancelReason)
            val status = h.taskEngine.statusFor(id)
            assertEquals("cancelled", status?.status)
            assertTrue(status?.terminal == true)
        } finally {
            h.taskEngine.afterTerminalStatusReadHook = null
            releaseRead.countDown()
            submitThread.join(2_000)
            runCatching { foregroundController.destroy() }
        }
    }

    // ------------------------------------------------------------------
    // M5-09 / M6-01: first SELECT failure retry excludes new in-process B
    // ------------------------------------------------------------------

    @Test
    fun m509RecoveryRetryAfterSelectFailureExcludesNewInProcessTask() {
        val context = app()
        val db = AppDatabase(context)
        db.saveTask(
            TaskRecord(
                id = "t_orphan_r11", source = TaskSource.MCP.wire, instruction = "孤儿任务",
                status = TaskStatus.RUNNING, createdAt = 1L, startedAt = 1L,
            )
        )
        db.saveRun(
            RunRecord(
                id = "run_orphan_r11", workflowId = "wf", workflowVersion = 1, workflowName = "旧流程",
                triggerType = "instruction", status = TaskStatus.RUNNING, startedAt = 1L,
            )
        )
        // Simulate the first recovery snapshot SELECT failing (tables temporarily unavailable).
        db.writableDatabase.execSQL("ALTER TABLE tasks RENAME TO tasks_r11_old")
        db.writableDatabase.execSQL("ALTER TABLE runs RENAME TO runs_r11_old")
        val decideEntered = CountDownLatch(1)
        val releaseDecide = CountDownLatch(1)
        val provider = ScriptedProvider(
            listOf({
                decideEntered.countDown()
                if (!releaseDecide.await(5, TimeUnit.SECONDS)) error("B decide release timeout")
                finishDecision("B完成")
            })
        )
        val h = harness(provider, database = db)
        try {
            assertNotNull("initial SELECT failure must leave recovery unavailable", h.taskEngine.startupRecoveryUnavailable())
            // Restore the DB and start an ordinary App task B (RUNNING while provider blocked).
            db.writableDatabase.execSQL("ALTER TABLE tasks_r11_old RENAME TO tasks")
            db.writableDatabase.execSQL("ALTER TABLE runs_r11_old RENAME TO runs")
            val submittedB = AtomicReference<SubmitResult?>()
            val submitB = Thread({
                submittedB.set(h.taskEngine.submit("普通任务B", TaskSource.APP))
            }, "submit-r11-B").apply { isDaemon = true; start() }
            assertTrue("B must reach decide", decideEntered.await(3, TimeUnit.SECONDS))
            val idB = h.taskEngine.current.value?.id
            assertNotNull("B must be active", idB)
            assertEquals(TaskStatus.RUNNING, db.getTask(idB!!)?.status)

            // Querying the orphan retries recovery: old orphan is terminalized, B is untouched.
            val orphan = h.taskEngine.statusFor("t_orphan_r11")
            assertNotNull(orphan)
            assertEquals("failed", orphan!!.status)
            assertEquals("interrupted", orphan.errorCode)
            assertEquals(TaskStatus.FAILED, db.getTask("t_orphan_r11")?.status)
            assertEquals(TaskStatus.FAILED, db.getRun("run_orphan_r11")?.status)
            assertEquals("new in-process B must stay RUNNING", TaskStatus.RUNNING, db.getTask(idB)?.status)
            assertEquals(idB, h.taskEngine.current.value?.id)

            releaseDecide.countDown()
            submitB.join(5_000)
            assertTrue("B must start", submittedB.get() is SubmitResult.Started)
            assertSuccessTerminal(awaitTaskTerminal(h, idB))
        } finally {
            releaseDecide.countDown()
        }
    }

    // ------------------------------------------------------------------
    // M5-06 / M7-08: TextPlanner launch fallback to toggle canonical summary/progress
    // ------------------------------------------------------------------

    @Test
    fun m506TextPlannerLaunchToggleFallbackUsesResolvedControlSummaryAndSafeProgress() {
        val wlan = ScreenElement(
            1, "WLAN", "", "", "id/wlan", "android.widget.Switch",
            Rect(0, 0, 100, 100),
            clickable = true, longClickable = false, scrollable = false, editable = false,
            checkable = true, checked = false, enabled = true, packageName = "com.android.settings",
        )
        val planJson = """{"needs_vision":false,"reason":"","steps":[{"action":"launch_app","app":"WLAN开关"}]}"""
        val provider = ScriptedProvider(
            script = listOf({ error("visual loop must not run") }),
            completeScript = listOf({ planJson }),
        )
        val h = harness(provider)
        h.settings.update {
            it.copy(confirmChange = false, confirmSecurity = false, confirmSend = false, confirmDelete = false, confirmMoney = false)
        }
        h.service.current = defaultSnapshot(elements = listOf(wlan))
        val submitted = h.taskEngine.submit("帮我设置WLAN开关", TaskSource.APP)
        assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        assertSuccessTerminal(awaitTaskTerminal(h, id))
        assertTrue("text planner complete must run", provider.completeCalls.get() >= 1)
        assertEquals("visual loop must not run", 0, provider.decideCalls.get())
        val saved = h.db.getTask(id)!!
        assertEquals(TaskStatus.SUCCEEDED, saved.status)
        assertEquals("已打开「WLAN」", saved.resultSummary)
        assertFalse("raw launch query must not leak: ${saved.resultSummary}", saved.resultSummary.orEmpty().contains("WLAN开关"))
        assertTrue("toggle action must be recorded: ${saved.steps}", saved.steps.any { it.actionSummary.contains("WLAN") })
        assertTrue("notification progress leaked raw query: ${h.service.notificationTextsAtCapture}",
            h.service.notificationTextsAtCapture.filterNotNull().none { it.contains("WLAN开关") })
        assertTrue("resolved toggle must be dispatched: ${h.service.actions}", h.service.actions.any { it.startsWith("toggle:WLAN:") })
    }

    @Test
    fun textPlannerSearchStepsCompleteAsSucceededAfterReadback() {
        val input = ScreenElement(
            1, "", "", "搜索或输入网址", "id/url_bar", "android.widget.EditText",
            Rect(10, 10, 700, 70),
            clickable = true, longClickable = false, scrollable = false, editable = true,
            checkable = false, checked = false, enabled = true, packageName = "com.huawei.browser",
        )
        val searchButton = ScreenElement(
            2, "", "搜索", "", "", "android.widget.Button",
            Rect(720, 10, 900, 70),
            clickable = true, longClickable = false, scrollable = false, editable = false,
            checkable = false, checked = false, enabled = true, packageName = "com.huawei.browser",
        )
        val planJson = """{"needs_vision":false,"reason":"","steps":[
          {"action":"tap","target":"搜索","role":"input"},
          {"action":"type","text":"示例游戏","target":"搜索","role":"input"},
          {"action":"tap","target":"搜索","role":"button"}
        ]}"""
        val provider = ScriptedProvider(
            script = listOf({ error("visual loop must not run") }),
            completeScript = listOf({ planJson }),
        )
        val h = harness(provider)
        h.settings.update {
            it.copy(confirmChange = false, confirmSecurity = false, confirmSend = false, confirmDelete = false, confirmMoney = false)
        }
        h.service.current = defaultSnapshot(
            elements = listOf(input, searchButton),
            packageName = "com.huawei.browser",
            pageText = "搜索 示例游戏",
        )
        val submitted = h.taskEngine.submit("搜索示例游戏", TaskSource.APP)
        assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        assertSuccessTerminal(awaitTaskTerminal(h, id))
        val saved = h.db.getTask(id)!!
        assertEquals(TaskStatus.SUCCEEDED, saved.status)
        assertEquals("visual loop must not run", 0, provider.decideCalls.get())
        assertTrue("input must be typed: ${h.service.typeCalls}", h.service.typeCalls.any { it.contains("示例游戏") })
        assertEquals("no extra verification tap", 3, h.service.actions.count { it.startsWith("tapElement:") || it.startsWith("type:") })
    }

    // ------------------------------------------------------------------
    // H7-04 / M7-09: text plan / quick command / single vision late acceptance
    // ------------------------------------------------------------------

    @Test
    fun h704TextPlanStepCrossingDeadlineAfterDispatchFailsWithStepAndHint() {
        val clock = AtomicLong(1_000_000L)
        val planJson = """{"needs_vision":false,"reason":"","steps":[{"action":"press_key","key":"back"}]}"""
        val provider = ScriptedProvider(
            script = listOf({ error("visual loop must not run") }),
            completeScript = listOf({ planJson }),
        )
        val h = harness(
            provider,
            elapsedClock = { clock.get() },
            pause = { ms -> clock.addAndGet(ms.coerceAtLeast(0L)) },
        )
        // Initial stable snapshot is normal; the post-action readback crosses the absolute deadline.
        h.service.captureOverride = {
            if (h.service.captureCount.get() >= 2) clock.addAndGet(700_000L)
            CaptureResult.Ok(h.service.current)
        }
        val submitted = h.taskEngine.submit("操作返回键", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        waitUntil(8_000L) { h.db.getTask(id)?.status?.isTerminal == true }
        val saved = h.db.getTask(id)!!
        assertEquals(TaskStatus.FAILED, saved.status)
        assertEquals("timeout", saved.errorCode)
        assertTrue("summary must preserve human-verify hint: ${saved.resultSummary}",
            saved.resultSummary.orEmpty().contains("人工核实") || saved.resultSummary.orEmpty().contains("未核实"))
        assertEquals("dispatched step must be recorded", 1, saved.steps.size)
        val step = saved.steps.single()
        assertEquals("failed", step.result)
        assertTrue("step must keep dispatch fact: ${step.postcheck}", step.postcheck.contains("已派发"))
        assertTrue("step must keep human hint: ${step.error}", step.error.orEmpty().contains("人工核实") || step.error.orEmpty().contains("未核实"))
        assertEquals(listOf("key:back"), h.service.actions)
        assertEquals("text plan must not fall back to visual model", 0, provider.decideCalls.get())
    }

    @Test
    fun m709QuickCommandDispatchedTimeoutRecordsStepAndHint() {
        val clock = AtomicLong(2_000_000L)
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider, elapsedClock = { clock.get() })
        h.service.actionHook = { kind ->
            if (kind == "key:back") clock.addAndGet(1_000_000L) // > 10 minute default budget
        }
        val submitted = h.taskEngine.submit("返回", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        waitUntil(8_000L) { h.db.getTask(id)?.status?.isTerminal == true }
        val saved = h.db.getTask(id)!!
        assertEquals(TaskStatus.FAILED, saved.status)
        assertEquals("timeout", saved.errorCode)
        assertEquals("quick command must not call model", 0, provider.decideCalls.get())
        assertEquals(listOf("key:back"), h.service.actions)
        assertEquals("dispatched quick-command step must be recorded", 1, saved.steps.size)
        val step = saved.steps.single()
        assertEquals("failed", step.result)
        assertTrue("step dispatch fact missing: $step", step.postcheck.contains("已派发") || step.error.orEmpty().contains("已派发"))
        assertTrue("step hint missing: $step", (step.error.orEmpty() + saved.resultSummary.orEmpty()).contains("人工核实"))
    }

    @Test
    fun m709SingleVisionDispatchedTimeoutRecordsStepAndHint() {
        val clock = AtomicLong(3_000_000L)
        val visionTap = ModelDecision(
            null,
            listOf(
                ModelToolCall(
                    "vision_tap", "tap",
                    buildJsonObject { put("elementId", 1) },
                )
            ),
        )
        val provider = ScriptedProvider(listOf({ visionTap }))
        val h = harness(provider, elapsedClock = { clock.get() })
        h.settings.update {
            it.copy(confirmChange = false, confirmSecurity = false, confirmSend = false, confirmDelete = false, confirmMoney = false)
        }
        h.service.current = defaultSnapshot(
            elements = listOf(
                ScreenElement(
                    1, "关闭", "", "", "id/close", "android.widget.ImageButton",
                    Rect(900, 0, 1000, 100),
                    clickable = true, longClickable = false, scrollable = false, editable = false,
                    checkable = false, checked = false, enabled = true, packageName = "com.demo",
                )
            )
        )
        h.service.actionHook = { kind ->
            if (kind.startsWith("tapElement:")) clock.addAndGet(1_000_000L)
        }
        val submitted = h.taskEngine.submit("关闭右上角的叉", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        waitUntil(8_000L) { h.db.getTask(id)?.status?.isTerminal == true }
        val saved = h.db.getTask(id)!!
        assertEquals(TaskStatus.FAILED, saved.status)
        assertEquals("timeout", saved.errorCode)
        assertTrue("single vision tap must dispatch once: ${h.service.actions}",
            h.service.actions.count { it.startsWith("tapElement:") } == 1)
        assertEquals("dispatched vision step must be recorded", 1, saved.steps.size)
        val step = saved.steps.single()
        assertEquals("failed", step.result)
        assertTrue("step dispatch fact missing: $step", step.postcheck.contains("已派发") || step.error.orEmpty().contains("已派发"))
        assertTrue("step hint missing: $step", (step.error.orEmpty() + saved.resultSummary.orEmpty()).contains("人工核实"))
    }

    // ------------------------------------------------------------------
    // H7-05: explicit text target cannot bind wrong control
    // ------------------------------------------------------------------

    @Test
    fun h705TextPlannerRejectsLooseTargetSubstrings() {
        val instruction = "标题输入‘甲’，正文输入‘乙’"
        val subtitle = """{"steps":[{"action":"type","text":"甲","target":"副标题"},{"action":"type","text":"乙","target":"正文"}]}"""
        val subtitlePlan = TextPlanner.parse(subtitle, instruction = instruction)
        assertNotNull(subtitlePlan)
        assertTrue("副标题 must not loosely match 标题", subtitlePlan!!.needsVision)
        assertTrue(subtitlePlan.steps.isEmpty())

        val singleInstruction = "标题输入‘甲’"
        val wrongTarget = """{"steps":[{"action":"type","text":"甲","target":"正文"}]}"""
        val wrongPlan = TextPlanner.parse(wrongTarget, instruction = singleInstruction)
        assertNotNull(wrongPlan)
        assertTrue("unique literal must still validate explicit target", wrongPlan!!.needsVision)
    }

    @Test
    fun h705ExplicitTargetMismatchDoesNotBindWrongUniqueEditable() {
        val body = ScreenElement(
            1, "正文", "", "", "id/body", "android.widget.EditText",
            Rect(0, 0, 1000, 100),
            clickable = false, longClickable = false, scrollable = false, editable = true,
            checkable = false, checked = false, enabled = true, packageName = "com.android.settings",
        )
        // Pure resolver behavior: explicit 标题 must not resolve 唯一 正文; generic input may.
        assertNull(PlannedTargetResolver.resolveEditable(listOf(body), "标题", "input"))
        assertEquals(1, PlannedTargetResolver.resolveEditable(listOf(body), "输入框", "input")?.id)
        val subtitle = body.copy(id = 2, text = "副标题")
        assertNull(PlannedTargetResolver.resolveEditable(listOf(subtitle), "标题", "input"))

        val planJson = """{"steps":[{"action":"type","target":"标题","role":"input","text":"甲"}]}"""
        val provider = ScriptedProvider(
            script = listOf({ error("visual loop must not run") }),
            completeScript = listOf({ planJson }),
        )
        val h = harness(provider)
        h.service.current = defaultSnapshot(elements = listOf(body))
        val submitted = h.taskEngine.submit("在标题里输入甲", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        waitUntil(8_000L) { h.db.getTask(id)?.status?.isTerminal == true }
        val saved = h.db.getTask(id)!!
        assertEquals(TaskStatus.FAILED, saved.status)
        assertEquals("input_target_mismatch", saved.errorCode)
        assertTrue("no type dispatch may happen: ${h.service.typeCalls}", h.service.typeCalls.isEmpty())
        assertTrue(h.service.actions.isEmpty())
        assertTrue("no step should be recorded", saved.steps.isEmpty())
        assertEquals(0, provider.decideCalls.get())
    }

    // ------------------------------------------------------------------
    // H5-07 / M7-01: post-repair raw absolute deadline race
    // ------------------------------------------------------------------

    @Test
    fun m701PostRepairRecordCrossingDeadlineReportsEarliestRepairDeadline() {
        val clock = AtomicLong(0L)
        val step = WorkflowStep(id = "s1", type = "tap", target = Selector(text = "设置"))
        val workflow = WorkflowDefinition(
            id = "wf_m701", name = "修复截止并列",
            policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 5000L),
            steps = listOf(step),
        )
        fun run(blockDeadline: Long, repairDeadline: Long, repairDelayTo: Long): WorkflowFallbackResolution {
            clock.set(0L)
            val session = WorkflowFallbackSession(
                runner = object : WorkflowAiRepairRunner {
                    override suspend fun repair(request: WorkflowRepairRequest, callbacks: WorkflowRepairCallbacks): WorkflowRepairOutcome {
                        clock.set(990L)
                        return WorkflowRepairOutcome.Repaired("已修复", "通过", 1)
                    }
                },
                state = WorkflowFallbackState(),
                recordStep = { clock.set(repairDelayTo) },
                updateProgress = {},
                audit = { _, _, _, _, _ -> },
                isCancelled = { false },
                awaitConfirmation = { ConfirmationChoice.APPROVED },
                verify = { _, _, _, _, _, _ -> dev.droidcue.app.agent.WorkflowRepairVerification(true, "ok") },
                clock = { clock.get() },
            )
            return runBlocking {
                session.handleFailure(
                    workflow = workflow,
                step = step,
                path = "1",
                failureCode = "element_not_found",
                failureMessage = "找不到目标",
                elapsedMs = 10L,
                deviceLocked = false,
                autoUnlockFlow = false,
                deadlineResolver = { now ->
                    WorkflowFallbackPolicy.resolveDeadlineOutcome(
                        nowElapsedMs = now,
                        taskDeadlineElapsedMs = 5000L,
                        taskTimeoutMessage = "任务超时",
                        blockDeadlineElapsedMs = blockDeadline,
                        blockTimeoutCode = "repeat_timeout",
                        blockTimeoutMessage = "块超时",
                        repairDeadlineElapsedMs = repairDeadline,
                        repairTimeoutMessage = "AI 修复超时",
                    )
                },
                )
            }
        }
        // Repair deadline 1000 < block 1050; verification at 990, record returns at 1100 ->
        // earliest raw source is the repair budget (ai_repair_timeout), never repeat_timeout.
        val repairEarlier = run(blockDeadline = 1050L, repairDeadline = 1000L, repairDelayTo = 1100L)
        assertTrue("got=$repairEarlier", repairEarlier is WorkflowFallbackResolution.Failed)
        assertEquals("ai_repair_timeout", (repairEarlier as WorkflowFallbackResolution.Failed).code)

        // Block deadline 900 < repair 1000 -> repeat_timeout.
        val blockEarlier = run(blockDeadline = 900L, repairDeadline = 1000L, repairDelayTo = 1100L)
        assertTrue("got=$blockEarlier", blockEarlier is WorkflowFallbackResolution.Failed)
        assertEquals("repeat_timeout", (blockEarlier as WorkflowFallbackResolution.Failed).code)

        // Exact block/repair tie at 1000 -> repeat block wins by priority.
        val tie = run(blockDeadline = 1000L, repairDeadline = 1000L, repairDelayTo = 1100L)
        assertTrue("got=$tie", tie is WorkflowFallbackResolution.Failed)
        assertEquals("repeat_timeout", (tie as WorkflowFallbackResolution.Failed).code)
    }

    // ------------------------------------------------------------------
    // H5-08 / M7-07: submit throw + persistent delete failure stays unavailable
    // ------------------------------------------------------------------

    @Test
    fun m707SubmitExceptionPlusDeleteFailureReturnsUnavailableToAllCallers() {
        val h = harness(ScriptedProvider(listOf({ finishDecision() })))
        val store = McpIdempotencyStore(persistence = DbMcpIdempotencyPersistence(h.db))
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_idem_delete_r11 BEFORE DELETE ON mcp_idempotency " +
                "BEGIN SELECT RAISE(ABORT, 'delete failed'); END"
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val submits = AtomicInteger(0)
        val first = AtomicReference<String?>()
        val preferredId = AtomicReference<String?>()
        val t1 = Thread({
            first.set(
                store.runReserved<String>(
                    key = "K_throw_delete",
                    submit = { preferred ->
                        preferredId.set(preferred)
                        submits.incrementAndGet()
                        entered.countDown()
                        if (!release.await(5, TimeUnit.SECONDS)) error("release timeout")
                        throw IllegalStateException("db listWorkflows failed")
                    },
                    taskIdOf = { null },
                    findStatus = { null },
                    onReuse = { id, _ -> "reuse:$id" },
                    onUnavailable = { id -> "unavailable:$id" },
                )
            )
        }, "idem-throw-t1").apply { isDaemon = true; start() }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        val second = AtomicReference<String?>()
        val t2 = Thread({
            second.set(
                store.runReserved<String>(
                    key = "K_throw_delete",
                    submit = { error("must not submit twice") },
                    taskIdOf = { "x" },
                    findStatus = { null },
                    onReuse = { id, _ -> "reuse:$id" },
                    onUnavailable = { id -> "unavailable:$id" },
                )
            )
        }, "idem-throw-t2").apply { isDaemon = true; start() }
        Thread.sleep(100)
        assertTrue("same-key waiter must wait for in-flight submit", t2.isAlive)
        release.countDown()
        t1.join(3_000)
        t2.join(3_000)
        assertFalse(t1.isAlive)
        assertFalse(t2.isAlive)
        assertEquals("original caller must receive unavailable without throwing", "unavailable:${preferredId.get()}", first.get())
        assertEquals("waiter receipt must match original", first.get(), second.get())
        assertEquals(
            "later retry must stay unavailable",
            "unavailable:${preferredId.get()}",
            store.runReserved<String>(
                key = "K_throw_delete",
                submit = { error("must not replay") },
                taskIdOf = { "x" },
                findStatus = { null },
                onReuse = { id, _ -> "reuse:$id" },
                onUnavailable = { id -> "unavailable:$id" },
            ),
        )
        assertEquals(1, submits.get())
        val cause = store.unusableCauseForTest("K_throw_delete")
        assertTrue("original exception must be preserved for diagnostics: $cause",
            cause is IllegalStateException && cause.message == "db listWorkflows failed")
    }

    // ------------------------------------------------------------------
    // M6-02 / M7-05: stale start intent does not stop newer owner; stop intents distinct
    // ------------------------------------------------------------------

    @Test
    fun m602StaleStartIntentAndStaleStopActionNeverAffectNewerOwner() {
        TaskForegroundService.resetStateForTest()
        val context = app()
        val service = Robolectric.buildService(TaskForegroundService::class.java).create().get()
        val shadowApp = Shadows.shadowOf(context)
        shadowApp.clearStartedServices()

        TaskForegroundService.start(context, "标题A", "A运行中", ownerId = "ownerA")
        val intentA = shadowApp.nextStartedService
        assertNotNull(intentA)
        assertEquals("ownerA", intentA!!.getStringExtra(TaskForegroundService.EXTRA_OWNER))
        TaskForegroundService.finish(context, "完成A", "A结束", ownerId = "ownerA")

        TaskForegroundService.start(context, "标题B", "B运行中", ownerId = "ownerB")
        val intentB = shadowApp.nextStartedService
        assertNotNull(intentB)
        assertEquals("ownerB", intentB!!.getStringExtra(TaskForegroundService.EXTRA_OWNER))
        assertEquals("ownerB", TaskForegroundService.currentOwner())

        val shadowService = Shadows.shadowOf(service)
        // Deliver A's stale start intent after B became the current owner.
        service.onStartCommand(intentA, 0, 1)
        assertFalse("stale start intent must not stop newer owner's service", shadowService.isStoppedBySelf)
        assertEquals("ownerB must remain current", "ownerB", TaskForegroundService.currentOwner())

        // Matching B intent starts the foreground notification normally.
        service.onStartCommand(intentB, 0, 2)
        assertNotNull("foreground notification attached", shadowService.lastForegroundNotification)
        assertFalse(shadowService.isStoppedBySelf)

        // Stop PendingIntents are distinct per owner and carry the owner id.
        val stopA = NotificationHelper.taskStopIntent(context, "ownerA")
        val stopB = NotificationHelper.taskStopIntent(context, "ownerB")
        assertFalse("stop PendingIntents must be distinct per owner", stopA == stopB)
        // A delayed click from A's stop intent must not cancel B's owner token/service.
        val ownerBBefore = TaskForegroundService.currentOwner()
        assertEquals("ownerB", ownerBBefore)
        TaskForegroundService.finish(context, "完成B", "B结束", ownerId = "ownerB")
        assertNull("finish B clears current owner", TaskForegroundService.currentOwner())
        // Stale finish from A after B took over is a no-op (owner already cleared/finish A ignored).
        TaskForegroundService.finish(context, "完成A", "A重复结束", ownerId = "ownerA")
        assertNull(TaskForegroundService.currentOwner())
    }

    // ------------------------------------------------------------------
    // M6-02: real ControlReceiver stops only exact owner, not successor B
    // ------------------------------------------------------------------

    @Test
    fun m602ControlReceiverStaleStopDoesNotCancelNewerInstance() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("B完成") })))
        // B blocks inside its dispatched action so it is active while A's delayed stop arrives.
        val actionEntered = CountDownLatch(1)
        val releaseAction = CountDownLatch(1)
        val first = AtomicBoolean(true)
        h.service.actionHook = { kind ->
            if (kind == "key:back" && first.compareAndSet(true, false)) {
                actionEntered.countDown()
                if (!releaseAction.await(5, TimeUnit.SECONDS)) error("action release timeout")
            }
        }
        val submitB = Thread({
            h.taskEngine.submit("返回", TaskSource.APP)
        }, "submit-r11-control-B").apply { isDaemon = true; start() }
        try {
            assertTrue(actionEntered.await(3, TimeUnit.SECONDS))
            val idB = h.taskEngine.current.value?.id ?: error("B missing")
            assertTrue(h.taskEngine.current.value?.isActive == true)

            // Real notification stop PendingIntents: distinct identity + owner extras per instance.
            val context = app()
            val pendingA = NotificationHelper.taskStopIntent(context, "ownerA-stale")
            val pendingB = NotificationHelper.taskStopIntent(context, idB)
            val intentA = Shadows.shadowOf(pendingA).savedIntent
            val intentB = Shadows.shadowOf(pendingB).savedIntent
            assertEquals(ControlReceiver.ACTION_STOP_TASK, intentA.action)
            assertEquals("ownerA-stale", intentA.getStringExtra(TaskForegroundService.EXTRA_OWNER))
            assertEquals(idB, intentB.getStringExtra(TaskForegroundService.EXTRA_OWNER))
            assertTrue("stop PendingIntents must have distinct data identity",
                intentA.data != null && intentB.data != null && intentA.data != intentB.data)

            // Delayed click of A's notification stop must not cancel active B (Task or workflow).
            ControlReceiver().handleTaskStopAction(intentA, h.taskEngine, h.runner)
            assertTrue("B must remain active after stale stop", h.taskEngine.current.value?.isActive == true)
            assertEquals(idB, h.taskEngine.current.value?.id)
            assertNull("stale stop must not preserve a stale workflow cancel", h.runner.current.value)

            // B is intentionally not targeted by A's stale stop; let it finish normally.
            releaseAction.countDown()
            submitB.join(5_000)
            assertSuccessTerminal(awaitTaskTerminal(h, idB))

            // B's own stop PendingIntent cancels only the exact new pending instance C.
            val cEntered = CountDownLatch(1)
            val releaseC = CountDownLatch(1)
            h.taskEngine.beforeStartCommitHook = {
                if (Thread.currentThread().name == "submit-r11-control-C") {
                    cEntered.countDown()
                    if (!releaseC.await(5, TimeUnit.SECONDS)) error("C hook release timeout")
                }
            }
            val submitC = Thread({
                h.taskEngine.submit("普通任务C", TaskSource.APP)
            }, "submit-r11-control-C").apply { isDaemon = true; start() }
            assertTrue("C must pause before final commit", cEntered.await(3, TimeUnit.SECONDS))
            val idC = h.taskEngine.statusFor(null)?.taskId ?: error("C pending id missing")
            val pendingC = NotificationHelper.taskStopIntent(context, idC)
            val intentC = Shadows.shadowOf(pendingC).savedIntent
            assertEquals(idC, intentC.getStringExtra(TaskForegroundService.EXTRA_OWNER))
            ControlReceiver().handleTaskStopAction(intentC, h.taskEngine, h.runner)
            releaseC.countDown()
            submitC.join(5_000)
            waitUntil(5_000L) { h.db.getTask(idC)?.status?.isTerminal == true }
            val savedC = h.db.getTask(idC)!!
            assertEquals(TaskStatus.CANCELLED, savedC.status)
            assertEquals("notification_stop", savedC.cancelReason)
            assertTrue("cancelled C must never dispatch actions", h.service.actions == listOf("key:back"))
        } finally {
            h.taskEngine.beforeStartCommitHook = null
            h.service.actionHook = null
            releaseAction.countDown()
            submitB.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // H7-03: Live frozen elapsedRealtime deadline, reconnect, confirmation repair deadline
    // ------------------------------------------------------------------

    @Test
    fun h703StartedLiveSessionFreezesDeadlineAcrossReconnectAndExpiresContext() {
        val elapsed = AtomicLong(50_000L)
        val nano = AtomicLong(5_000L)
        val h = harness(ScriptedProvider(listOf({ finishDecision() })), elapsedClock = { elapsed.get() })
        val sessions = CopyOnWriteArrayList<FakeRealtimeSession>()
        val manager = realtimeManagerForTest(h, elapsed, nano, sessions)
        try {
            assertTrue("started Live session must start", manager.start())
            val frozen = 50_000L + 10 * 60 * 1000L
            assertEquals("deadline frozen at session start", frozen, manager.liveToolDeadlineElapsedMs())
            val info1 = manager.currentSessionInfoForTest() ?: error("started session info missing")
            manager.onForegroundServiceReady(info1.first)
            val snap = liveSnapshotWithButton()
            val batch1 = LiveCallCoordinator.QueuedBatch(
                sessionGeneration = info1.second,
                connectionGeneration = info1.third,
                sessionId = info1.first,
                calls = emptyList(),
                snapshot = snap,
            )
            val before = manager.currentToolContextForTest(batch1, "ctx_before")
            assertEquals("context carries frozen absolute deadline", frozen, before.deadlineElapsedMs)
            assertFalse("context usable before deadline", before.isCancelled())

            // Simulate deep-sleep/elapsed drift + reconnect: the deadline must stay the original
            // frozen elapsedRealtime absolute value, never re-derived from clock/nanoTime.
            elapsed.set(150_000L)
            assertEquals("drift must not move frozen deadline", frozen, manager.liveToolDeadlineElapsedMs())
            val firstSession = sessions.single()
            firstSession.listener.onStateChanged(RealtimeConnectionState.CLOSED)
            waitUntil(5_000L) { sessions.size >= 2 && manager.currentSessionInfoForTest() != null }
            assertEquals("reconnect must share original deadline", frozen, manager.liveToolDeadlineElapsedMs())
            val info2 = manager.currentSessionInfoForTest()!!
            val batch2 = LiveCallCoordinator.QueuedBatch(
                sessionGeneration = info2.second,
                connectionGeneration = info2.third,
                sessionId = info2.first,
                calls = emptyList(),
                snapshot = snap,
            )
            elapsed.set(frozen)
            val expired = manager.currentToolContextForTest(batch2, "ctx_after")
            assertEquals(frozen, expired.deadlineElapsedMs)
            assertTrue("context must cancel at frozen deadline", expired.isCancelled())
        } finally {
            runCatching { manager.stopByUser() }
        }
    }

    @Test
    fun h703LiveConfirmationNearDeadlineCannotApproveRestoreOrDispatch() {
        val elapsed = AtomicLong(50_000L)
        val nano = AtomicLong(6_000L)
        val h = harness(ScriptedProvider(listOf({ finishDecision() })), elapsedClock = { elapsed.get() })
        val sessions = CopyOnWriteArrayList<FakeRealtimeSession>()
        val manager = realtimeManagerForTest(h, elapsed, nano, sessions)
        val info = try {
            assertTrue("started Live session must start", manager.start())
            val started = manager.currentSessionInfoForTest() ?: error("started session info missing")
            manager.onForegroundServiceReady(started.first)
            val frozen = 50_000L + 10 * 60 * 1000L
            elapsed.set(frozen - 100L) // ~100ms left on the frozen session/tool deadline.
            val call = RealtimeToolCall(
                id = "c_confirm_near_deadline",
                name = "tap",
                arguments = buildJsonObject {
                    put("snapshotId", "A1")
                    put("elementId", 1)
                },
            )
            val batch = LiveCallCoordinator.QueuedBatch(
                sessionGeneration = started.second,
                connectionGeneration = started.third,
                sessionId = started.first,
                calls = listOf(call),
                snapshot = liveSnapshotWithButton("发送"),
            )
            val context = manager.currentToolContextForTest(batch, call.id)
            assertEquals(frozen, context.deadlineElapsedMs)
            assertFalse("100ms before deadline must still be usable", context.isCancelled())

            val pendingRef = AtomicReference<dev.droidcue.app.task.ConfirmationRequest?>()
            val approvedRef = AtomicReference<Boolean?>()
            val approver = Thread({
                waitUntil(3_000L) { h.confirmation.pending.value != null }
                val pending = h.confirmation.pending.value!!
                pendingRef.set(pending)
                // Approval callback arrives after the frozen absolute deadline.
                elapsed.set(frozen)
                approvedRef.set(
                    h.confirmation.approve(
                        instanceId = pending.instanceId,
                        requestId = call.id,
                        sessionId = started.first,
                    )
                )
            }, "live-near-deadline-approver").apply { isDaemon = true; start() }
            val outcome = runBlocking { manager.handleLiveToolForTest(call, context) }
            approver.join(3_000)
            val pending = pendingRef.get() ?: error("confirmation request not installed")
            assertEquals("confirmation must carry the frozen deadline", frozen, pending.deadlineAtMs)
            assertEquals("confirmation wait clipped to remaining 100ms", 100L, pending.timeoutMs)
            assertFalse("approval after deadline must be rejected", approvedRef.get() == true)
            assertFalse("expired confirmation must not succeed: $outcome", outcome.ok)
            assertFalse("expired confirmation must not dispatch", outcome.actionDispatched)
            assertTrue("no device action may run: ${h.service.actions}", h.service.actions.isEmpty())
            assertTrue(
                "no foreground restore may run after deadline: ${h.service.restoreCalls}",
                h.service.restoreCalls.isEmpty(),
            )
        } finally {
            runCatching { manager.stopByUser() }
        }
        assertNotNull(info)
    }

    @Test
    fun h703LiveBridgeConfirmationCallbackAfterDeadlineNeverDispatches() {
        var now = 1_000L
        val deadline = 1_100L
        var executed = 0
        var seen: dev.droidcue.app.task.ConfirmationRequest? = null
        val settings = AppSettings(
            confirmSend = true,
            confirmSecurity = true,
            confirmChange = true,
            confirmDelete = true,
            confirmMoney = true,
        )
        val executor = object : LiveActionExecutor {
            override suspend fun execute(
                call: RealtimeToolCall,
                context: LiveToolContext,
                approvedByUser: Boolean,
            ): LiveExecutionResult {
                executed++
                return LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "已执行")
            }
        }
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { request, context ->
                seen = request
                now = deadline // confirmation callback lands at/after the absolute deadline
                assertTrue("context deadline predicate must be expired", context.isCancelled())
                ConfirmationChoice.APPROVED
            },
            executor = executor,
            elapsedRealtimeClock = { now },
        )
        val snap = liveSnapshotWithButton("发送")
        val context = LiveToolContext(
            settings = settings,
            snapshot = snap,
            deadlineElapsedMs = deadline,
            isCancelled = { now >= deadline },
        )
        val out = runBlocking {
            bridge.handle(
                RealtimeToolCall(
                    id = "c_bridge_confirm_late",
                    name = "tap",
                    arguments = buildJsonObject {
                        put("snapshotId", snap.snapshotId)
                        put("elementId", 1)
                    },
                ),
                context,
            )
        }
        assertEquals(0, executed)
        assertFalse("late confirmation must not dispatch", out.ok)
        assertFalse(out.actionDispatched)
        val request = seen ?: error("confirmation request was not built")
        assertEquals("confirmation request must carry frozen deadline", deadline, request.deadlineAtMs)
        assertEquals("confirmation timeout must be clipped to remaining budget", 100L, request.timeoutMs)
    }

    // ------------------------------------------------------------------
    // H7-04: success acceptance unified across finish/readback/live quick exits
    // ------------------------------------------------------------------

    @Test
    fun h704VisualFinishCrossingDeadlineIsNeverAccepted() {
        val clock = AtomicLong(1_000_000L)
        val provider = ScriptedProvider(
            listOf({
                clock.addAndGet(1_000_000L) // finish decision returns after the absolute deadline
                finishDecision("完成")
            })
        )
        val h = harness(provider, elapsedClock = { clock.get() }, pause = {})
        val submitted = h.taskEngine.submit("你好", TaskSource.APP)
        assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        waitUntil(8_000L) { h.db.getTask(id)?.status?.isTerminal == true }
        val saved = h.db.getTask(id)!!
        assertEquals("late finish must fail", TaskStatus.FAILED, saved.status)
        assertEquals("timeout", saved.errorCode)
        assertTrue("late finish summary must be timeout/limit stopped: ${saved.resultSummary}",
            saved.resultSummary.orEmpty().contains("超时") ||
                saved.resultSummary.orEmpty().contains("上限") ||
                saved.resultSummary.orEmpty().contains("超过"))
        assertFalse("late finish summary must not carry success text",
            saved.resultSummary.orEmpty().contains("完成"))
    }

    @Test
    fun h704ExternalFinishCrossingDeadlineIsNotAccepted() {
        val base = 2_000_000L
        val reads = AtomicInteger(0)
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = {
                if (reads.incrementAndGet() == 1) base else base + 500L
            },
            pause = {},
        )
        val outcome = runBlocking {
            h.agent.executeExternalTool(
                call = ModelToolCall(
                    "c_finish_late", "finish",
                    buildJsonObject { put("summary", "完成") },
                ),
                settings = h.settings.state.value,
                deadlineElapsedMs = base + 100L,
            )
        }
        assertFalse("late external finish must not succeed: $outcome", outcome.ok)
        assertEquals("timeout", outcome.status)
        assertTrue("message must explain completion was not accepted: ${outcome.message}",
            outcome.message.contains("未接受完成结果") || outcome.message.contains("任务剩余时间不足"))
    }

    @Test
    fun h704ExternalReadbackCaptureErrorBeforeDeadlineIsUncertainNeverSuccess() {
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = { 3_000_000L },
            pause = {},
        )
        h.service.current = defaultSnapshot()
        h.service.captureOverride = {
            if (h.service.captureCount.get() >= 2) CaptureResult.Error("readback failed")
            else CaptureResult.Ok(h.service.current)
        }
        val outcome = runBlocking {
            h.agent.executeExternalTool(
                call = ModelToolCall(
                    "c_back_readback_err", "press_key",
                    buildJsonObject { put("snapshotId", "s1"); put("key", "back") },
                ),
                settings = h.settings.state.value,
                expectedSnapshotId = "s1",
                deadlineElapsedMs = 3_100_000L, // still in time: readback Error is not a timeout
            )
        }
        assertFalse("readback failure after dispatch must not return ok=true: $outcome", outcome.ok)
        assertFalse("status must not be ok: ${outcome.status}", outcome.status == "ok")
        assertTrue("real dispatch fact must stay", outcome.actionDispatched)
        assertTrue("readback failure must be uncertain", outcome.actionOutcomeUnknown)
        assertTrue("must ask for human verification: ${outcome.message}",
            outcome.message.contains("人工核实") || outcome.message.contains("未核实"))
        val live = toLiveExecutionResult(outcome, null, false)
        assertTrue("Live result must not be simultaneous success+unknown",
            !(live.ok && live.actionOutcomeUnknown))
        assertFalse("Live result must not be ok=true: $live", live.ok)
        assertTrue(live.actionDispatched)
        assertTrue(live.actionOutcomeUnknown)
    }

    @Test
    fun h704LiveBridgeRejectsSuccessWithUnknownOrLateSuccessAndExpiredFinish() {
        var now = 0L
        val settingsNoConfirm = AppSettings(
            confirmSend = false,
            confirmSecurity = false,
            confirmChange = false,
            confirmDelete = false,
            confirmMoney = false,
        )
        val snap = liveSnapshotWithButton("按钮")
        val call = RealtimeToolCall(
            id = "c_live_accept",
            name = "tap",
            arguments = buildJsonObject {
                put("snapshotId", snap.snapshotId)
                put("elementId", 1)
            },
        )
        // 1) executor returns ok=true + actionOutcomeUnknown=true + nonRetryable contradiction.
        var contradictoryExecuted = 0
        val unknownExecutor = object : LiveActionExecutor {
            override suspend fun execute(
                call: RealtimeToolCall,
                context: LiveToolContext,
                approvedByUser: Boolean,
            ): LiveExecutionResult {
                contradictoryExecuted++
                return LiveExecutionResult(
                    ok = true,
                    status = LiveToolOutcome.STATUS_OK,
                    message = "已点击",
                    actionDispatched = true,
                    actionOutcomeUnknown = true,
                )
            }
        }
        val unknownBridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = unknownExecutor,
            elapsedRealtimeClock = { now },
        )
        val unknownCtx = LiveToolContext(settings = settingsNoConfirm, snapshot = snap, deadlineElapsedMs = null)
        val unknownOut = runBlocking { unknownBridge.handle(call, unknownCtx) }
        assertEquals(1, contradictoryExecuted)
        assertFalse("success+unknown must be rejected", unknownOut.ok)
        assertFalse("status must not stay ok", unknownOut.status == LiveToolOutcome.STATUS_OK)
        assertTrue("unknown dispatch must be non-retryable", unknownOut.nonRetryable)
        assertTrue("real dispatch fact must survive", unknownOut.actionDispatched)
        assertTrue("must ask human verification", unknownOut.message.contains("人工核实") || unknownOut.message.contains("未核实"))

        // 2) executor success arrives after the absolute deadline -> timeout, never success.
        val deadline = 1_000L
        var lateExecuted = 0
        val lateExecutor = object : LiveActionExecutor {
            override suspend fun execute(
                call: RealtimeToolCall,
                context: LiveToolContext,
                approvedByUser: Boolean,
            ): LiveExecutionResult {
                lateExecuted++
                now = deadline
                return LiveExecutionResult(
                    ok = true,
                    status = LiveToolOutcome.STATUS_OK,
                    message = "已点击",
                    actionDispatched = true,
                )
            }
        }
        now = 0L
        val lateBridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = lateExecutor,
            elapsedRealtimeClock = { now },
        )
        val lateCtx = LiveToolContext(
            settings = settingsNoConfirm,
            snapshot = snap,
            deadlineElapsedMs = deadline,
            isCancelled = { now >= deadline },
        )
        val lateOut = runBlocking { lateBridge.handle(call, lateCtx) }
        assertEquals(1, lateExecuted)
        assertFalse("late success must not be accepted", lateOut.ok)
        assertEquals(LiveToolOutcome.STATUS_TIMEOUT, lateOut.status)
        assertTrue("late dispatched must stay non-retryable", lateOut.nonRetryable)
        assertTrue("late success must ask human verification", lateOut.message.contains("人工核实") || lateOut.message.contains("未核实"))
        assertNull("late success must not echo stale screen", lateOut.screenSummary)

        // 3) Live finish bypassing AgentEngine is still rejected after the absolute deadline.
        var finishExecuted = 0
        val finishExecutor = object : LiveActionExecutor {
            override suspend fun execute(
                call: RealtimeToolCall,
                context: LiveToolContext,
                approvedByUser: Boolean,
            ): LiveExecutionResult {
                finishExecuted++
                return LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "不应执行")
            }
        }
        now = deadline
        val finishBridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = finishExecutor,
            elapsedRealtimeClock = { now },
        )
        val finishOut = runBlocking {
            finishBridge.handle(
                RealtimeToolCall(
                    id = "c_live_finish_late",
                    name = "finish",
                    arguments = buildJsonObject { put("summary", "完成") },
                ),
                LiveToolContext(settings = settingsNoConfirm, snapshot = snap, deadlineElapsedMs = deadline),
            )
        }
        assertEquals(0, finishExecuted)
        assertFalse("expired Live finish must not succeed", finishOut.ok)
        assertEquals(LiveToolOutcome.STATUS_TIMEOUT, finishOut.status)
    }

    // ------------------------------------------------------------------
    // H8-01: cancel during Busy exit-before-rollback shared terminal decision
    // ------------------------------------------------------------------

    @Test
    fun h801CancelDuringBusyExitBeforeRollbackWinsAndNeverRequeues() {
        val bDecideEntered = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val provider = ScriptedProvider(
            listOf({
                bDecideEntered.countDown()
                if (!releaseB.await(5, TimeUnit.SECONDS)) error("B decide release timeout")
                finishDecision("B完成")
            })
        )
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h801", name = "忙时取消流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val aGateEntered = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        h.runner.beforeGateCheckHook = {
            if (Thread.currentThread().name == "submit-h801-a") {
                aGateEntered.countDown()
                if (!releaseA.await(5, TimeUnit.SECONDS)) error("A gate hook release timeout")
            }
        }
        val aResult = AtomicReference<McpSubmitResult?>()
        val aThread = Thread({
            aResult.set(
                h.taskEngine.submitMcp("执行 ${wf.name}", queueIfBusy = true, preferredTaskId = "t_h801_a")
            )
        }, "submit-h801-a").apply { isDaemon = true; start() }
        var bThread: Thread? = null
        try {
            assertTrue("A must pause before gate check after admission", aGateEntered.await(3, TimeUnit.SECONDS))
            val before = h.taskEngine.statusFor("t_h801_a")
            assertNotNull("pending A must be visible", before)
            assertEquals("t_h801_a", before!!.taskId)

            bThread = Thread({ h.taskEngine.submit("任务B", TaskSource.APP) }, "submit-h801-b")
                .apply { isDaemon = true; start() }
            assertTrue("B must enter decide", bDecideEntered.await(3, TimeUnit.SECONDS))
            val idB = h.taskEngine.current.value?.id ?: error("B missing")
            assertTrue(h.gate.isHeld())

            val exitPaused = CountDownLatch(1)
            val releaseExit = CountDownLatch(1)
            h.taskEngine.beforeAbandonStartRollbackHook = {
                if (Thread.currentThread().name == "submit-h801-a") {
                    exitPaused.countDown()
                    if (!releaseExit.await(5, TimeUnit.SECONDS)) error("exit hook release timeout")
                }
            }
            releaseA.countDown()
            assertTrue("A must pause in Busy exit before rollback", exitPaused.await(3, TimeUnit.SECONDS))
            assertEquals("B must stay active while A exits", idB, h.taskEngine.current.value?.id)
            // Cancel A through the real stop_task receipt while it is exiting; the pending ticket
            // is still visible so cancellation must win over the stale Busy decision.
            val receipt = h.mcpServer.stopTaskForTest("t_h801_a")
            assertTrue("receipt=$receipt", receipt.contains("\"cancel_accepted\":true"))
            assertTrue("receipt=$receipt", receipt.contains("\"status\":\"cancelled\""))
            assertTrue("receipt=$receipt", receipt.contains("\"terminal\":true"))
            assertTrue("receipt=$receipt", receipt.contains("\"task_id\":\"t_h801_a\""))

            releaseExit.countDown()
            aThread.join(5_000)
            val result = aResult.get()
            assertTrue("A must return explicit cancelled, got=$result", result is McpSubmitResult.Cancelled)
            assertEquals("t_h801_a", (result as McpSubmitResult.Cancelled).taskId)
            val cancelledStatus = h.taskEngine.statusFor("t_h801_a")
            assertEquals("cancelled", cancelledStatus?.status)
            assertTrue(cancelledStatus?.terminal == true)
            val rows = h.db.listTasks().filter { it.instruction == "执行 ${wf.name}" }
            assertEquals("exactly one CANCELLED row must remain", 1, rows.size)
            assertEquals(TaskStatus.CANCELLED, rows.single().status)
            assertEquals("mcp_stop", rows.single().cancelReason)
            assertNotNull("external alias must survive cancellation", h.aliasStore.resolveInternalId("t_h801_a"))

            releaseB.countDown()
            bThread?.join(5_000)
            assertSuccessTerminal(awaitTaskTerminal(h, idB))
            h.taskEngine.requestMcpQueueDrain()
            Thread.sleep(150)
            assertEquals("only B may call the model", 1, provider.decideCalls.get())
            assertTrue("cancelled automation must never dispatch", h.service.actions.isEmpty())
            assertEquals("cancelled A must stay terminal", "cancelled", h.taskEngine.statusFor("t_h801_a")?.status)
        } finally {
            h.runner.beforeGateCheckHook = null
            h.taskEngine.beforeAbandonStartRollbackHook = null
            releaseA.countDown()
            releaseB.countDown()
            aThread.join(2_000)
            bThread?.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // H8-01 residual: rollback failures keep visible tickets and compensate
    // ------------------------------------------------------------------

    @Test
    fun h801rAdmissionBindFailureWithRollbackFailureKeepsTicketAndCompensates() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_delete_r11 BEFORE DELETE ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'task delete failed'); END"
        )
        try {
            val result = h.taskEngine.submitMcp(
                "任务准入失败", queueIfBusy = false, idempotencyKey = "K_h801r_missing",
            )
            assertTrue("rollback failure must return explicit persistence unavailable: $result",
                result is McpSubmitResult.PersistenceUnavailable)
            val unavailable = result as McpSubmitResult.PersistenceUnavailable
            val taskId = unavailable.taskId ?: error("pending ticket id missing")
            assertTrue("message must name rollback failure: ${unavailable.message}",
                unavailable.message.contains("回滚") || unavailable.message.contains("未完成"))
            val pendingStatus = h.taskEngine.statusFor(taskId)
            assertNotNull("pending ticket must stay visible", pendingStatus)
            assertEquals("failed", pendingStatus?.status)
            assertEquals("persistence_unavailable", pendingStatus?.errorCode)
            assertEquals("failed task row stays until compensation",
                TaskStatus.RUNNING, h.db.getTask(taskId)?.status)
            assertEquals(0, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())

            h.db.writableDatabase.execSQL("DROP TRIGGER fail_task_delete_r11")
            assertNull("later operation must compensate and clear the failed ticket",
                h.taskEngine.statusFor(taskId))
            assertNull("task row must be deleted by compensation", h.db.getTask(taskId))
            assertTrue("no task rows left: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
            assertTrue(h.db.listAudit().isEmpty())
        } finally {
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_delete_r11") }
        }
    }

    @Test
    fun h801rCompensationFailureStaysFailClosedAcrossSqliteRestart() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_delete_r11 BEFORE DELETE ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'task delete failed'); END"
        )
        val result = h.taskEngine.submitMcp(
            "重启补偿任务", queueIfBusy = false, idempotencyKey = "K_h801r_restart",
        )
        assertTrue("expected persistence unavailable: $result",
            result is McpSubmitResult.PersistenceUnavailable)
        val taskId = (result as McpSubmitResult.PersistenceUnavailable).taskId
            ?: error("pending ticket id missing")
        assertEquals("persistence_unavailable", h.taskEngine.statusFor(taskId)?.errorCode)
        assertEquals(TaskStatus.RUNNING, h.db.getTask(taskId)?.status)

        // Close/reopen SQLite and rebuild TaskEngine: M10-02 restores the durable compensation
        // intent and keeps the ticket fail-closed while the delete trigger is still active.
        h.db.close()
        val db2 = AppDatabase(app())
        val provider2 = ScriptedProvider(listOf({ finishDecision("重启不应执行") }))
        val h2 = harness(provider2, database = db2)
        try {
            val recovered = h2.taskEngine.statusFor(taskId)
            assertNotNull("restored compensation ticket must stay queryable", recovered)
            assertEquals("failed", recovered?.status)
            assertEquals("persistence_unavailable", recovered?.errorCode)
            assertTrue("compensation_pending must survive restart", recovered?.compensationPending == true)
            assertFalse("temporary compensation ticket is not terminal", recovered?.terminal == true)
            assertEquals("startup recovery still terminalizes the orphan row",
                TaskStatus.FAILED, db2.getTask(taskId)?.status)
            assertEquals("interrupted", db2.getTask(taskId)?.errorCode)
            assertEquals(0, provider2.decideCalls.get())
            assertTrue(h2.service.actions.isEmpty())
            db2.writableDatabase.execSQL("DROP TRIGGER fail_task_delete_r11")
            assertNull("restored compensation must delete the task and clear the ticket",
                h2.taskEngine.statusFor(taskId))
            assertNull("task row cleaned by restart compensation", db2.getTask(taskId))
            assertTrue(db2.loadTaskCompensations().isEmpty())
        } finally {
            runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_delete_r11") }
            db2.close()
        }
    }

    @Test
    fun h801rBusyExitAliasDeleteFailureKeepsTicketAndCompensates() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h801r_alias", name = "回滚别名流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_alias_delete_r11 BEFORE DELETE ON mcp_task_aliases " +
                "BEGIN SELECT RAISE(ABORT, 'alias delete failed'); END"
        )
        h.runner.beforeGateCheckHook = { h.gate.tryAcquire("blocker") }
        try {
            val result = h.taskEngine.submitMcp(
                "执行 ${wf.name}", queueIfBusy = false, preferredTaskId = "t_h801r_alias",
            )
            assertTrue("alias rollback failure must return persistence unavailable: $result",
                result is McpSubmitResult.PersistenceUnavailable)
            val unavailable = result as McpSubmitResult.PersistenceUnavailable
            assertEquals("t_h801r_alias", unavailable.taskId)
            val pendingStatus = h.taskEngine.statusFor("t_h801r_alias")
            assertNotNull("pending alias ticket must stay visible", pendingStatus)
            assertEquals("failed", pendingStatus?.status)
            assertEquals("persistence_unavailable", pendingStatus?.errorCode)
            assertTrue("task row rolled back before alias failure", h.db.listTasks().isEmpty())
            assertNotNull("alias row must remain until compensation",
                h.db.getMcpTaskInternalId("t_h801r_alias"))
            assertEquals(0, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())

            h.db.writableDatabase.execSQL("DROP TRIGGER fail_alias_delete_r11")
            assertNull("later operation must clean alias and failed ticket",
                h.taskEngine.statusFor("t_h801r_alias"))
            assertNull("alias row must be deleted by compensation",
                h.db.getMcpTaskInternalId("t_h801r_alias"))
            assertTrue(h.db.listTasks().isEmpty())
            assertNull(h.aliasStore.resolveInternalId("t_h801r_alias"))
        } finally {
            h.runner.beforeGateCheckHook = null
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_alias_delete_r11") }
            runCatching { h.gate.release("blocker") }
        }
    }

    @Test
    fun h801rBusyExitIdempotencyClearFailureKeepsTicketAndCompensates() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h801r_idem", name = "回滚幂等流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val key = "K_h801r_idem"
        h.runner.beforeGateCheckHook = {
            h.gate.tryAcquire("blocker")
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_idem_clear_r11 BEFORE INSERT ON mcp_idempotency " +
                    "WHEN NEW.internal_id IS NULL BEGIN SELECT RAISE(ABORT, 'idem clear failed'); END"
            )
        }
        try {
            val receipt = h.mcpServer.runTaskForTest(
                buildJsonObject {
                    put("instruction", "执行 ${wf.name}")
                    put("idempotency_key", key)
                    put("on_busy", "reject")
                },
                "client-h801r-idem",
            )
            val body = mcpPayload(receipt)
            val externalId = body["task_id"]?.jsonPrimitive?.contentOrNull
                ?: error("missing task_id in $receipt")
            assertEquals("failed", body["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("persistence_unavailable",
                body["result"]?.jsonObject?.get("error_code")?.jsonPrimitive?.contentOrNull)
            assertEquals("true",
                body["result"]?.jsonObject?.get("compensation_pending")?.jsonPrimitive?.contentOrNull)
            val pendingStatus = h.taskEngine.statusFor(externalId)
            assertNotNull("failed ticket must stay visible", pendingStatus)
            assertEquals("failed", pendingStatus?.status)
            assertEquals("persistence_unavailable", pendingStatus?.errorCode)
            assertNotNull("idempotency internal binding must remain until compensation",
                h.db.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            assertTrue("task row rolled back: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
            assertNull("alias row rolled back", h.db.getMcpTaskInternalId(externalId))
            assertEquals(0, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())

            h.db.writableDatabase.execSQL("DROP TRIGGER fail_idem_clear_r11")
            assertNull("compensation removes the failed ticket", h.taskEngine.statusFor(externalId))
            assertNull("idempotency internal binding must be cleared",
                h.db.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            assertEquals("occupancy remains fail-closed",
                1, h.db.loadMcpIdempotencyRecords().count { it.key == key })
            val retry = h.mcpServer.runTaskForTest(
                buildJsonObject {
                    put("instruction", "执行 ${wf.name}")
                    put("idempotency_key", key)
                    put("on_busy", "reject")
                },
                "client-h801r-idem",
            )
            assertTrue("retry must not re-execute after unavailable admission: $retry",
                retry.contains("idempotency_state_unavailable") ||
                    retry.contains("persistence_unavailable"))
            assertEquals(0, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())
        } finally {
            h.runner.beforeGateCheckHook = null
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_idem_clear_r11") }
            runCatching { h.gate.release("blocker") }
        }
    }

    @Test
    fun h801rCancelExitCleanupFailureKeepsFailedTicketThenFinalizesCancelled() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h801r_cancel", name = "取消清理流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val key = "K_h801r_cancel"
        val atBind = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        h.taskEngine.beforeIdempotencyBindHook = {
            if (Thread.currentThread().name == "submit-h801r-cancel") {
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_idem_clear_r11 BEFORE INSERT ON mcp_idempotency " +
                        "WHEN NEW.internal_id IS NULL BEGIN SELECT RAISE(ABORT, 'idem clear failed'); END"
                )
                atBind.countDown()
                if (!releaseBind.await(5, TimeUnit.SECONDS)) error("bind pause release timeout")
            }
        }
        val receiptRef = AtomicReference<String?>()
        val worker = Thread({
            receiptRef.set(
                h.mcpServer.runTaskForTest(
                    buildJsonObject {
                        put("instruction", "执行 ${wf.name}")
                        put("idempotency_key", key)
                        put("on_busy", "reject")
                    },
                    "client-h801r-cancel",
                )
            )
        }, "submit-h801r-cancel").apply { isDaemon = true; start() }
        try {
            assertTrue("admission must pause before idempotency binding", atBind.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
            val rowId = h.db.getMcpTaskInternalId(externalId) ?: error("alias row missing")
            assertTrue("cancel must be accepted while pending", h.taskEngine.cancelTaskById(externalId, "mcp_stop"))
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(rowId)?.status)

            releaseBind.countDown()
            worker.join(5_000)
            val receipt = receiptRef.get().orEmpty()
            val body = mcpPayload(receipt)
            assertEquals("failed", body["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("persistence_unavailable",
                body["result"]?.jsonObject?.get("error_code")?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, body["task_id"]?.jsonPrimitive?.contentOrNull)
            val failedTicket = h.taskEngine.statusFor(externalId)
            assertNotNull("failed ticket must remain visible", failedTicket)
            assertEquals("failed", failedTicket?.status)
            assertEquals("persistence_unavailable", failedTicket?.errorCode)
            assertFalse("rollback failure must not masquerade as cancelled receipt",
                receipt.contains("\"status\":\"cancelled\""))
            assertNotNull("cancelled row stays", h.db.getTask(rowId))
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(rowId)?.status)
            assertNotNull("alias stays until compensation", h.db.getMcpTaskInternalId(externalId))
            assertEquals(0, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())

            h.db.writableDatabase.execSQL("DROP TRIGGER fail_idem_clear_r11")
            waitUntil(5_000L) { h.taskEngine.statusFor(externalId)?.status == "cancelled" }
            assertNull("idempotency internal binding must be cleared by compensation",
                h.db.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            val finalStatus = h.taskEngine.statusFor(externalId)
            assertEquals("cancelled", finalStatus?.status)
            assertEquals("mcp_stop", finalStatus?.cancelReason)
            assertTrue(finalStatus?.terminal == true)
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(rowId)?.status)
            assertEquals(0, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())
        } finally {
            h.taskEngine.beforeIdempotencyBindHook = null
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_idem_clear_r11") }
            releaseBind.countDown()
            worker.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // H8-02: cancelled pre-start keeps idempotency occupancy + external id
    // ------------------------------------------------------------------

    @Test
    fun h802CancelledPreStartKeepsIdempotencyOccupancyAcrossWaiterRetryRestart() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h802", name = "幂等取消流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val atBind = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        h.taskEngine.beforeIdempotencyBindHook = {
            if (Thread.currentThread().name == "submit-h802-a") {
                atBind.countDown()
                if (!releaseBind.await(5, TimeUnit.SECONDS)) error("bind hook release timeout")
            }
        }
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", "K_h802")
            put("on_busy", "reject")
        }
        val firstReceipt = AtomicReference<String?>()
        val first = Thread({
            firstReceipt.set(h.mcpServer.runTaskForTest(args, "client-h802"))
        }, "submit-h802-a").apply { isDaemon = true; start() }
        var second: Thread? = null
        try {
            assertTrue("A must pause after admission persistence before idempotency bind", atBind.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == "K_h802" }.taskId
            assertTrue(externalId.isNotBlank())
            val waiterReceipt = AtomicReference<String?>()
            second = Thread({
                waiterReceipt.set(h.mcpServer.runTaskForTest(args, "client-h802"))
            }, "wait-h802-b").apply { isDaemon = true; start() }
            Thread.sleep(150)
            assertTrue("same-key waiter must block on the in-flight occupancy", second.isAlive)

            val stopReceipt = h.mcpServer.stopTaskForTest(externalId)
            assertTrue("stop=$stopReceipt", stopReceipt.contains("\"cancel_accepted\":true"))
            assertTrue("stop=$stopReceipt", stopReceipt.contains("\"status\":\"cancelled\""))
            assertTrue("stop=$stopReceipt", stopReceipt.contains("\"task_id\":\"$externalId\""))

            releaseBind.countDown()
            first.join(5_000)
            second.join(5_000)
            assertFalse(first.isAlive)
            assertFalse(second.isAlive)
            val firstText = firstReceipt.get().orEmpty()
            assertTrue("first receipt must carry external id and cancelled: $firstText",
                firstText.contains("\"task_id\":\"$externalId\"") && firstText.contains("\"status\":\"cancelled\""))
            val waiterText = waiterReceipt.get().orEmpty()
            assertTrue("waiter must observe same cancelled terminal: $waiterText",
                waiterText.contains("\"task_id\":\"$externalId\"") && waiterText.contains("\"status\":\"cancelled\""))
            assertEquals("no execution for A or waiter", 0, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())
            assertEquals("occupancy kept after cancel", 1, h.db.loadMcpIdempotencyRecords().count { it.key == "K_h802" })

            val retryReceipt = h.mcpServer.runTaskForTest(args, "client-h802")
            assertTrue("retry must reuse cancelled terminal: $retryReceipt",
                retryReceipt.contains("\"task_id\":\"$externalId\"") && retryReceipt.contains("\"status\":\"cancelled\""))
            assertEquals("retry must not execute", 0, provider.decideCalls.get())

            // Restart: close/reopen SQLite and rebuild engine/store/server.
            h.db.close()
            val db2 = AppDatabase(app())
            val provider2 = ScriptedProvider(listOf({ finishDecision("重启不应执行") }))
            val h2 = harness(provider2, database = db2)
            val restarted = h2.mcpServer.runTaskForTest(args, "client-h802")
            assertTrue("restart must reuse cancelled terminal: $restarted",
                restarted.contains("\"task_id\":\"$externalId\"") && restarted.contains("\"status\":\"cancelled\""))
            assertEquals("restart must not execute", 0, provider2.decideCalls.get())
            val rec2 = db2.loadMcpIdempotencyRecords().single { it.key == "K_h802" }
            assertEquals("external id must stay stable across restart", externalId, rec2.taskId)
            val rowId = rec2.internalId ?: h2.aliasStore.resolveInternalId(externalId)
                ?: error("cancelled external alias must survive restart")
            assertNotNull("idempotency internal binding may be cleared after cancel", rowId)
            assertEquals(TaskStatus.CANCELLED, db2.getTask(rowId)?.status)
            db2.close()
        } finally {
            h.taskEngine.beforeIdempotencyBindHook = null
            releaseBind.countDown()
            first.join(2_000)
            second?.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // H8-03: clear generation covers admission persist and late terminal saves
    // ------------------------------------------------------------------

    @Test
    fun h803aClearBetweenPendingAndAdmissionPersistWritesNothing() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        assertTrue(h.gate.tryAcquire("blocker"))
        val queued = h.taskEngine.submitMcp("队列任务D", queueIfBusy = true, preferredTaskId = "t_h803a")
        assertTrue("queued=$queued", queued is McpSubmitResult.Queued)
        h.gate.onReleased = null
        h.gate.release("blocker")

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val drainFinished = CountDownLatch(1)
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == "drain-h803a") {
                entered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("admission hook release timeout")
            }
        }
        h.taskEngine.afterDrainFinishedHook = { drainFinished.countDown() }
        val drainDone = CountDownLatch(1)
        val drain = Thread({
            try { h.taskEngine.requestMcpQueueDrain() } finally { drainDone.countDown() }
        }, "drain-h803a").apply { isDaemon = true; start() }
        try {
            assertTrue("queue head must pause after pending register before persist", entered.await(3, TimeUnit.SECONDS))
            assertNull("no row may exist before admission persist", h.db.getTask("t_h803a"))
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            release.countDown()
            assertTrue(drainDone.await(3, TimeUnit.SECONDS))
            drain.join(2_000)
            assertTrue(drainFinished.await(3, TimeUnit.SECONDS))
            Thread.sleep(100)
            assertEquals(0, provider.decideCalls.get())
            assertTrue("no task rows after clear: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
            assertTrue("no task steps after clear", h.db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM task_steps", null
            ).use { it.moveToFirst(); it.getInt(0) == 0 })
            assertTrue("no aliases after clear", h.aliasStore.resolveInternalId("t_h803a") == null)
            assertTrue("no idempotency rows after clear", h.db.loadMcpIdempotencyRecords().isEmpty())
            assertTrue("no audits after clear: ${h.db.listAudit()}", h.db.listAudit().isEmpty())
            assertNull(h.taskEngine.statusFor("t_h803a"))
            assertNull(h.taskEngine.statusFor(null))
            assertFalse(h.gate.isHeld())
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            h.taskEngine.afterDrainFinishedHook = null
            release.countDown()
            drain.join(2_000)
        }
    }

    @Test
    fun h803bClearDuringTerminalSaveWindowNeverReinsertsTaskOrSteps() {
        val provider = ScriptedProvider(listOf({ finishDecision("正常完成") }))
        val h = harness(provider)
        val atSave = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        h.taskEngine.beforeFinalizeSaveHook = {
            atSave.countDown()
            if (!releaseSave.await(5, TimeUnit.SECONDS)) error("finalize save hook release timeout")
        }
        val submittedRef = AtomicReference<SubmitResult?>()
        val submitThread = Thread({
            submittedRef.set(h.taskEngine.submit("普通任务B", TaskSource.APP))
        }, "submit-h803b").apply { isDaemon = true; start() }
        try {
            assertTrue("terminal publish->save window must pause", atSave.await(3, TimeUnit.SECONDS))
            assertNull("submit must still be paused before returning", submittedRef.get())
            val id = h.taskEngine.current.value?.id ?: error("terminal published state missing")
            assertEquals("terminal fact published in memory", TaskStatus.DONE_UNVERIFIED, h.taskEngine.current.value?.status)
            assertEquals("DB still has the initial RUNNING admission row", TaskStatus.RUNNING, h.db.getTask(id)?.status)

            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            assertTrue(h.db.listTasks().isEmpty())
            assertNull(h.taskEngine.current.value)
            // DB-side guard: conditional terminal save must never recreate a missing row.
            val stale = TaskRecord(
                id = id, source = TaskSource.APP.wire, instruction = "普通任务B",
                status = TaskStatus.DONE_UNVERIFIED, createdAt = 1L, startedAt = 1L, finishedAt = 2L,
                resultSummary = "stale", steps = listOf(TaskStepData(seq = 1, actionSummary = "stale")),
            )
            assertFalse("missing row must reject update-only save", h.db.saveTaskUnlessCancelled(stale))
            assertTrue(h.db.listTasks().isEmpty())

            releaseSave.countDown()
            submitThread.join(5_000)
            assertTrue("submit must return Started with stable id", submittedRef.get() is SubmitResult.Started)
            assertEquals(id, (submittedRef.get() as SubmitResult.Started).taskId)
            waitUntil(5_000L) { !h.gate.isHeld() }
            assertTrue("no task rows may be resurrected: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
            assertNull(h.db.getTask(id))
            assertTrue("no task_steps after clear", h.db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM task_steps", null
            ).use { it.moveToFirst(); it.getInt(0) == 0 })
            assertTrue("no audits after clear: ${h.db.listAudit()}", h.db.listAudit().isEmpty())
            assertNull(h.taskEngine.statusFor(id))
        } finally {
            h.taskEngine.beforeFinalizeSaveHook = null
            releaseSave.countDown()
            submitThread.join(2_000)
        }
    }

    @Test
    fun h803cClearDuringAutomationFinalizeWindowNeverReinsertsRow() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h803c", name = "清理自动化",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val atFinalize = CountDownLatch(1)
        val releaseFinalize = CountDownLatch(1)
        val runFinalized = CountDownLatch(1)
        h.taskEngine.beforeAutomationFinalizeRecordHook = {
            atFinalize.countDown()
            if (!releaseFinalize.await(5, TimeUnit.SECONDS)) error("automation finalize hook release timeout")
        }
        h.runner.onRunFinalized = {
            h.taskEngine.requestMcpQueueDrain()
            runFinalized.countDown()
        }
        try {
            val submitted = h.taskEngine.submit("执行 ${wf.name}", TaskSource.AUTOMATION)
            assertTrue(submitted is SubmitResult.Started)
            val id = (submitted as SubmitResult.Started).taskId
            assertTrue("automation finalize must pause in late record window", atFinalize.await(3, TimeUnit.SECONDS))
            assertTrue("automation action should have run before finalize", h.service.actions.contains("key:back"))

            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            releaseFinalize.countDown()
            assertTrue(runFinalized.await(3, TimeUnit.SECONDS))
            Thread.sleep(100)
            assertTrue("no task rows after clear: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
            assertNull(h.db.getTask(id))
            assertTrue("no task_steps after clear", h.db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM task_steps", null
            ).use { it.moveToFirst(); it.getInt(0) == 0 })
            assertTrue("no audits after clear: ${h.db.listAudit()}", h.db.listAudit().isEmpty())
            assertTrue("no runs after clear: ${h.db.listRuns()}", h.db.listRuns().isEmpty())
            assertTrue("no run_steps after clear", h.db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM run_steps", null
            ).use { it.moveToFirst(); it.getInt(0) == 0 })
            assertNull(h.taskEngine.statusFor(id))
        } finally {
            h.taskEngine.beforeAutomationFinalizeRecordHook = null
            h.runner.onRunFinalized = { h.taskEngine.requestMcpQueueDrain() }
            releaseFinalize.countDown()
        }
    }

    @Test
    fun h803dClearDuringWorkflowAuditAndFinalizeNeverReinsertsRunsOrAudit() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_h803d", name = "清除屏障流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val auditPaused = CountDownLatch(1)
        val releaseAudit = CountDownLatch(1)
        val finalizePaused = CountDownLatch(1)
        val releaseFinalize = CountDownLatch(1)
        val auditOnce = AtomicBoolean(true)
        h.runner.beforeAuditWriteHook = {
            if (auditOnce.compareAndSet(true, false)) {
                auditPaused.countDown()
                if (!releaseAudit.await(5, TimeUnit.SECONDS)) error("audit write hook timeout")
            }
        }
        h.runner.beforeFinalizeSaveHook = {
            finalizePaused.countDown()
            if (!releaseFinalize.await(5, TimeUnit.SECONDS)) error("finalize save hook timeout")
        }
        val finished = AtomicReference<ActiveRunState?>()
        val finishedLatch = CountDownLatch(1)
        val started = h.runner.run(
            workflow = wf,
            recordRun = true,
            onFinished = {
                finished.set(it)
                finishedLatch.countDown()
            },
        )
        assertTrue("workflow must start: $started", started is RunStart.Started)
        val runId = (started as RunStart.Started).runId
        try {
            assertTrue("step audit must pause before the DB write", auditPaused.await(5, TimeUnit.SECONDS))
            assertTrue("step must execute before its audit", h.service.actions.contains("key:back"))
            assertNotNull("initial run row must exist before clear", h.db.getRun(runId))
            assertTrue("step audit must not have been written yet", h.db.listAudit().isEmpty())

            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            releaseAudit.countDown()

            // H19-02: once clear advances the epoch, the runner aborts directly at the next
            // wait/pre-dispatch epoch check instead of reaching the terminal save path.
            waitUntil(5_000L) { !h.gate.isHeld() }
            assertTrue("late step audit must be rejected after clear: ${h.db.listAudit()}",
                h.db.listAudit().isEmpty())
            assertTrue("no runs after clear: ${h.db.listRuns()}", h.db.listRuns().isEmpty())
            assertTrue("no run_steps after clear", h.db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM run_steps", null
            ).use { it.moveToFirst(); it.getInt(0) == 0 })

            releaseFinalize.countDown()
            assertTrue("runs must not be recreated: ${h.db.listRuns()}", h.db.listRuns().isEmpty())
            assertTrue("run_steps must not be recreated", h.db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM run_steps", null
            ).use { it.moveToFirst(); it.getInt(0) == 0 })
            assertTrue("audit_logs must not be recreated: ${h.db.listAudit()}", h.db.listAudit().isEmpty())
            assertTrue("tasks must not be created: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
            assertTrue("task_steps must not be created", h.db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM task_steps", null
            ).use { it.moveToFirst(); it.getInt(0) == 0 })
        } finally {
            h.runner.beforeAuditWriteHook = null
            h.runner.beforeFinalizeSaveHook = null
            releaseAudit.countDown()
            releaseFinalize.countDown()
        }
    }

    @Test
    fun h803eWorkflowRunStepsAndAuditPersistNormallyWithoutClear() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_h803e", name = "正常流程记录",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val finished = AtomicReference<ActiveRunState?>()
        val finishedLatch = CountDownLatch(1)
        val started = h.runner.run(
            workflow = wf,
            recordRun = true,
            onFinished = {
                finished.set(it)
                finishedLatch.countDown()
            },
        )
        assertTrue("workflow must start: $started", started is RunStart.Started)
        val runId = (started as RunStart.Started).runId
        try {
            assertTrue("workflow must finish", finishedLatch.await(5, TimeUnit.SECONDS))
            waitUntil(5_000L) { !h.gate.isHeld() }
            assertEquals(TaskStatus.SUCCEEDED, finished.get()?.status)
            val saved = h.db.getRun(runId) ?: error("run row must be saved without clear")
            assertEquals(TaskStatus.SUCCEEDED, saved.status)
            assertTrue("run_steps must persist the workflow step: ${saved.steps}", saved.steps.isNotEmpty())
            assertTrue("step action must be recorded: ${saved.steps}",
                saved.steps.any { it.actionSummary.contains("返回") || it.actionJson.contains("back") })
            val audits = h.db.listAudit().filter { it.source == "workflow:${wf.id}" && it.actionType == "step" }
            assertTrue("workflow step audit must persist without clear: ${h.db.listAudit()}", audits.isNotEmpty())
        } finally {
            h.runner.beforeAuditWriteHook = null
            h.runner.beforeFinalizeSaveHook = null
        }
    }

    // ------------------------------------------------------------------
    // H8-04: repeat dispatch/readback facts, no replay, finish rejected
    // ------------------------------------------------------------------

    @Test
    fun h804RepeatReadbackFailureBlocksReplayAndRejectsFinish() {
        val repeatCall = ModelToolCall(
            id = "rep_h804",
            name = "repeat",
            arguments = buildJsonObject {
                put("snapshotId", "s1")
                put("action", "tap")
                put("count", 1)
                put("text", "条目A")
            },
        )
        val provider = ScriptedProvider(
            listOf(
                { ModelDecision(null, listOf(repeatCall)) },
                { ModelDecision(null, listOf(repeatCall.copy(id = "rep_h804_replay"))) },
                { finishDecision("已完成") },
            )
        )
        val h = harness(provider, pause = {})
        h.settings.update {
            it.copy(confirmChange = false, confirmSecurity = false, confirmSend = false, confirmDelete = false, confirmMoney = false)
        }
        h.service.current = defaultSnapshot(
            elements = listOf(
                ScreenElement(
                    1, "条目A", "", "", "id/item_a", "android.widget.TextView",
                    Rect(0, 0, 400, 100),
                    clickable = true, longClickable = false, scrollable = false, editable = false,
                    checkable = false, checked = false, enabled = true, packageName = "com.android.settings",
                )
            )
        )
        // Captures: #1 loop base, #2 repeat fresh base, #3 pre-dispatch verify, #4 post-action readback.
        h.service.captureOverride = {
            if (h.service.captureCount.get() == 4) CaptureResult.Error("readback failed")
            else CaptureResult.Ok(h.service.current)
        }
        val submitted = h.taskEngine.submit("帮我处理列表", TaskSource.APP)
        assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        waitUntil(8_000L) { h.db.getTask(id)?.status?.isTerminal == true }
        val saved = h.db.getTask(id)!!
        assertEquals("steps=${saved.steps} actions=${h.service.actions} decide=${provider.decideCalls.get()}",
            TaskStatus.FAILED, saved.status)
        assertEquals("action_uncertain", saved.errorCode)
        assertTrue("must require human verification: ${saved.resultSummary}",
            saved.resultSummary.orEmpty().contains("未核实") || saved.resultSummary.orEmpty().contains("人工核实"))
        assertEquals("repeat side effect must be dispatched exactly once: ${h.service.actions}",
            1, h.service.actions.count { it == "tapElement:条目A" })
        assertTrue("replayed repeat must be blocked", saved.steps.any {
            it.result == "failed" && it.error.orEmpty().contains("禁止自动重放")
        })
        assertTrue("readback failure step must be preserved", saved.steps.any {
            it.result == "failed" && it.error.orEmpty().contains("无法回读")
        })
        assertTrue("finish was requested after the failure", provider.decideCalls.get() >= 3)
    }

    // ------------------------------------------------------------------
    // H8-05: authorized input target binding + strict final control resolution
    // ------------------------------------------------------------------

    @Test
    fun h805AuthorizedInputTargetsFailClosedWithoutDispatchingWrongControl() {
        fun editable(
            id: Int,
            text: String = "",
            hint: String = "",
            labelHint: String = "",
            bounds: Rect = Rect(0, 0, 500, 100),
            clickable: Boolean = false,
        ) = ScreenElement(
            id, text, "", hint, "id/edit_$id", "android.widget.EditText", bounds,
            clickable = clickable, longClickable = false, scrollable = false, editable = true,
            checkable = false, checked = false, enabled = true, packageName = "com.android.settings",
            labelHint = labelHint,
        )

        val cases = listOf(
            Triple(
                "标题输入‘甲’",
                """{"steps":[{"action":"type","text":"甲"}]}""",
                listOf(editable(1, text = "正文")),
            ),
            Triple(
                "搜索框输入‘甲’",
                """{"steps":[{"action":"type","text":"甲","target":"搜索框"}]}""",
                listOf(editable(1, text = "正文", hint = "正文")),
            ),
            Triple(
                "标题输入‘甲’",
                """{"steps":[{"action":"type","text":"甲","target":"标题"}]}""",
                listOf(
                    editable(1, labelHint = "标题", bounds = Rect(0, 0, 500, 100), clickable = true),
                    editable(2, labelHint = "标题", bounds = Rect(0, 200, 500, 300), clickable = false),
                ),
            ),
            Triple(
                "标题输入‘甲’",
                """{"steps":[{"action":"type","text":"甲","target":"标题"}]}""",
                listOf(editable(1, text = "标题", hint = "正文")),
            ),
        )
        val provider = ScriptedProvider(
            script = listOf({ error("visual loop must not run") }),
            completeScript = cases.map { (_, planJson, _) -> { planJson } },
        )
        val h = harness(provider)
        h.settings.update {
            it.copy(confirmChange = false, confirmSecurity = false, confirmSend = false, confirmDelete = false, confirmMoney = false)
        }
        for ((instruction, planJson, elements) in cases) {
            val parsed = TextPlanner.parse(planJson, instruction)
            assertNotNull(parsed)
            assertFalse("plan must not be rejected by planner for $instruction", parsed!!.needsVision)
            if (instruction == "标题输入‘甲’" && planJson.contains("\"text\":\"甲\"}]")) {
                assertEquals("omitted target must inherit authorized target", "标题", parsed.steps.single().target)
            }
            h.service.current = defaultSnapshot(elements = elements)
            h.service.typeCalls.clear()
            h.service.actions.clear()
            val submitted = h.taskEngine.submit(instruction, TaskSource.APP)
            assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
            val id = (submitted as SubmitResult.Started).taskId
            waitUntil(8_000L) { h.db.getTask(id)?.status?.isTerminal == true }
            val saved = h.db.getTask(id)!!
            assertEquals("case=$instruction plan=$planJson", TaskStatus.FAILED, saved.status)
            assertEquals("case=$instruction", "input_target_mismatch", saved.errorCode)
            assertTrue("no type dispatch allowed: ${h.service.typeCalls}", h.service.typeCalls.isEmpty())
            assertTrue("no actions allowed: ${h.service.actions}", h.service.actions.isEmpty())
        }
        assertEquals("visual loop must not run", 0, provider.decideCalls.get())
    }

    // ------------------------------------------------------------------
    // H8-06: local exact-instance cancel works while recovery keeps failing
    // ------------------------------------------------------------------

    @Test
    fun h806LocalNotificationStopCancelsTasksWhileStartupRecoveryKeepsFailing() {
        val context = app()
        val db = AppDatabase(context)
        // Break only the runs table so startup recovery keeps failing while tasks table works.
        db.writableDatabase.execSQL("ALTER TABLE runs RENAME TO runs_h806_broken")
        val decideEntered = CountDownLatch(1)
        val releaseDecide = CountDownLatch(1)
        val provider = ScriptedProvider(
            listOf({
                decideEntered.countDown()
                if (!releaseDecide.await(5, TimeUnit.SECONDS)) error("decide release timeout")
                finishDecision("不应执行")
            })
        )
        val h = harness(provider, database = db)
        try {
            assertNotNull("recovery must stay unavailable", h.taskEngine.startupRecoveryUnavailable())

            // Normal App task notification stop (submit runs the task inline until provider suspends).
            val normalSubmitted = AtomicReference<SubmitResult?>()
            val normalSubmitThread = Thread({
                normalSubmitted.set(h.taskEngine.submit("你好任务", TaskSource.APP))
            }, "submit-h806-normal").apply { isDaemon = true; start() }
            assertTrue("normal task must reach model decision", decideEntered.await(3, TimeUnit.SECONDS))
            val idNormal = h.taskEngine.current.value?.id ?: error("normal active task missing")
            assertTrue("current=${h.taskEngine.current.value}", h.taskEngine.current.value?.isActive == true)
            val staleIntent = Shadows.shadowOf(NotificationHelper.taskStopIntent(context, "stale-h806")).savedIntent
            ControlReceiver().handleTaskStopAction(staleIntent, h.taskEngine, h.runner)
            assertEquals("stale stop must not cancel current task", idNormal, h.taskEngine.current.value?.id)
            assertTrue(h.taskEngine.current.value?.isActive == true)

            val stopIntent = Shadows.shadowOf(NotificationHelper.taskStopIntent(context, idNormal)).savedIntent
            ControlReceiver().handleTaskStopAction(stopIntent, h.taskEngine, h.runner)
            releaseDecide.countDown()
            normalSubmitThread.join(5_000)
            assertTrue("normal submit must return", normalSubmitted.get() is SubmitResult.Started)
            waitUntil(8_000L) { db.getTask(idNormal)?.status == TaskStatus.CANCELLED }
            assertEquals("notification_stop", db.getTask(idNormal)?.cancelReason)
            waitUntil(5_000L) { !h.gate.isHeld() }

            // Automation task notification stop while recovery still fails.
            val wf = WorkflowDefinition(
                id = "wf_h806", name = "恢复失败流程",
                steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
            )
            db.saveWorkflow(wf)
            val actionEntered = CountDownLatch(1)
            val releaseAction = CountDownLatch(1)
            val firstAction = AtomicBoolean(true)
            val actionsBefore = h.service.actions.toList()
            h.service.actionHook = { kind ->
                if (kind == "key:back" && firstAction.compareAndSet(true, false)) {
                    actionEntered.countDown()
                    if (!releaseAction.await(5, TimeUnit.SECONDS)) error("action release timeout")
                }
            }
            val autoSubmitted = AtomicReference<SubmitResult?>()
            val autoThread = Thread({
                autoSubmitted.set(h.taskEngine.submit("执行 ${wf.name}", TaskSource.AUTOMATION))
            }, "submit-h806-auto").apply { isDaemon = true; start() }
            assertTrue("automation must block in action", actionEntered.await(3, TimeUnit.SECONDS))
            val idAuto = h.runner.current.value?.id ?: error("automation active run missing")
            val activeAuto = h.taskEngine.current.value?.id
            assertEquals("automation must be current", idAuto, activeAuto)
            assertTrue("current=${h.taskEngine.current.value}", h.taskEngine.current.value?.isActive == true)

            val staleAutoIntent = Shadows.shadowOf(NotificationHelper.taskStopIntent(context, "stale-auto-h806")).savedIntent
            ControlReceiver().handleTaskStopAction(staleAutoIntent, h.taskEngine, h.runner)
            assertEquals("stale stop must not cancel automation", idAuto, h.taskEngine.current.value?.id)
            assertTrue(h.runner.current.value?.isActive == true)

            val autoStop = Shadows.shadowOf(NotificationHelper.taskStopIntent(context, idAuto)).savedIntent
            ControlReceiver().handleTaskStopAction(autoStop, h.taskEngine, h.runner)
            releaseAction.countDown()
            autoThread.join(5_000)
            val autoResult = autoSubmitted.get()
            assertTrue("automation submit=$autoResult", autoResult is SubmitResult.Started)
            assertEquals(idAuto, (autoResult as SubmitResult.Started).taskId)
            waitUntil(8_000L) { db.getTask(idAuto)?.status == TaskStatus.CANCELLED }
            assertEquals("notification_stop", db.getTask(idAuto)?.cancelReason)
            waitUntil(5_000L) { !h.gate.isHeld() }
            assertTrue("only the automation action ran after normal stop: ${h.service.actions}",
                h.service.actions == actionsBefore + listOf("key:back"))
        } finally {
            TaskForegroundService.resetStateForTest()
            releaseDecide.countDown()
        }
    }

    // ------------------------------------------------------------------
    // M8-01: local wait deadlines keep their earliest source through real runner
    // ------------------------------------------------------------------

    @Test
    fun m801LocalWaitDeadlineEarliestResolutionThroughRealRunner() {
        val localEarlier = WorkflowFallbackPolicy.resolveDeadlineOutcome(
            nowElapsedMs = 1_100L,
            taskDeadlineElapsedMs = 5_000L,
            taskTimeoutMessage = "task",
            blockDeadlineElapsedMs = null,
            blockTimeoutCode = "repeat_timeout",
            blockTimeoutMessage = "block",
            repairDeadlineElapsedMs = 1_050L,
            repairTimeoutMessage = "repair",
            localDeadlineElapsedMs = 1_000L,
            localTimeoutCode = "precondition_timeout",
            localTimeoutMessage = "local",
        )
        assertEquals("precondition_timeout", localEarlier?.code)
        val outerEarlier = WorkflowFallbackPolicy.resolveDeadlineOutcome(
            nowElapsedMs = 1_100L,
            taskDeadlineElapsedMs = 900L,
            taskTimeoutMessage = "task",
            blockDeadlineElapsedMs = null,
            blockTimeoutCode = "repeat_timeout",
            blockTimeoutMessage = "block",
            repairDeadlineElapsedMs = 1_050L,
            repairTimeoutMessage = "repair",
            localDeadlineElapsedMs = 1_000L,
            localTimeoutCode = "precondition_timeout",
            localTimeoutMessage = "local",
        )
        assertEquals("timeout", outerEarlier?.code)
        val tieOuterLocal = WorkflowFallbackPolicy.resolveDeadlineOutcome(
            nowElapsedMs = 1_100L,
            taskDeadlineElapsedMs = 1_000L,
            taskTimeoutMessage = "task",
            blockDeadlineElapsedMs = null,
            blockTimeoutCode = "repeat_timeout",
            blockTimeoutMessage = "block",
            repairDeadlineElapsedMs = 2_000L,
            repairTimeoutMessage = "repair",
            localDeadlineElapsedMs = 1_000L,
            localTimeoutCode = "precondition_timeout",
            localTimeoutMessage = "local",
        )
        assertEquals("outer wins exact tie", "timeout", tieOuterLocal?.code)
        val tieRepairLocal = WorkflowFallbackPolicy.resolveDeadlineOutcome(
            nowElapsedMs = 1_100L,
            taskDeadlineElapsedMs = 5_000L,
            taskTimeoutMessage = "task",
            blockDeadlineElapsedMs = null,
            blockTimeoutCode = "repeat_timeout",
            blockTimeoutMessage = "block",
            repairDeadlineElapsedMs = 1_000L,
            repairTimeoutMessage = "repair",
            localDeadlineElapsedMs = 1_000L,
            localTimeoutCode = "precondition_timeout",
            localTimeoutMessage = "local",
        )
        assertEquals("outer repair wins exact tie", "ai_repair_timeout", tieRepairLocal?.code)

        fun preconditionWorkflow(timeoutMs: Long, maxDurationMs: Long) = WorkflowDefinition(
            id = "wf_m801_${timeoutMs}_$maxDurationMs",
            name = "前置等待流程",
            policy = WorkflowPolicy(maxDurationMs = maxDurationMs),
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "tap", label = "点击设置",
                    target = Selector(text = "设置"),
                    precondition = Feature(text = "前置"),
                    timeoutMs = timeoutMs,
                    retry = 0,
                    waitBeforeMs = 0,
                    waitAfterMs = 0,
                )
            ),
        )

        // Local 1000ms earliest vs task 5000ms: local code must survive.
        run {
            val elapsed = AtomicLong(100_000L)
            val result = runWorkflowWithClock(preconditionWorkflow(1000L, 5000L), elapsed, advanceOnCaptureMs = 1100L)
            assertEquals(TaskStatus.FAILED, result.status)
            assertEquals("precondition_timeout", result.errorCode)
        }
        // Outer task 900ms earliest vs local 1000ms: outer timeout must win.
        run {
            val elapsed = AtomicLong(200_000L)
            val result = runWorkflowWithClock(preconditionWorkflow(1000L, 900L), elapsed, advanceOnCaptureMs = 1100L)
            assertEquals(TaskStatus.FAILED, result.status)
            assertEquals("timeout", result.errorCode)
        }
        // Exact tie task == local: outer task priority wins.
        run {
            val elapsed = AtomicLong(300_000L)
            val result = runWorkflowWithClock(preconditionWorkflow(1000L, 1000L), elapsed, advanceOnCaptureMs = 1100L)
            assertEquals(TaskStatus.FAILED, result.status)
            assertEquals("timeout", result.errorCode)
        }
        // Multi-deadline repeat block 900ms < local 1000ms: repeat block code wins.
        run {
            val elapsed = AtomicLong(400_000L)
            val wf = WorkflowDefinition(
                id = "wf_m801_repeat_block",
                name = "循环块等待流程",
                policy = WorkflowPolicy(maxDurationMs = 5000L),
                steps = listOf(
                    WorkflowStep(
                        id = "repeat_1", type = "repeat", label = "循环",
                        repeat = RepeatSpec(
                            mode = "count", count = 1, timeoutMs = 900L,
                        ),
                        steps = listOf(
                            WorkflowStep(
                                id = "child", type = "tap", label = "点击设置",
                                target = Selector(text = "设置"),
                                precondition = Feature(text = "前置"),
                                timeoutMs = 1000L,
                                retry = 0,
                                waitBeforeMs = 0,
                                waitAfterMs = 0,
                            )
                        ),
                    )
                ),
            )
            val result = runWorkflowWithClock(wf, elapsed, advanceOnCaptureMs = 1100L)
            assertEquals(TaskStatus.FAILED, result.status)
            assertEquals("repeat_timeout", result.errorCode)
        }
    }

    // ------------------------------------------------------------------
    // H10-01: frozen data generation across definition resolution/admission/runner/publish
    // ------------------------------------------------------------------

    @Test
    fun h1001PreClearMcpAutomationAndPlainSubmissionsRejectWithoutWrites() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h1001", name = "清除代次流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val clearOnce = {
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
        }
        try {
            // 1) MCP named automation: pause after db.listWorkflows resolution, before pending ticket.
            val mcpPaused = CountDownLatch(1)
            val mcpRelease = CountDownLatch(1)
            h.taskEngine.beforePendingStartRegisterHook = {
                if (Thread.currentThread().name == "submit-h1001-mcp") {
                    mcpPaused.countDown()
                    if (!mcpRelease.await(5, TimeUnit.SECONDS)) error("mcp hook timeout")
                }
            }
            val mcpReceipt = AtomicReference<String?>()
            val mcpThread = Thread({
                mcpReceipt.set(
                    h.mcpServer.runTaskForTest(
                        buildJsonObject {
                            put("instruction", "执行 ${wf.name}")
                            put("on_busy", "reject")
                        },
                        "client-h1001",
                    ),
                )
            }, "submit-h1001-mcp").apply { isDaemon = true; start() }
            try {
                assertTrue("MCP request must pause after definition resolution", mcpPaused.await(3, TimeUnit.SECONDS))
                // No pending ticket / row exists yet at the exact window described by H10-01.
                assertNull(h.taskEngine.statusFor("t_h1001_none"))
                clearOnce()
                mcpRelease.countDown()
                mcpThread.join(5_000)
                assertFalse(mcpThread.isAlive)
                val receipt = mcpReceipt.get().orEmpty()
                assertTrue("stale pre-clear MCP request must be rejected: $receipt",
                    receipt.contains("数据已清除") || receipt.contains("error"))
                assertTrue("no task rows after clear: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
                assertTrue("no runs after clear: ${h.db.listRuns()}", h.db.listRuns().isEmpty())
                assertTrue("no audits after clear: ${h.db.listAudit()}", h.db.listAudit().isEmpty())
                assertTrue(h.service.actions.isEmpty())
                assertEquals(0, provider.decideCalls.get())
                assertFalse(h.gate.isHeld())
                assertNull(h.taskEngine.current.value)
            } finally {
                mcpRelease.countDown()
                mcpThread.join(2_000)
            }

            // 2) Ordinary (non-automation) submission: same frozen-epoch rejection.
            val plainPaused = CountDownLatch(1)
            val plainRelease = CountDownLatch(1)
            h.db.saveWorkflow(wf)
            h.taskEngine.beforePendingStartRegisterHook = {
                if (Thread.currentThread().name == "submit-h1001-plain") {
                    plainPaused.countDown()
                    if (!plainRelease.await(5, TimeUnit.SECONDS)) error("plain hook timeout")
                }
            }
            val plainResult = AtomicReference<SubmitResult?>()
            val plainThread = Thread({
                plainResult.set(h.taskEngine.submit("普通提交任务", TaskSource.APP))
            }, "submit-h1001-plain").apply { isDaemon = true; start() }
            try {
                assertTrue("plain submit must pause after workflow resolution", plainPaused.await(3, TimeUnit.SECONDS))
                clearOnce()
                plainRelease.countDown()
                plainThread.join(5_000)
                assertFalse(plainThread.isAlive)
                val result = plainResult.get()
                assertTrue("stale plain submission must be rejected, got=$result",
                    result is SubmitResult.Error && result.message.contains("数据已清除"))
                assertTrue(h.db.listTasks().isEmpty())
                assertTrue(h.db.listRuns().isEmpty())
                assertTrue(h.db.listAudit().isEmpty())
                assertTrue(h.service.actions.isEmpty())
                assertEquals(0, provider.decideCalls.get())
                assertFalse(h.gate.isHeld())
                assertNull(h.taskEngine.current.value)
            } finally {
                plainRelease.countDown()
                plainThread.join(2_000)
            }
        } finally {
            h.taskEngine.beforePendingStartRegisterHook = null
        }
    }

    @Test
    fun h1001HistoryAndScheduleReceiverEntriesRejectStaleFrozenEpoch() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        val now = System.currentTimeMillis()
        val wf = WorkflowDefinition(
            id = "wf_h1001_hist", name = "历史重放流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 60_000L),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        try {
            // History entry: freeze epoch BEFORE reading the persisted version snapshot.
            val frozenHistoryEpoch = h.taskEngine.currentDataEpoch()
            val snapshot = h.db.getWorkflowVersion(wf.id, wf.version)
                ?: error("workflow version snapshot missing")
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            val histResult = h.runner.run(snapshot, triggerType = "manual", dataEpoch = frozenHistoryEpoch)
            assertTrue("stale history replay must reject, got=$histResult",
                histResult is RunStart.Error && histResult.code == "data_cleared")
            assertTrue(h.db.listRuns().isEmpty())
            assertTrue(h.db.listAudit().isEmpty())
            assertTrue(h.db.listTasks().isEmpty())
            assertTrue(h.service.actions.isEmpty())
            assertFalse(h.gate.isHeld())
            assertNull(h.runner.current.value)

            // Scheduled entry through the real ScheduleReceiver + real scheduler/runner/engine.
            val scheduler = WorkflowScheduler(h.context, h.db, dataBarrier = h.taskEngine)
            h.taskEngine.addDataClearListener { scheduler.resetAfterDataCleared() }
            h.db.saveWorkflow(wf)
            scheduler.schedule(wf, now = now)
            val instance = SharedPrefsScheduledTriggerPersistence(h.context).snapshot()[wf.id]
                ?: error("scheduled instance missing")
            val receiver = ScheduleReceiver()
            receiver.hostOverride = scheduleHostFor(h, scheduler)
            val paused = CountDownLatch(1)
            val release = CountDownLatch(1)
            receiver.beforeWorkflowRunHook = {
                paused.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("receiver hook timeout")
            }
            val intent = Intent(ScheduleReceiver.ACTION_RUN_WORKFLOW).apply {
                putExtra(ScheduleReceiver.EXTRA_WORKFLOW_ID, wf.id)
                putExtra(ScheduleReceiver.EXTRA_SCHEDULED_AT, instance.scheduledAt)
                putExtra(ScheduleReceiver.EXTRA_TRIGGER_TOKEN, instance.token)
            }
            val receiverThread = Thread({
                receiver.onReceive(h.context, intent)
            }, "receiver-h1001").apply { isDaemon = true; start() }
            try {
                assertTrue("schedule receiver must pause before runner.run", paused.await(3, TimeUnit.SECONDS))
                h.taskEngine.resetAfterDataCleared()
                h.db.clearAllData()
                release.countDown()
                receiverThread.join(5_000)
                assertFalse(receiverThread.isAlive)
                assertTrue(h.db.listRuns().isEmpty())
                assertTrue(h.db.listTasks().isEmpty())
                assertTrue(h.db.listAudit().isEmpty())
                assertTrue(h.service.actions.isEmpty())
                assertFalse(h.gate.isHeld())
                assertNull(h.runner.current.value)
                assertNull("stale scheduled error must not post result notification", resultNotification(h.context))
            } finally {
                receiver.beforeWorkflowRunHook = null
                release.countDown()
                receiverThread.join(2_000)
            }
        } finally {
            clearScheduledPrefs(h.context)
        }
    }

    @Test
    fun h1001InitialRunSaveWindowClearRejectsWithoutRowsOrActions() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h1001_save", name = "初始保存窗口流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val atSave = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        h.runner.beforeRunSaveHook = {
            atSave.countDown()
            if (!releaseSave.await(5, TimeUnit.SECONDS)) error("initial save hook timeout")
        }
        val started = AtomicReference<RunStart?>()
        val thread = Thread({
            started.set(h.runner.run(wf, recordRun = true))
        }, "run-h1001-save").apply { isDaemon = true; start() }
        try {
            assertTrue("initial run save window must pause", atSave.await(3, TimeUnit.SECONDS))
            assertTrue("initial publish bound the run instance", h.runner.current.value?.isActive == true)
            assertTrue("run row not persisted while paused", h.db.listRuns().isEmpty())
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            releaseSave.countDown()
            thread.join(5_000)
            assertFalse(thread.isAlive)
            val result = started.get()
            assertTrue("cleared initial-save must return explicit error, got=$result",
                result is RunStart.Error && result.code == "data_cleared")
            assertTrue("no task rows recreated: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
            assertTrue("no runs recreated: ${h.db.listRuns()}", h.db.listRuns().isEmpty())
            assertTrue("no audits recreated: ${h.db.listAudit()}", h.db.listAudit().isEmpty())
            assertTrue("no run_steps recreated", h.db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM run_steps", null,
            ).use { it.moveToFirst(); it.getInt(0) == 0 })
            assertTrue("no device action ran: ${h.service.actions}", h.service.actions.isEmpty())
            assertEquals(0, provider.decideCalls.get())
            assertFalse(h.gate.isHeld())
            assertNull(h.taskEngine.current.value)
            assertNull(h.runner.current.value)
        } finally {
            h.runner.beforeRunSaveHook = null
            releaseSave.countDown()
            thread.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // M10-01: workflow finalize generation check + notification publish atomicity
    // ------------------------------------------------------------------

    @Test
    fun m1001WorkflowGenerationReadThenClearSuppressesStaleResultNotification() {
        TaskForegroundService.resetStateForTest()
        val context = app()
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val shadowApp = Shadows.shadowOf(context)
        shadowApp.clearStartedServices()
        val foregroundController = Robolectric.buildService(TaskForegroundService::class.java).create()
        val foregroundService = foregroundController.get()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_m1001", name = "通知抑制流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val atRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        h.runner.afterWorkflowGenerationReadHook = {
            atRead.countDown()
            if (!releaseRead.await(5, TimeUnit.SECONDS)) error("generation read hook timeout")
        }
        val finished = AtomicReference<ActiveRunState?>()
        val finishedLatch = CountDownLatch(1)
        val started = h.runner.run(
            workflow = wf,
            recordRun = true,
            onFinished = {
                finished.set(it)
                finishedLatch.countDown()
            },
        )
        assertTrue("workflow must start: $started", started is RunStart.Started)
        val runId = (started as RunStart.Started).runId
        try {
            var startIndex = 1
            while (true) {
                val intent = shadowApp.nextStartedService ?: break
                foregroundService.onStartCommand(intent, 0, startIndex++)
            }
            assertEquals("foreground owner must be this run", runId, TaskForegroundService.currentOwner())
            assertTrue("finalize must pause after generation read", atRead.await(5, TimeUnit.SECONDS))
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            releaseRead.countDown()
            assertTrue("workflow must finish", finishedLatch.await(5, TimeUnit.SECONDS))
            waitUntil(5_000L) { !h.gate.isHeld() }
            assertEquals(TaskStatus.SUCCEEDED, finished.get()?.status)
            val notification = resultNotification(context)
            val title = notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            assertFalse(
                "old-generation workflow must not publish result notification: $title / $text",
                notification != null && (title.contains("流程完成") || text.contains("流程「通知抑制流程」")),
            )
            assertNull("old-generation finish must clear foreground owner", TaskForegroundService.currentOwner())
            val stopped = shadowApp.nextStoppedService
            assertNotNull("old-generation finish must stop foreground service", stopped)
            assertTrue("runs must stay cleared: ${h.db.listRuns()}", h.db.listRuns().isEmpty())
            assertTrue("audit must stay cleared: ${h.db.listAudit()}", h.db.listAudit().isEmpty())
            assertTrue("run_steps must stay cleared", h.db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM run_steps", null,
            ).use { it.moveToFirst(); it.getInt(0) == 0 })
        } finally {
            h.runner.afterWorkflowGenerationReadHook = null
            releaseRead.countDown()
            runCatching { foregroundController.destroy() }
        }
    }

    // ------------------------------------------------------------------
    // H10-03: admission bind failure exit delegates cancel decision before rollback
    // ------------------------------------------------------------------

    @Test
    fun h1003AdmissionBindFailureCancelDuringExitPreservesCancelledAliasAndReuse() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        val wf = WorkflowDefinition(
            id = "wf_h1003", name = "准入绑定取消流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val key = "K_h1003"
        h.taskEngine.beforeIdempotencyBindHook = {
            if (Thread.currentThread().name == "submit-h1003") {
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_idem_bind_h1003 BEFORE INSERT ON mcp_idempotency " +
                        "WHEN NEW.internal_id IS NOT NULL BEGIN SELECT RAISE(ABORT, 'idem bind failed'); END",
                )
            }
        }
        val atExit = CountDownLatch(1)
        val releaseExit = CountDownLatch(1)
        h.taskEngine.beforeAbandonStartRollbackHook = {
            if (Thread.currentThread().name == "submit-h1003") {
                atExit.countDown()
                if (!releaseExit.await(5, TimeUnit.SECONDS)) error("h1003 exit hook timeout")
            }
        }
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val receiptRef = AtomicReference<String?>()
        val thread = Thread({
            receiptRef.set(h.mcpServer.runTaskForTest(args, "client-h1003"))
        }, "submit-h1003").apply { isDaemon = true; start() }
        var dbClosed = false
        try {
            assertTrue("bind-failure exit must pause before rollback", atExit.await(3, TimeUnit.SECONDS))
            val occupancy = h.db.loadMcpIdempotencyRecords().single { it.key == key }
            val externalId = occupancy.taskId
            val internalId = h.db.getMcpTaskInternalId(externalId)
                ?: error("alias must exist before deferred rollback")
            assertNotNull("task row must still exist before cancel decision", h.db.getTask(internalId))
            val stop = h.mcpServer.stopTaskForTest(externalId)
            assertTrue("stop must accept cancel: $stop",
                stop.contains("\"cancel_accepted\":true") && stop.contains("\"status\":\"cancelled\""))
            releaseExit.countDown()
            thread.join(5_000)
            assertFalse(thread.isAlive)
            val body = mcpPayload(receiptRef.get().orEmpty())
            assertEquals("cancelled", body["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, body["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop",
                body["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            val row = h.db.getTask(internalId) ?: error("CANCELLED task row must survive")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertEquals("alias must survive cancellation", internalId, h.db.getMcpTaskInternalId(externalId))
            assertTrue("no failed compensation ticket", h.db.loadTaskCompensations().isEmpty())
            assertNull("no compensation pending status",
                h.taskEngine.statusFor(externalId)?.takeIf { it.compensationPending })
            assertEquals(0, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())
            val reuse = mcpPayload(h.mcpServer.runTaskForTest(args, "client-h1003-reuse"))
            assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, reuse["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals(0, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())

            h.db.writableDatabase.execSQL("DROP TRIGGER fail_idem_bind_h1003")
            h.db.close()
            dbClosed = true
            val db2 = AppDatabase(app())
            val h2 = harness(ScriptedProvider(listOf({ finishDecision("重启不应执行") })), database = db2)
            try {
                val restarted = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-h1003-restart"))
                assertEquals("cancelled", restarted["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals(externalId, restarted["task_id"]?.jsonPrimitive?.contentOrNull)
                assertEquals(TaskStatus.CANCELLED, db2.getTask(internalId)?.status)
                assertEquals(internalId, db2.getMcpTaskInternalId(externalId))
                assertEquals(0, h2.provider.decideCalls.get())
                assertTrue(h2.service.actions.isEmpty())
            } finally {
                runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_idem_bind_h1003") }
                runCatching { db2.close() }
            }
        } finally {
            h.taskEngine.beforeIdempotencyBindHook = null
            h.taskEngine.beforeAbandonStartRollbackHook = null
            releaseExit.countDown()
            thread.join(2_000)
            if (!dbClosed) runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_idem_bind_h1003") }
            runCatching { h.db.close() }
        }
    }

    // ------------------------------------------------------------------
    // H10-02: scheduler/missed inspection share the data-clear generation barrier
    // ------------------------------------------------------------------

    @Test
    fun h1002MissedInspectionPausedBeforeWriteAfterClearRebuildsNothing() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearListener { scheduler.resetAfterDataCleared() }
        clearScheduledPrefs(context)
        val now = System.currentTimeMillis()
        // Worker runMissedCheck uses real wall clock; place the once trigger beyond grace in the past.
        val at = now - WorkflowMissedRunPolicy.GRACE_MS - 60_000L
        val wf = WorkflowDefinition(
            id = "wf_h1002_missed", name = "漏跑巡检流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = at),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        scheduler.schedule(wf, now = at - 60_000L)
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        scheduler.beforeMissedAuditWriteHook = {
            if (Thread.currentThread().name == "missed-worker-h1002") {
                paused.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("missed hook timeout")
            }
        }
        val workerResult = AtomicReference<Any?>()
        val workerThread = Thread({
            workerResult.set(WorkflowMissedRunWorker.runMissedCheck(scheduler))
        }, "missed-worker-h1002").apply { isDaemon = true; start() }
        try {
            assertTrue("missed inspection must pause before audit write", paused.await(3, TimeUnit.SECONDS))
            assertTrue("no audit before resumed write", h.db.listAudit().isEmpty())
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            release.countDown()
            workerThread.join(5_000)
            assertFalse(workerThread.isAlive)
            assertNotNull("worker check must complete", workerResult.get())
            assertTrue("audit_logs must not be recreated: ${h.db.listAudit()}", h.db.listAudit().isEmpty())
            assertTrue("retry credential must not be re-registered",
                SharedPrefsScheduledRetryPersistence(context).snapshot().isEmpty())
            assertTrue("scheduled trigger plan must stay cleared",
                SharedPrefsScheduledTriggerPersistence(context).snapshot().isEmpty())
            val nm = context.getSystemService(NotificationManager::class.java)
            val notification = Shadows.shadowOf(nm).getNotification(
                WorkflowMissedRunPolicy.notificationTag(wf.id),
                WorkflowMissedRunPolicy.notificationId(wf.id),
            )
            assertNull("missed notification must not be rebuilt after clear", notification)
            assertTrue(h.service.actions.isEmpty())
            assertEquals(0, h.provider.decideCalls.get())
        } finally {
            scheduler.beforeMissedAuditWriteHook = null
            release.countDown()
            workerThread.join(2_000)
        }
    }

    @Test
    fun h1002NormalMissedInspectionWritesAuditCredentialAndNotification() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearListener { scheduler.resetAfterDataCleared() }
        clearScheduledPrefs(context)
        val now = System.currentTimeMillis()
        val at = now + 60_000L
        val wf = WorkflowDefinition(
            id = "wf_h1002_normal", name = "正常漏跑巡检流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = at),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        scheduler.schedule(wf, now = now)
        val checkNow = at + WorkflowMissedRunPolicy.GRACE_MS + 5_000L
        scheduler.checkMissedRuns(checkNow)
        val audits = h.db.listAudit().filter {
            it.source == "workflow:${wf.id}" && it.decision == "missed_notified"
        }
        assertEquals("missed audit must be written", 1, audits.size)
        assertTrue("audit must include workflow name: ${audits.single().summary}",
            audits.single().summary.contains(wf.name))
        val credential = SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id]
        assertNotNull("missed retry credential must be persisted", credential)
        assertEquals(ScheduledRetryPolicy.KIND_MISSED, credential!!.kind)
        assertEquals(wf.id, credential.workflowId)
        val nm = context.getSystemService(NotificationManager::class.java)
        val notification = Shadows.shadowOf(nm).getNotification(
            WorkflowMissedRunPolicy.notificationTag(wf.id),
            WorkflowMissedRunPolicy.notificationId(wf.id),
        )
        assertNotNull("missed notification must be posted", notification)
        val text = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertTrue("notification must include workflow name/reason: $text",
            text.contains(wf.name) && text.contains("未自动执行"))
        assertFalse("once missed must auto-disable", h.db.getWorkflow(wf.id)?.enabled == true)
        assertNull("once missed must clear trigger plan",
            SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id])
    }

    @Test
    fun h1002ScheduleReceiverAuditsAndNotificationsGatedAfterClear() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearListener { scheduler.resetAfterDataCleared() }
        clearScheduledPrefs(context)
        val now = System.currentTimeMillis()
        val at = now + 60_000L
        val wf = WorkflowDefinition(
            id = "wf_h1002_recv", name = "广播审计流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = at),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        scheduler.schedule(wf, now = now)
        val instance = SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id]
            ?: error("scheduled instance missing")
        val receiver = ScheduleReceiver()
        receiver.hostOverride = scheduleHostFor(h, scheduler)
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        receiver.beforeWorkflowRunHook = {
            paused.countDown()
            if (!release.await(5, TimeUnit.SECONDS)) error("receiver hook timeout")
        }
        val intent = Intent(ScheduleReceiver.ACTION_RUN_WORKFLOW).apply {
            putExtra(ScheduleReceiver.EXTRA_WORKFLOW_ID, wf.id)
            putExtra(ScheduleReceiver.EXTRA_SCHEDULED_AT, instance.scheduledAt)
            putExtra(ScheduleReceiver.EXTRA_TRIGGER_TOKEN, instance.token)
        }
        val thread = Thread({ receiver.onReceive(context, intent) }, "receiver-h1002")
            .apply { isDaemon = true; start() }
        try {
            assertTrue("receiver must reach runner window", paused.await(3, TimeUnit.SECONDS))
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            release.countDown()
            thread.join(5_000)
            assertFalse(thread.isAlive)
            assertTrue("receiver audit write must be gated after clear: ${h.db.listAudit()}",
                h.db.listAudit().isEmpty())
            assertTrue("receiver must not re-register retry credential",
                SharedPrefsScheduledRetryPersistence(context).snapshot().isEmpty())
            assertNull("stale receiver error must not post result notification", resultNotification(context))
            assertTrue(h.service.actions.isEmpty())
            assertTrue(h.db.listRuns().isEmpty())
            assertNull(h.runner.current.value)
        } finally {
            receiver.beforeWorkflowRunHook = null
            release.countDown()
            thread.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // M10-02: durable compensation intents across SQLite close/reopen
    // ------------------------------------------------------------------

    @Test
    fun m1002AliasCompensationPersistsAcrossSqliteRestartAndCleans() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_m1002_alias", name = "别名补偿流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val key = "K_m1002_alias"
        h.runner.beforeGateCheckHook = { h.gate.tryAcquire("blocker") }
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_alias_delete_m1002 BEFORE DELETE ON mcp_task_aliases " +
                "BEGIN SELECT RAISE(ABORT, 'alias delete failed'); END",
        )
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val firstBody = mcpPayload(h.mcpServer.runTaskForTest(args, "client-m1002-alias"))
        val externalId = firstBody["task_id"]?.jsonPrimitive?.contentOrNull
            ?: error("missing external task id in $firstBody")
        assertCompensationReceiptFields(firstBody, externalId, "alias-first")
        assertTrue("task row must be rolled back before alias failure", h.db.listTasks().isEmpty())
        assertNotNull("alias row must remain until compensation", h.db.getMcpTaskInternalId(externalId))
        assertTrue("compensation intent must be persisted", h.db.loadTaskCompensations().isNotEmpty())
        h.db.close()

        val db2 = AppDatabase(app())
        val h2 = harness(ScriptedProvider(listOf({ finishDecision("不应该执行") })), database = db2)
        try {
            val recovered = h2.taskEngine.statusFor(externalId)
            assertNotNull(recovered)
            assertEquals("failed", recovered?.status)
            assertEquals("persistence_unavailable", recovered?.errorCode)
            assertTrue("compensation_pending must be visible after restart", recovered?.compensationPending == true)
            assertFalse("temporary compensation state is not terminal", recovered?.terminal == true)
            assertEquals(0, h2.provider.decideCalls.get())
            assertTrue(h2.service.actions.isEmpty())
            assertTrue(h2.db.listTasks().isEmpty())
            assertNotNull("alias must survive restart until compensation", db2.getMcpTaskInternalId(externalId))

            val retryBody = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1002-alias-2"))
            assertCompensationReceiptFields(retryBody, externalId, "alias-restart-retry")
            assertEquals("same-key retry must not execute", 0, h2.provider.decideCalls.get())

            db2.writableDatabase.execSQL("DROP TRIGGER fail_alias_delete_m1002")
            assertNull("compensation cleanup clears ticket/alias", h2.taskEngine.statusFor(externalId))
            assertNull("orphan alias must be deleted by compensation", db2.getMcpTaskInternalId(externalId))
            assertTrue(db2.loadTaskCompensations().isEmpty())
            val after = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1002-alias-3"))
            assertEquals("idempotency_state_unavailable",
                after["result"]?.jsonObject?.get("error_code")?.jsonPrimitive?.contentOrNull)
            assertEquals(0, h2.provider.decideCalls.get())
        } finally {
            runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_alias_delete_m1002") }
            runCatching { db2.close() }
        }
    }

    @Test
    fun m1002InternalBindingCompensationPersistsAcrossRestartAndBlocksReplay() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_m1002_idem", name = "内部绑定补偿流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val key = "K_m1002_idem"
        h.runner.beforeGateCheckHook = { h.gate.tryAcquire("blocker") }
        val triggerInstalled = AtomicBoolean(false)
        h.taskEngine.beforeIdempotencyBindHook = {
            if (triggerInstalled.compareAndSet(false, true)) {
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_idem_clear_m1002 BEFORE INSERT ON mcp_idempotency " +
                        "WHEN NEW.internal_id IS NULL BEGIN SELECT RAISE(ABORT, 'idem clear failed'); END",
                )
            }
        }
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val firstBody = mcpPayload(h.mcpServer.runTaskForTest(args, "client-m1002-idem"))
        val externalId = firstBody["task_id"]?.jsonPrimitive?.contentOrNull
            ?: error("missing external task id in $firstBody")
        assertCompensationReceiptFields(firstBody, externalId, "idem-first")
        assertNull("alias rolled back before internal binding failure", h.db.getMcpTaskInternalId(externalId))
        assertTrue("task rolled back", h.db.listTasks().isEmpty())
        val occupancyBefore = h.db.loadMcpIdempotencyRecords().single { it.key == key }
        val internalId = occupancyBefore.internalId ?: error("internal binding must remain until compensation")
        h.db.close()

        val db2 = AppDatabase(app())
        val h2 = harness(ScriptedProvider(listOf({ finishDecision("不应该执行") })), database = db2)
        try {
            val recovered = h2.taskEngine.statusFor(externalId)
            assertNotNull(recovered)
            assertEquals("persistence_unavailable", recovered?.errorCode)
            assertTrue(recovered?.compensationPending == true)
            assertNotNull("internal idempotency binding must remain until compensation",
                db2.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            val directBlocked = h2.taskEngine.submitMcp(
                "执行 ${wf.name}",
                queueIfBusy = false,
                idempotencyKey = key,
                preferredTaskId = externalId,
            )
            assertTrue("same-key direct submit must stay fail-closed: $directBlocked",
                directBlocked is McpSubmitResult.PersistenceUnavailable)
            val retryBody = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1002-idem-2"))
            assertCompensationReceiptFields(retryBody, externalId, "idem-restart-retry")
            assertEquals(0, h2.provider.decideCalls.get())
            assertTrue(h2.service.actions.isEmpty())

            db2.writableDatabase.execSQL("DROP TRIGGER fail_idem_clear_m1002")
            assertNull("compensation completion clears failed ticket", h2.taskEngine.statusFor(externalId))
            assertNull("idempotency internal binding must be cleared by compensation",
                db2.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            assertTrue(db2.loadTaskCompensations().isEmpty())
            val after = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1002-idem-3"))
            assertEquals("failed", after["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("idempotency_state_unavailable",
                after["result"]?.jsonObject?.get("error_code")?.jsonPrimitive?.contentOrNull)
            assertEquals("failed occupancy stays fail-closed", 1,
                db2.loadMcpIdempotencyRecords().count { it.key == key })
            assertEquals(0, h2.provider.decideCalls.get())
            assertTrue("no task row may be created by retry: ${db2.listTasks()}", db2.listTasks().isEmpty())
        } finally {
            runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_idem_clear_m1002") }
            runCatching { db2.close() }
        }
    }

    @Test
    fun m1002CancelCleanupCompensationPersistsAcrossRestartToCancelled() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_m1002_cancel", name = "取消收口补偿流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val key = "K_m1002_cancel"
        val atBind = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        h.taskEngine.beforeIdempotencyBindHook = {
            if (Thread.currentThread().name == "submit-m1002-cancel") {
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_idem_clear_m1002c BEFORE INSERT ON mcp_idempotency " +
                        "WHEN NEW.internal_id IS NULL BEGIN SELECT RAISE(ABORT, 'idem clear failed'); END",
                )
                atBind.countDown()
                if (!releaseBind.await(5, TimeUnit.SECONDS)) error("bind pause timeout")
            }
        }
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val receiptRef = AtomicReference<String?>()
        val worker = Thread({
            receiptRef.set(h.mcpServer.runTaskForTest(args, "client-m1002-cancel"))
        }, "submit-m1002-cancel").apply { isDaemon = true; start() }
        try {
            assertTrue("admission must pause before bind", atBind.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
            val internalId = h.db.getMcpTaskInternalId(externalId) ?: error("alias missing")
            assertTrue("cancel accepted while pending", h.taskEngine.cancelTaskById(externalId, "mcp_stop"))
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(internalId)?.status)
            releaseBind.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            val firstBody = mcpPayload(receiptRef.get().orEmpty())
            assertCompensationReceiptFields(firstBody, externalId, "cancel-first")
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(internalId)?.status)
            assertNotNull("alias stays until compensation", h.db.getMcpTaskInternalId(externalId))
            assertTrue("FINALIZE_CANCEL compensation intent persisted",
                h.db.loadTaskCompensations().any { it.mode == "FINALIZE_CANCEL" })
            h.db.close()

            val db2 = AppDatabase(app())
            val h2 = harness(ScriptedProvider(listOf({ finishDecision("不应该执行") })), database = db2)
            try {
                val recovered = h2.taskEngine.statusFor(externalId)
                assertNotNull(recovered)
                assertEquals("persistence_unavailable", recovered?.errorCode)
                assertTrue(recovered?.compensationPending == true)
                assertEquals(TaskStatus.CANCELLED, db2.getTask(internalId)?.status)
                assertNotNull("alias survives restart until compensation", db2.getMcpTaskInternalId(externalId))
                assertNotNull("internal binding stays until compensation",
                    db2.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
                val retryBody = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1002-cancel-2"))
                assertCompensationReceiptFields(retryBody, externalId, "cancel-restart-retry")
                assertEquals(0, h2.provider.decideCalls.get())
                assertTrue(h2.service.actions.isEmpty())

                db2.writableDatabase.execSQL("DROP TRIGGER fail_idem_clear_m1002c")
                waitUntil(5_000L) { h2.taskEngine.statusFor(externalId)?.status == "cancelled" }
                val finalStatus = h2.taskEngine.statusFor(externalId)
                assertEquals("cancelled", finalStatus?.status)
                assertEquals("mcp_stop", finalStatus?.cancelReason)
                assertTrue(finalStatus?.terminal == true)
                assertEquals(TaskStatus.CANCELLED, db2.getTask(internalId)?.status)
                assertNull("internal binding cleared by compensation",
                    db2.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
                assertTrue(db2.loadTaskCompensations().isEmpty())
                val reuseBody = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1002-cancel-3"))
                assertEquals("cancelled", reuseBody["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals(externalId, reuseBody["task_id"]?.jsonPrimitive?.contentOrNull)
                assertEquals("mcp_stop", reuseBody["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
                assertEquals(0, h2.provider.decideCalls.get())
                assertTrue(h2.service.actions.isEmpty())
                db2.close()

                val db3 = AppDatabase(app())
                val h3 = harness(ScriptedProvider(listOf({ finishDecision("二次重启不应执行") })), database = db3)
                try {
                    val restartReuse = mcpPayload(h3.mcpServer.runTaskForTest(args, "client-m1002-cancel-4"))
                    assertEquals("cancelled", restartReuse["status"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(externalId, restartReuse["task_id"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(0, h3.provider.decideCalls.get())
                    assertTrue(h3.service.actions.isEmpty())
                } finally {
                    runCatching { db3.close() }
                }
            } finally {
                runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_idem_clear_m1002c") }
                runCatching { db2.close() }
            }
        } finally {
            h.taskEngine.beforeIdempotencyBindHook = null
            releaseBind.countDown()
            worker.join(2_000)
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_idem_clear_m1002c") }
        }
    }

    // ------------------------------------------------------------------
    // M10-03: unified compensation serialization/cache semantics
    // ------------------------------------------------------------------

    @Test
    fun m1003CompensationReceiptsConsistentWaitersRetriesRestartAndStaleCacheInvalidated() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_m1003", name = "补偿回执流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val key = "K_m1003"
        h.runner.beforeGateCheckHook = {
            if (Thread.currentThread().name == "submit-m1003-a") h.gate.tryAcquire("blocker")
        }
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_delete_m1003 BEFORE DELETE ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'task delete failed'); END",
        )
        val atExit = CountDownLatch(1)
        val releaseExit = CountDownLatch(1)
        h.taskEngine.beforeAbandonStartRollbackHook = {
            if (Thread.currentThread().name == "submit-m1003-a") {
                atExit.countDown()
                if (!releaseExit.await(5, TimeUnit.SECONDS)) error("exit hook timeout")
            }
        }
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val firstReceipt = AtomicReference<String?>()
        val firstThread = Thread({
            firstReceipt.set(h.mcpServer.runTaskForTest(args, "client-m1003"))
        }, "submit-m1003-a").apply { isDaemon = true; start() }
        var waiterThread: Thread? = null
        val waiterReceipt = AtomicReference<String?>()
        var dbClosed = false
        try {
            assertTrue("first request must reach Busy exit rollback hook", atExit.await(3, TimeUnit.SECONDS))
            val occupancy = h.db.loadMcpIdempotencyRecords().single { it.key == key }
            val externalId = occupancy.taskId
            val internalId = h.db.getMcpTaskInternalId(externalId) ?: error("alias missing before rollback")
            waiterThread = Thread({
                waiterReceipt.set(h.mcpServer.runTaskForTest(args, "client-m1003-waiter"))
            }, "wait-m1003-b").apply { isDaemon = true; start() }
            Thread.sleep(150)
            assertTrue("same-key waiter must wait for in-flight submit", waiterThread.isAlive)
            releaseExit.countDown()
            firstThread.join(5_000)
            waiterThread.join(5_000)
            assertFalse(firstThread.isAlive)
            assertFalse(waiterThread.isAlive)
            val firstBody = mcpPayload(firstReceipt.get().orEmpty())
            val waiterBody = mcpPayload(waiterReceipt.get().orEmpty())
            assertCompensationReceiptFields(firstBody, externalId, "first")
            assertCompensationReceiptFields(waiterBody, externalId, "waiter")
            val getTaskBody = mcpPayload(h.mcpServer.getTaskForTest(externalId, waitSeconds = 0))
            assertCompensationReceiptFields(getTaskBody, externalId, "get_task")
            assertEquals("task row must remain until compensation", TaskStatus.RUNNING, h.db.getTask(internalId)?.status)
            assertEquals(0, h.provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())

            // Simulate a stale cached failed terminal written by an older build, then restart.
            h.db.writableDatabase.execSQL(
                "UPDATE mcp_idempotency SET terminal_status = 'failed', terminal_json = NULL WHERE idem_key = ?",
                arrayOf(key),
            )
            h.db.close()
            dbClosed = true
            val db2 = AppDatabase(app())
            val h2 = harness(ScriptedProvider(listOf({ finishDecision("重启不应执行") })), database = db2)
            var db2Closed = false
            try {
                val restartRetry = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1003-restart"))
                assertCompensationReceiptFields(restartRetry, externalId, "restart-retry")
                assertNull("stale cached failed must be invalidated by live compensation status",
                    db2.loadMcpIdempotencyRecords().single { it.key == key }.terminalStatus)
                assertEquals(0, h2.provider.decideCalls.get())
                assertTrue(h2.service.actions.isEmpty())
                assertEquals("task row survives restart until compensation",
                    TaskStatus.FAILED, db2.getTask(internalId)?.status)

                db2.writableDatabase.execSQL("DROP TRIGGER fail_task_delete_m1003")
                assertNull("compensation completion clears ticket/task", h2.taskEngine.statusFor(externalId))
                assertNull("task row deleted by compensation", db2.getTask(internalId))
                assertNull("alias cleaned", db2.getMcpTaskInternalId(externalId))
                assertTrue(db2.loadTaskCompensations().isEmpty())
                val afterDone = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1003-after"))
                assertEquals("failed", afterDone["status"]?.jsonPrimitive?.contentOrNull)
                val afterResult = afterDone["result"]?.jsonObject ?: error("missing result in $afterDone")
                assertEquals("idempotency_state_unavailable",
                    afterResult["error_code"]?.jsonPrimitive?.contentOrNull)
                assertNull("completed compensation must not report compensation_pending",
                    afterResult["compensation_pending"])
                assertEquals(0, h2.provider.decideCalls.get())
                db2.close()
                db2Closed = true

                val db3 = AppDatabase(app())
                val h3 = harness(ScriptedProvider(listOf({ finishDecision("二次重启不应执行") })), database = db3)
                try {
                    val afterRestart = mcpPayload(h3.mcpServer.runTaskForTest(args, "client-m1003-restart2"))
                    assertEquals("idempotency_state_unavailable",
                        afterRestart["result"]?.jsonObject?.get("error_code")?.jsonPrimitive?.contentOrNull)
                    assertNull("restart after compensation must not resurrect cached failed",
                        afterRestart["result"]?.jsonObject?.get("compensation_pending"))
                    assertEquals(0, h3.provider.decideCalls.get())
                    assertTrue(db3.loadTaskCompensations().isEmpty())
                    assertNull(db3.loadMcpIdempotencyRecords().single { it.key == key }.terminalStatus)
                } finally {
                    runCatching { db3.close() }
                }
            } finally {
                if (!db2Closed) runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_delete_m1003") }
                runCatching { db2.close() }
            }
        } finally {
            h.taskEngine.beforeAbandonStartRollbackHook = null
            h.runner.beforeGateCheckHook = null
            releaseExit.countDown()
            firstThread.join(2_000)
            waiterThread?.join(2_000)
            if (!dbClosed) runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_delete_m1003") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1003CachedTerminalPreservesErrorSemanticsAcrossRestart() {
        val db = AppDatabase(app())
        db.clearAllData()
        val store1 = McpIdempotencyStore(
            clock = { 1_000L },
            persistence = DbMcpIdempotencyPersistence(db),
            idGenerator = { "t_cache_err" },
        )
        val first = store1.runReserved<String>(
            key = "K_cache_err",
            submit = { "started" },
            taskIdOf = { "t_cache_err" },
            findStatus = { null },
            onReuse = { _, _ -> "reuse" },
            onUnavailable = { "unavailable:$it" },
        )
        assertEquals("started", first)
        val terminal = McpTaskStatus(
            taskId = "t_cache_err",
            status = "failed",
            instruction = "缓存任务",
            progressStep = 0,
            lastAction = "执行失败",
            app = null,
            summary = "被中断",
            error = "应用进程重启，任务执行被中断",
            errorCode = "interrupted",
            cancelReason = null,
            pendingUserActionType = null,
            pendingUserMessage = null,
            stepCount = 0,
            elapsedMs = 5L,
            createdAt = 1_000L,
            terminal = true,
        )
        val reused = store1.runReserved<String>(
            key = "K_cache_err",
            submit = { error("must not submit") },
            taskIdOf = { null },
            findStatus = { id -> if (id == "t_cache_err") terminal else null },
            onReuse = { id, status -> "reuse:$id:${status?.errorCode}:${status?.status}" },
            onUnavailable = { "unavailable:$it" },
        )
        assertEquals("reuse:t_cache_err:interrupted:failed", reused)
        val saved = db.loadMcpIdempotencyRecords().single { it.key == "K_cache_err" }
        assertEquals("failed", saved.terminalStatus)
        assertNotNull("full terminal JSON must be persisted", saved.terminalJson)
        db.close()

        val db2 = AppDatabase(app())
        try {
            val store2 = McpIdempotencyStore(
                clock = { 2_000L },
                persistence = DbMcpIdempotencyPersistence(db2),
            )
            var restored: McpTaskStatus? = null
            val restarted = store2.runReserved<String>(
                key = "K_cache_err",
                submit = { error("must not submit after restart") },
                taskIdOf = { null },
                findStatus = { null },
                onReuse = { id, status ->
                    restored = status
                    "reuse:$id:${status?.errorCode}:${status?.status}"
                },
                onUnavailable = { "unavailable:$it" },
            )
            assertEquals("reuse:t_cache_err:interrupted:failed", restarted)
            assertEquals("interrupted", restored?.errorCode)
            assertEquals("应用进程重启，任务执行被中断", restored?.error)
            assertEquals("被中断", restored?.summary)
            assertEquals("t_cache_err", restored?.taskId)
        } finally {
            runCatching { db2.close() }
        }
    }

    // ------------------------------------------------------------------
    // M10-04: NEEDS_USER cancellation terminal/notification consistency
    // ------------------------------------------------------------------

    @Test
    fun m1004CancelAfterNeedsUserResultPublishedReplacesOwnedNotification() {
        TaskForegroundService.resetStateForTest()
        val context = app()
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        h.service.current = defaultSnapshot(hasSensitiveField = true)
        val submitted = h.taskEngine.submit("敏感页取消通知", TaskSource.APP)
        assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        waitUntil(5_000L) {
            h.taskEngine.statusFor(id)?.status == "needs_user" &&
                h.db.getTask(id)?.status == TaskStatus.NEEDS_USER &&
                resultNotification(context) != null
        }
        val before = resultNotification(context)!!
        val beforeTitle = before.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val beforeText = before.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertTrue("NEEDS_USER result must be published first: $beforeTitle/$beforeText",
            beforeTitle.contains("需要你处理") || beforeText.contains("需要你处理"))

        val stopReceipt = h.mcpServer.stopTaskForTest(id)
        assertTrue("stop receipt must accept cancel: $stopReceipt",
            stopReceipt.contains("\"cancel_accepted\":true"))
        assertTrue("stop receipt must be cancelled/terminal: $stopReceipt",
            stopReceipt.contains("\"status\":\"cancelled\"") && stopReceipt.contains("\"terminal\":true"))
        assertEquals(TaskStatus.CANCELLED, h.db.getTask(id)?.status)
        assertEquals("cancelled", h.taskEngine.statusFor(id)?.status)
        assertNull("cancelled NEEDS_USER clears current state", h.taskEngine.current.value)
        val after = resultNotification(context)
        val afterTitle = after?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val afterText = after?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertTrue("cancel must replace the owned NEEDS_USER notification: $afterTitle/$afterText",
            after == null || ((afterTitle.contains("已终止") || afterText.contains("已终止")) &&
                !afterTitle.contains("需要你处理") && !afterText.contains("需要你处理")))
        assertTrue("history must show CANCELLED row",
            h.db.listTasks().any { it.id == id && it.status == TaskStatus.CANCELLED })
    }

    @Test
    fun m1004CancelDismissedNeedsUserUpdatesTerminalWithoutTouchingSuccessorNotification() {
        TaskForegroundService.resetStateForTest()
        val context = app()
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val h = harness(ScriptedProvider(listOf({ finishDecision("后继完成") })))
        h.service.current = defaultSnapshot(hasSensitiveField = true)
        val first = h.taskEngine.submit("敏感页任务A", TaskSource.APP)
        assertTrue(first is SubmitResult.Started)
        val idA = (first as SubmitResult.Started).taskId
        waitUntil(5_000L) {
            h.taskEngine.statusFor(idA)?.status == "needs_user" &&
                resultNotification(context) != null
        }
        h.taskEngine.dismissCurrent()
        assertNull("UI dismissal clears A from current", h.taskEngine.current.value)

        h.service.current = defaultSnapshot(
            hasSensitiveField = false, fingerprint = "fp-b", pageText = "设置",
        )
        val second = h.taskEngine.submit("后继任务B", TaskSource.APP)
        assertTrue("second=$second", second is SubmitResult.Started)
        val idB = (second as SubmitResult.Started).taskId
        assertSuccessTerminal(awaitTaskTerminal(h, idB))
        waitUntil(5_000L) {
            val n = resultNotification(context)
            val text = n?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            text.contains("后继完成")
        }
        val successor = resultNotification(context)!!
        val successorTitle = successor.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val successorText = successor.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertTrue("successor notification expected: $successorTitle/$successorText",
            successorText.contains("后继完成"))

        assertTrue("dismissed NEEDS_USER A must still be cancellable by instance identity",
            h.taskEngine.cancelTaskById(idA, "mcp_stop"))
        assertEquals(TaskStatus.CANCELLED, h.db.getTask(idA)?.status)
        assertEquals("cancelled", h.taskEngine.statusFor(idA)?.status)
        val preserved = resultNotification(context)!!
        val preservedTitle = preserved.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val preservedText = preserved.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertTrue("successor notification must be preserved: $preservedTitle/$preservedText",
            preservedText.contains("后继完成") && !preservedTitle.contains("已终止"))
        assertEquals("successor task state must remain current", idB, h.taskEngine.current.value?.id)
        assertTrue("successor task state must remain terminal",
            h.taskEngine.current.value?.status?.isTerminal == true)
    }

    @Test
    fun m1004NeedsUserCancelSnapshotThenDismissalKeepsCancelledForLateFinalize() {
        TaskForegroundService.resetStateForTest()
        val context = app()
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        h.service.current = defaultSnapshot(hasSensitiveField = true)
        val atRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        h.taskEngine.afterTerminalStatusReadHook = {
            atRead.countDown()
            if (!releaseRead.await(5, TimeUnit.SECONDS)) error("terminal read hook timeout")
        }
        val submitted = AtomicReference<SubmitResult?>()
        val submitThread = Thread({
            submitted.set(h.taskEngine.submit("敏感页取消交错", TaskSource.APP))
        }, "submit-m1004-order2").apply { isDaemon = true; start() }
        val cancelPaused = CountDownLatch(1)
        val cancelRelease = CountDownLatch(1)
        var cancelThread: Thread? = null
        try {
            assertTrue("finalize must pause after terminal status read", atRead.await(5, TimeUnit.SECONDS))
            val id = h.taskEngine.current.value?.id ?: error("NEEDS_USER task missing")
            assertEquals(TaskStatus.NEEDS_USER, h.taskEngine.current.value?.status)
            h.taskEngine.beforeNeedsUserCancelSaveHook = {
                cancelPaused.countDown()
                if (!cancelRelease.await(5, TimeUnit.SECONDS)) error("needs-user cancel hook timeout")
            }
            val cancelResult = AtomicReference<Boolean?>()
            cancelThread = Thread({
                cancelResult.set(h.taskEngine.cancelTaskById(id, "mcp_stop"))
            }, "cancel-m1004-order2").apply { isDaemon = true; start() }
            assertTrue("cancel must pause after snapshot before DB save", cancelPaused.await(3, TimeUnit.SECONDS))
            h.taskEngine.dismissCurrent()
            assertNull("UI dismissal clears current during cancel save window", h.taskEngine.current.value)
            cancelRelease.countDown()
            cancelThread.join(5_000)
            assertFalse(cancelThread.isAlive)
            assertEquals("cancel must report success despite UI dismissal", true, cancelResult.get())
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(id)?.status)

            releaseRead.countDown()
            submitThread.join(5_000)
            assertFalse(submitThread.isAlive)
            assertTrue("submit must return Started", submitted.get() is SubmitResult.Started)
            waitUntil(5_000L) { !h.gate.isHeld() }
            assertEquals("cancelled", h.taskEngine.statusFor(id)?.status)
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(id)?.status)
            assertNull("dismissed current must stay clear", h.taskEngine.current.value)
            val notification = resultNotification(context)
            val title = notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            assertTrue("late finalize must publish cancelled result: $title/$text",
                notification != null && (title.contains("已终止") || text.contains("已终止")))
            assertFalse("late finalize must not publish stale NEEDS_USER: $title/$text",
                title.contains("需要你处理") || text.contains("需要你处理"))
            assertEquals(TaskStatus.CANCELLED, h.db.listTasks().single { it.id == id }.status)
        } finally {
            h.taskEngine.afterTerminalStatusReadHook = null
            h.taskEngine.beforeNeedsUserCancelSaveHook = null
            cancelRelease.countDown()
            releaseRead.countDown()
            submitThread.join(2_000)
            cancelThread?.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // M10-05: cancelled STARTING head releases capacity/position/snapshot
    // ------------------------------------------------------------------

    @Test
    fun m1005CancelledStartingHeadReleasesCapacityPositionSnapshotBeforeCompleteStart() {
        val queue = McpTaskQueue(clock = { 1_000L })
        val a = QueuedMcpTask(id = "A", instruction = "a", submittedAt = 1L)
        val b = QueuedMcpTask(id = "B", instruction = "b", submittedAt = 2L)
        val c = QueuedMcpTask(id = "C", instruction = "c", submittedAt = 3L)
        assertEquals(1, queue.enqueue(a, limit = 2))
        assertEquals(2, queue.enqueue(b, limit = 2))
        assertEquals("A", queue.takeNextForStart { true }?.id)
        assertTrue(queue.cancelQueued("A", "mcp_stop", "cancelled"))
        assertEquals("B", queue.head()?.id)
        assertNull("cancelled physical starting head is no longer live", queue.startingTaskId())
        val stateB = queue.stateFor("B") as McpQueueState.Queued
        assertEquals("B position must drop to 1 after A cancel", 1, stateB.position)
        assertEquals(1, queue.size())
        assertEquals(listOf("B"), queue.snapshot().map { it.id })
        assertFalse("waiting B keeps queue non-empty", queue.isEmpty())
        assertEquals("C must enter at position 2 before completeStart(A)", 2, queue.enqueue(c, limit = 2))
        assertEquals(2, queue.size())
        assertEquals(listOf("B", "C"), queue.snapshot().map { it.id })
        val stateC = queue.stateFor("C") as McpQueueState.Queued
        assertEquals(2, stateC.position)
        // Late completeStart for the physical A ticket must not touch B/C or capacity.
        assertFalse(queue.completeStart(a, McpQueueStart.Started("A")))
        assertEquals(listOf("B", "C"), queue.snapshot().map { it.id })
        assertEquals(2, queue.size())
        assertFalse(queue.isEmpty())
        assertEquals("B", queue.takeNextForStart { true }?.id)
        assertTrue(queue.cancelQueued("B", "mcp_stop", "cancelled"))
        assertTrue(queue.cancelQueued("C", "mcp_stop", "cancelled"))
        assertTrue("no live starting head or waiting item => empty", queue.isEmpty())
        assertEquals(0, queue.size())
        assertTrue(queue.snapshot().isEmpty())
        assertFalse(queue.completeStart(b, McpQueueStart.Cancelled("B")))
        assertTrue(queue.isEmpty())

        // Separate queue: only a cancelled physical STARTING head; capacity/snapshot/isEmpty are free.
        val only = McpTaskQueue(clock = { 2_000L })
        assertEquals(1, only.enqueue(a, limit = 1))
        assertEquals("A", only.takeNextForStart { true }?.id)
        assertTrue(only.cancelQueued("A", "mcp_stop", "cancelled"))
        assertTrue(only.isEmpty())
        assertEquals(0, only.size())
        assertTrue(only.snapshot().isEmpty())
        assertNull(only.head())
        assertEquals("new task fits limit=1 while physical ticket remains", 1, only.enqueue(c, limit = 1))
        assertEquals("C", only.head()?.id)
        assertFalse("late completeStart(A) must not evict C", only.completeStart(a, McpQueueStart.Started("A")))
        assertEquals(listOf("C"), only.snapshot().map { it.id })
        assertEquals(1, only.size())
    }

    @Test
    fun m1005CancelledStartingHeadFreesRealQueueCapacityAndPositions() {
        val blockerEntered = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val provider = ScriptedProvider(
            listOf(
                {
                    blockerEntered.countDown()
                    if (!releaseBlocker.await(5, TimeUnit.SECONDS)) error("blocker release timeout")
                    finishDecision("占位完成")
                },
                { finishDecision("B完成") },
                { finishDecision("C完成") },
            )
        )
        val h = harness(provider)
        h.settings.update { it.copy(mcpQueueLimit = 2) }
        val headTaken = CountDownLatch(1)
        val releaseHead = CountDownLatch(1)
        val drainFinished = CountDownLatch(1)
        val paused = AtomicBoolean(false)
        h.taskEngine.afterQueueTakeHook = {
            if (paused.compareAndSet(false, true)) {
                headTaken.countDown()
                if (!releaseHead.await(10, TimeUnit.SECONDS)) error("queue head hook timeout")
            }
        }
        h.taskEngine.afterDrainFinishedHook = { drainFinished.countDown() }
        val blockerThread = Thread({
            h.taskEngine.submit("占位任务X", TaskSource.APP)
        }, "submit-m1005-x").apply { isDaemon = true; start() }
        try {
            assertTrue("blocker must enter decide", blockerEntered.await(3, TimeUnit.SECONDS))
            val queuedA = h.taskEngine.submitMcp("等待A", queueIfBusy = true, preferredTaskId = "t_m1005_a")
            assertTrue("A must queue at position 1: $queuedA",
                queuedA is McpSubmitResult.Queued && queuedA.position == 1)
            val queuedB = h.taskEngine.submitMcp("等待B", queueIfBusy = true, preferredTaskId = "t_m1005_b")
            assertTrue("B must queue at position 2: $queuedB",
                queuedB is McpSubmitResult.Queued && queuedB.position == 2)
            releaseBlocker.countDown()
            assertTrue("drainer must take A then pause in hook", headTaken.await(5, TimeUnit.SECONDS))
            waitUntil(3_000L) { !h.gate.isHeld() }
            assertTrue("cancel taken STARTING head A", h.taskEngine.cancelTaskById("t_m1005_a", "mcp_stop"))
            assertEquals("cancelled", h.taskEngine.statusFor("t_m1005_a")?.status)
            val statusB = h.taskEngine.statusFor("t_m1005_b")
            assertEquals("queued", statusB?.status)
            assertTrue("B must show position 1 before completeStart(A): ${statusB?.lastAction}",
                statusB?.lastAction?.contains("第 1 位") == true)
            val queuedC = h.taskEngine.submitMcp("等待C", queueIfBusy = true, preferredTaskId = "t_m1005_c")
            assertTrue("C must queue at position 2 instead of queue_full: $queuedC",
                queuedC is McpSubmitResult.Queued && queuedC.position == 2)
            val statusC = h.taskEngine.statusFor("t_m1005_c")
            assertEquals("queued", statusC?.status)
            assertTrue("C must show position 2: ${statusC?.lastAction}",
                statusC?.lastAction?.contains("第 2 位") == true)
            releaseHead.countDown()
            assertTrue("drainer must finish first pass", drainFinished.await(5, TimeUnit.SECONDS))
            assertSuccessTerminal(awaitTaskTerminal(h, "t_m1005_b"))
            assertSuccessTerminal(awaitTaskTerminal(h, "t_m1005_c"))
            assertEquals("cancelled A must never execute", "cancelled", h.taskEngine.statusFor("t_m1005_a")?.status)
            assertEquals("only blocker X, B and C call the model", 3, provider.decideCalls.get())
            assertEquals("A must not create a task row", 2,
                h.db.listTasks().count { it.instruction == "等待A" || it.instruction == "等待B" || it.instruction == "等待C" })
        } finally {
            h.taskEngine.afterQueueTakeHook = null
            h.taskEngine.afterDrainFinishedHook = null
            releaseHead.countDown()
            releaseBlocker.countDown()
            blockerThread.join(2_000)
        }
    }

    private fun runWorkflowWithClock(
        workflow: WorkflowDefinition,
        elapsed: AtomicLong,
        advanceOnCaptureMs: Long,
    ): ActiveRunState {
        val h = harness(
            ScriptedProvider(listOf({ finishDecision("不应执行") })),
            elapsedClock = { elapsed.get() },
            pause = {},
        )
        h.service.deadlineClock = { elapsed.get() }
        h.service.captureOverride = {
            elapsed.addAndGet(advanceOnCaptureMs)
            CaptureResult.Ok(h.service.current)
        }
        val finished = AtomicReference<ActiveRunState?>()
        val latch = CountDownLatch(1)
        val started = h.runner.run(
            workflow = workflow,
            recordRun = false,
            maxDurationMs = workflow.policy.maxDurationMs,
            onFinished = {
                finished.set(it)
                latch.countDown()
            },
        )
        assertTrue("workflow must start, got=$started", started is RunStart.Started)
        assertTrue("workflow must finish in time", latch.await(8, TimeUnit.SECONDS))
        waitUntil(3_000L) { !h.gate.isHeld() }
        return finished.get() ?: error("missing workflow result")
    }

    // ------------------------------------------------------------------
    // M8-02: cancelling the last waiting item releases the drain claim
    // ------------------------------------------------------------------

    @Test
    fun m802CancelLastTakenWaitingItemClearsDrainBlockerAndAllowsBusyRejectStart() {
        val blockerDecideEntered = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val provider = ScriptedProvider(
            listOf(
                {
                    blockerDecideEntered.countDown()
                    if (!releaseBlocker.await(5, TimeUnit.SECONDS)) error("blocker release timeout")
                    finishDecision("占位完成")
                },
                { finishDecision("B完成") },
                { finishDecision("不应执行") },
            )
        )
        val h = harness(provider)
        val headTaken = CountDownLatch(1)
        val releaseHead = CountDownLatch(1)
        val drainFinished = CountDownLatch(1)
        val paused = AtomicBoolean(false)
        h.taskEngine.afterQueueTakeHook = {
            if (paused.compareAndSet(false, true)) {
                headTaken.countDown()
                if (!releaseHead.await(10, TimeUnit.SECONDS)) error("queue take hook timeout")
            }
        }
        h.taskEngine.afterDrainFinishedHook = { drainFinished.countDown() }
        val blockerThread = Thread({
            h.taskEngine.submit("占位任务X", TaskSource.APP)
        }, "submit-m802-x").apply { isDaemon = true; start() }
        try {
            assertTrue("blocker must reach model decision", blockerDecideEntered.await(3, TimeUnit.SECONDS))
            val queued = h.taskEngine.submitMcp(
                "唯一等待项A", queueIfBusy = true, preferredTaskId = "t_m802_a",
            )
            assertTrue("queued=$queued", queued is McpSubmitResult.Queued)

            // X finishes -> gate.onReleased triggers drainer -> takes A -> pauses with
            // drainWorkClaimed=true and queue empty after the cancel below. The drainer may run
            // on blockerThread itself, so wait for the take hook before joining that thread.
            releaseBlocker.countDown()
            assertTrue("drainer must take the real queue head then pause",
                headTaken.await(5, TimeUnit.SECONDS))
            waitUntil(3_000L) { !h.gate.isHeld() }
            assertFalse("no task active while taken item is paused",
                h.taskEngine.current.value?.isActive == true)
            assertTrue("taken waiting item must be cancellable",
                h.taskEngine.cancelTaskById("t_m802_a", "mcp_stop"))
            assertEquals("cancelled taken item is terminal",
                "cancelled", h.taskEngine.statusFor("t_m802_a")?.status)

            // Real on_busy=reject receipt while drainWorkClaimed=true and the cancelled head
            // left the queue empty: must start directly, never report mcp_queue_drain.
            val receipt = h.mcpServer.runTaskForTest(
                buildJsonObject {
                    put("instruction", "直接任务B")
                    put("on_busy", "reject")
                },
                "client-m802",
            )
            val body = mcpPayload(receipt)
            val taskId = body["task_id"]?.jsonPrimitive?.contentOrNull
            val status = body["status"]?.jsonPrimitive?.contentOrNull
            val errorCode = body["result"]?.jsonObject?.get("error_code")?.jsonPrimitive?.contentOrNull
            assertNotNull("direct task receipt must carry task_id: $receipt", taskId)
            assertTrue("on_busy=reject must start directly, got status=$status: $receipt",
                status == "running" || status == "done_unverified" || status == "succeeded")
            assertFalse("must not report mcp_queue_drain: $receipt",
                errorCode == "busy" || receipt.contains("mcp_queue_drain"))
            releaseHead.countDown()
            assertTrue("drainer must finish", drainFinished.await(3, TimeUnit.SECONDS))
            assertSuccessTerminal(awaitTaskTerminal(h, taskId!!))
            assertEquals("only blocker X and direct B call the model", 2, provider.decideCalls.get())
            assertEquals("cancelled taken item must stay cancelled",
                "cancelled", h.taskEngine.statusFor("t_m802_a")?.status)
        } finally {
            h.taskEngine.afterQueueTakeHook = null
            h.taskEngine.afterDrainFinishedHook = null
            releaseHead.countDown()
            releaseBlocker.countDown()
            blockerThread.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // M8-03: final success acceptance rechecks after costly progress callback
    // ------------------------------------------------------------------

    @Test
    fun m803FinalSuccessRechecksAfterProgressCallbackAdvancesPastDeadline() {
        val clock = AtomicLong(1_000_000L)
        val provider = ScriptedProvider(
            listOf({
                // Drive the loop to 10ms remaining before finish acceptance.
                clock.addAndGet(599_990L)
                finishDecision("完成")
            })
        )
        val h = harness(
            provider,
            elapsedClock = { clock.get() },
            pause = {},
        )
        val progressEntered = CountDownLatch(1)
        val progressCalls = AtomicInteger(0)
        val seenProgress = CopyOnWriteArrayList<String>()
        h.taskEngine.beforeProgressUpdateHook = { text ->
            seenProgress += text
            if (text.startsWith("已执行：") && progressCalls.incrementAndGet() == 1) {
                clock.addAndGet(150L)
                progressEntered.countDown()
            }
        }
        try {
            val submitted = h.taskEngine.submit("你好", TaskSource.APP)
            assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
            val id = (submitted as SubmitResult.Started).taskId
            waitUntil(8_000L) { h.db.getTask(id)?.status?.isTerminal == true }
            val saved = h.db.getTask(id)!!
            assertEquals("expiry after progress callback must fail, clock=${clock.get()}", TaskStatus.FAILED, saved.status)
            assertEquals("timeout", saved.errorCode)
            assertTrue("must not carry success text: ${saved.resultSummary}",
                !saved.resultSummary.orEmpty().contains("完成"))
            assertEquals("progress callback must have run exactly once: seen=$seenProgress summary=${saved.resultSummary}",
                1, progressCalls.get())
            assertEquals("progress latch must be released: seen=$seenProgress", 0L, progressEntered.count)
        } finally {
            h.taskEngine.beforeProgressUpdateHook = null
        }
    }

    // ------------------------------------------------------------------
    // M8-04: get_task/await/stop_task share pending startup mapping
    // ------------------------------------------------------------------

    @Test
    fun m804PendingUnsavedGetAwaitStopShareExternalIdentity() {
        val provider = ScriptedProvider(listOf({ finishDecision("不应执行") }))
        val h = harness(provider)
        val atPersist = CountDownLatch(1)
        val releasePersist = CountDownLatch(1)
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == "submit-m804") {
                atPersist.countDown()
                if (!releasePersist.await(5, TimeUnit.SECONDS)) error("persist hook release timeout")
            }
        }
        val submit = Thread({
            h.taskEngine.submitMcp("启动票任务B", queueIfBusy = false, preferredTaskId = "t_m804_b")
        }, "submit-m804").apply { isDaemon = true; start() }
        try {
            assertTrue("B must pause after pending registration before DB save", atPersist.await(3, TimeUnit.SECONDS))
            assertNull("task row not yet saved", h.db.getTask("t_m804_b"))

            val explicit = h.taskEngine.statusFor("t_m804_b")
            val omitted = h.taskEngine.statusFor(null)
            assertNotNull("explicit pending status must exist", explicit)
            assertNotNull("omitted pending status must exist", omitted)
            assertEquals("t_m804_b", explicit!!.taskId)
            assertEquals("t_m804_b", omitted!!.taskId)
            assertEquals("running", explicit.status)
            assertEquals("running", omitted.status)
            assertEquals("启动票任务B", explicit.instruction)
            assertEquals("启动票任务B", omitted.instruction)
            assertTrue("pending starting must be visible", explicit.taskId == omitted.taskId)

            val awaitExplicit = runBlocking { h.taskEngine.awaitStatus("t_m804_b", 0) }
            val awaitOmitted = runBlocking { h.taskEngine.awaitStatus(null, 0) }
            assertNotNull("await explicit pending status", awaitExplicit)
            assertNotNull("await omitted pending status", awaitOmitted)
            assertEquals("t_m804_b", awaitExplicit!!.taskId)
            assertEquals("t_m804_b", awaitOmitted!!.taskId)
            assertEquals("running", awaitExplicit.status)
            assertEquals("running", awaitOmitted.status)

            val getExplicit = h.mcpServer.getTaskForTest("t_m804_b", 0)
            val getOmitted = h.mcpServer.getTaskForTest(null, 0)
            assertTrue("get explicit=$getExplicit", getExplicit.contains("\"task_id\":\"t_m804_b\"") && getExplicit.contains("\"status\":\"running\""))
            assertTrue("get omitted=$getOmitted", getOmitted.contains("\"task_id\":\"t_m804_b\"") && getOmitted.contains("\"status\":\"running\""))

            val stopOmitted = h.mcpServer.stopTaskForTest(null)
            assertTrue("stop omitted=$stopOmitted",
                stopOmitted.contains("\"cancel_accepted\":true") &&
                    stopOmitted.contains("\"task_id\":\"t_m804_b\"") &&
                    stopOmitted.contains("\"status\":\"cancelled\""))
            val afterExplicit = h.taskEngine.statusFor("t_m804_b")
            assertEquals("cancelled", afterExplicit?.status)
            assertTrue(afterExplicit?.terminal == true)

            releasePersist.countDown()
            submit.join(5_000)
            assertFalse(submit.isAlive)
            waitUntil(5_000L) { !h.gate.isHeld() }
            assertEquals("no execution", 0, provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())
            val saved = h.db.getTask("t_m804_b")
            assertNotNull("admission row must be persisted then cancelled", saved)
            assertEquals(TaskStatus.CANCELLED, saved!!.status)
            val after = h.taskEngine.statusFor("t_m804_b")
            assertEquals("cancelled", after?.status)
            assertTrue(after?.terminal == true)
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            releasePersist.countDown()
            submit.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // M8-05: FastCommands OPEN_APP progress/summary never leak raw query
    // ------------------------------------------------------------------

    @Test
    fun m805FastCommandsOpenAppProgressAndSummaryUseResolvedFactsOnly() {
        val provider = ScriptedProvider(
            script = listOf(
                { finishDecision("已完成") },
                { error("duplicate unresolved name must not reach visual loop") },
            ),
            completeScript = listOf({
                """{"needs_vision":true,"reason":"需要观察桌面后继续查找应用"}"""
            }),
        )
        val h = harness(provider, elapsedClock = { System.nanoTime() / 1_000_000L })
        h.settings.update {
            it.copy(confirmChange = false, confirmSecurity = false, confirmSend = false, confirmDelete = false, confirmMoney = false)
        }
        val progressTexts = CopyOnWriteArrayList<String>()
        h.taskEngine.beforeProgressUpdateHook = { text -> progressTexts += text }

        // 1. Uninstalled name: generic progress, no raw query, summary from visual fallback outcome.
        try {
            val submit1 = h.taskEngine.submit("打开不存在应用甲", TaskSource.APP)
            assertTrue("submit1=$submit1", submit1 is SubmitResult.Started)
            val id1 = (submit1 as SubmitResult.Started).taskId
            waitUntil(8_000L) { h.db.getTask(id1)?.status?.isTerminal == true }
            val saved1 = h.db.getTask(id1)!!
            assertFalse("uninstalled open is not success", saved1.status == TaskStatus.SUCCEEDED)
            assertTrue("no raw query in progress: $progressTexts",
                progressTexts.none { it.contains("不存在应用甲") || it.contains("打开不存在应用甲") })
            assertTrue("no raw query in saved summary/result: ${saved1.resultSummary}",
                saved1.resultSummary.orEmpty().let { !it.contains("不存在应用甲") })
            assertTrue("no raw query in task notification: ${TaskForegroundService.lastNotifiedText}",
                TaskForegroundService.lastNotifiedText.orEmpty().let { !it.contains("不存在应用甲") })
            assertTrue("no dispatch for uninstalled app: ${h.service.actions}", h.service.actions.isEmpty())

            // 2. Duplicate label: fail with generic safe message, never raw label.
            addLauncherActivity(context = app(), pkg = "com.h805.one", label = "重名应用甲")
            addLauncherActivity(context = app(), pkg = "com.h805.two", label = "重名应用甲")
            val beforeDecide = provider.decideCalls.get()
            h.service.actions.clear()
            val submit2 = h.taskEngine.submit("打开重名应用甲", TaskSource.APP)
            assertTrue("submit2=$submit2", submit2 is SubmitResult.Started)
            val id2 = (submit2 as SubmitResult.Started).taskId
            waitUntil(8_000L) { h.db.getTask(id2)?.status?.isTerminal == true }
            val saved2 = h.db.getTask(id2)!!
            assertEquals(TaskStatus.FAILED, saved2.status)
            assertEquals("ambiguous_app", saved2.errorCode)
            assertEquals(LaunchAppPolicy.AMBIGUOUS_APP_SAFE_MESSAGE, saved2.error ?: saved2.resultSummary)
            assertFalse("duplicate summary must not leak raw label",
                (saved2.resultSummary.orEmpty() + saved2.error.orEmpty()).contains("重名应用甲"))
            assertEquals("duplicate case must not fall to visual loop", beforeDecide, provider.decideCalls.get())
            assertTrue("duplicate case must not dispatch: ${h.service.actions}", h.service.actions.isEmpty())
            assertTrue("no raw query in progress after duplicate: $progressTexts",
                progressTexts.none { it.contains("重名应用甲") })

            // 3. Toggle fallback: summary/progress derive from real switch control target.
            h.service.current = defaultSnapshot(
                elements = listOf(
                    ScreenElement(
                        1, "", "", "", "id/color", "android.widget.Switch", Rect(0, 0, 300, 100),
                        clickable = true, longClickable = false, scrollable = false, editable = false,
                        checkable = true, checked = false, enabled = true, packageName = "com.android.settings",
                        labelHint = "颜色反转",
                    )
                )
            )
            h.service.actions.clear()
            progressTexts.clear()
            val submit3 = h.taskEngine.submit("打开颜色反转", TaskSource.APP)
            assertTrue("submit3=$submit3", submit3 is SubmitResult.Started)
            val id3 = (submit3 as SubmitResult.Started).taskId
            waitUntil(8_000L) { h.db.getTask(id3)?.status?.isTerminal == true }
            val saved3 = h.db.getTask(id3)!!
            assertEquals(TaskStatus.SUCCEEDED, saved3.status)
            assertEquals("已打开「颜色反转」", saved3.resultSummary)
            assertTrue("toggle must dispatch to real switch: ${h.service.actions}",
                h.service.actions.any { it.startsWith("toggle:") })
            assertTrue("toggle progress must not say raw open label: $progressTexts",
                progressTexts.none { it.contains("本地执行：打开颜色反转") })
            assertTrue("no raw query in progress after toggle: $progressTexts",
                progressTexts.none { it.contains("重名应用甲") || it.contains("不存在应用甲") })
        } finally {
            h.taskEngine.beforeProgressUpdateHook = null
        }
    }

    // ------------------------------------------------------------------
    // M8-06: unbound service destroy between starts must not clear successor gate
    // ------------------------------------------------------------------

    @Test
    fun m806UnboundServiceDestroyBetweenStartsDoesNotClearSuccessorGate() {
        TaskForegroundService.resetStateForTest()
        val context = app()
        val shadowApp = Shadows.shadowOf(context)
        shadowApp.clearStartedServices()
        TaskForegroundService.start(context, "标题A", "A运行中", ownerId = "ownerA_m806")
        val intentA = shadowApp.nextStartedService ?: error("intentA missing")
        TaskForegroundService.finish(context, "完成A", "A结束", ownerId = "ownerA_m806")
        TaskForegroundService.start(context, "标题B", "B运行中", ownerId = "ownerB_m806")
        val intentB = shadowApp.nextStartedService ?: error("intentB missing")
        TaskForegroundService.finish(context, "完成B", "B结束", ownerId = "ownerB_m806")

        // Old service instance receives stale START for A, returns before binding serviceToken.
        val oldController = Robolectric.buildService(TaskForegroundService::class.java).create()
        val oldService = oldController.get()
        oldService.onStartCommand(intentA, 0, 1)
        // Destroying the unbound old instance must not clear B's deferred stop in the gate.
        oldController.destroy()

        // B's START arrives on a new instance: it must start foreground then stop itself.
        val newController = Robolectric.buildService(TaskForegroundService::class.java).create()
        val newService = newController.get()
        newService.onStartCommand(intentB, 0, 2)
        val shadowNew = Shadows.shadowOf(newService)
        assertTrue("B deferred stop must still trigger after unbound destroy", shadowNew.isStoppedBySelf)
        newController.destroy()
    }

    // ------------------------------------------------------------------
    // M8-07: read-only wait_for readback failure never fabricates dispatch
    // ------------------------------------------------------------------

    @Test
    fun m807ReadOnlyWaitForReadbackFailureNeverClaimsDispatch() {
        // Text plan wait_for: readback failure must stay read-only perception failure.
        val h = harness(
            ScriptedProvider(
                script = listOf({ error("visual loop must not run") }),
                completeScript = listOf({
                    """{"needs_vision":false,"reason":"","steps":[{"action":"wait_for","target":"设置","timeoutMs":500}]}"""
                }),
            ),
            pause = {},
        )
        h.service.current = defaultSnapshot(
            elements = listOf(
                ScreenElement(
                    1, "设置", "", "", "id/settings", "android.widget.TextView", Rect(0, 0, 300, 100),
                    clickable = false, longClickable = false, scrollable = false, editable = false,
                    checkable = false, checked = false, enabled = true, packageName = "com.android.settings",
                )
            ),
            pageText = "设置",
        )
        h.service.captureOverride = {
            if (h.service.captureCount.get() == 3) CaptureResult.Error("readback failed")
            else CaptureResult.Ok(h.service.current)
        }
        val submit = h.taskEngine.submit("设置里等待目标出现", TaskSource.APP)
        assertTrue("submit=$submit", submit is SubmitResult.Started)
        val id = (submit as SubmitResult.Started).taskId
        waitUntil(8_000L) { h.db.getTask(id)?.status?.isTerminal == true }
        val saved = h.db.getTask(id)!!
        assertEquals(TaskStatus.FAILED, saved.status)
        assertEquals("perception_error", saved.errorCode)
        assertFalse("must not claim dispatched: ${saved.resultSummary}",
            saved.resultSummary.orEmpty().contains("已派发"))
        assertTrue("must report readback failure: ${saved.resultSummary}",
            saved.resultSummary.orEmpty().contains("回读") || saved.resultSummary.orEmpty().contains("观察"))
        assertTrue("wait_for is read-only: ${h.service.actions}", h.service.actions.isEmpty())
        assertTrue("no failed step may claim action dispatched",
            saved.steps.none { it.error.orEmpty().contains("动作已派发") })

        // External read-only wait_for: readback failure must not set uncertain-dispatched flags.
        val hExt = harness(
            ScriptedProvider(listOf({ finishDecision("不应执行") })),
            elapsedClock = { System.nanoTime() / 1_000_000L },
            pause = {},
        )
        hExt.service.current = defaultSnapshot(
            elements = listOf(
                ScreenElement(
                    1, "设置", "", "", "id/settings", "android.widget.TextView", Rect(0, 0, 300, 100),
                    clickable = false, longClickable = false, scrollable = false, editable = false,
                    checkable = false, checked = false, enabled = true, packageName = "com.android.settings",
                )
            ),
            pageText = "设置",
        )
        hExt.service.captureOverride = {
            if (hExt.service.captureCount.get() == 3) CaptureResult.Error("external readback failed")
            else CaptureResult.Ok(hExt.service.current)
        }
        val call = ModelToolCall(
            "c_wait_readonly", "wait_for",
            buildJsonObject {
                put("snapshotId", "s1")
                put("text", "设置")
                put("timeoutMs", 500)
            },
        )
        val outcome = runBlocking {
            hExt.agent.executeExternalTool(
                call = call,
                settings = hExt.settings.state.value,
                deadlineElapsedMs = 9_999_999_999L,
            )
        }
        assertTrue("observed target before failed readback stays ok: $outcome", outcome.ok)
        assertFalse("read-only wait must not report dispatched", outcome.actionDispatched)
        assertFalse("read-only wait must not report unknown dispatched side effect", outcome.actionOutcomeUnknown)
        assertTrue("message must carry readback failure: ${outcome.message}",
            outcome.message.contains("回读") || outcome.message.contains("读取"))
        assertFalse("message must not claim dispatched side effect", outcome.message.contains("已派发"))
        assertTrue("no device action may run: ${hExt.service.actions}", hExt.service.actions.isEmpty())

        // External read-only wait_for timeout: observation failure semantics, not dispatch uncertainty.
        val hTimeout = harness(
            ScriptedProvider(listOf({ finishDecision("不应执行") })),
            elapsedClock = { System.nanoTime() / 1_000_000L },
            pause = {},
        )
        hTimeout.service.current = defaultSnapshot(elements = emptyList(), pageText = "其他页面")
        val timeoutCall = ModelToolCall(
            "c_wait_timeout", "wait_for",
            buildJsonObject {
                put("snapshotId", "s1")
                put("text", "不会出现的文本")
                put("timeoutMs", 150)
            },
        )
        val timeoutOutcome = runBlocking {
            hTimeout.agent.executeExternalTool(
                call = timeoutCall,
                settings = hTimeout.settings.state.value,
                deadlineElapsedMs = 9_999_999_999L,
            )
        }
        assertFalse("timed out wait must not succeed: $timeoutOutcome", timeoutOutcome.ok)
        assertEquals("action_failed", timeoutOutcome.status)
        assertFalse("timeout must not report dispatched", timeoutOutcome.actionDispatched)
        assertFalse("timeout must not report unknown dispatched", timeoutOutcome.actionOutcomeUnknown)
        assertFalse("timeout message must not claim dispatched", timeoutOutcome.message.contains("已派发"))
    }

    // ------------------------------------------------------------------
    // Test coverage gaps: live near-deadline restore with self foreground
    // ------------------------------------------------------------------

    @Test
    fun h703LiveApprovalBeforeDeadlineRestoreCrossingDeadlineWithSelfForegroundNeverDispatches() {
        val elapsed = AtomicLong(70_000L)
        val nano = AtomicLong(7_000L)
        val h = harness(ScriptedProvider(listOf({ finishDecision() })), elapsedClock = { elapsed.get() })
        val sessions = CopyOnWriteArrayList<FakeRealtimeSession>()
        val manager = realtimeManagerForTest(h, elapsed, nano, sessions)
        try {
            assertTrue("started Live session must start", manager.start())
            val started = manager.currentSessionInfoForTest() ?: error("started session info missing")
            manager.onForegroundServiceReady(started.first)
            val frozen = 70_000L + 10 * 60 * 1000L
            h.service.current = defaultSnapshot(
                packageName = "com.demo",
                elements = listOf(
                    ScreenElement(
                        1, "发送", "", "", "id/send", "android.widget.Button", Rect(0, 0, 200, 100),
                        clickable = true, longClickable = false, scrollable = false, editable = false,
                        checkable = false, checked = false, enabled = true, packageName = "com.demo",
                    )
                ),
            )
            elapsed.set(frozen - 200L)
            val call = RealtimeToolCall(
                id = "c_restore_cross",
                name = "tap",
                arguments = buildJsonObject {
                    put("snapshotId", "A1")
                    put("elementId", 1)
                },
            )
            val batch = LiveCallCoordinator.QueuedBatch(
                sessionGeneration = started.second,
                connectionGeneration = started.third,
                sessionId = started.first,
                calls = listOf(call),
                snapshot = liveSnapshotWithButton("发送"),
            )
            val context = manager.currentToolContextForTest(batch, call.id)
            assertEquals(frozen, context.deadlineElapsedMs)
            assertFalse(context.isCancelled())

            val approvedRef = AtomicReference<Boolean?>()
            val approver = Thread({
                waitUntil(3_000L) { h.confirmation.pending.value != null }
                val pending = h.confirmation.pending.value!!
                // Confirmation dialog has brought DroidCue to the foreground before approval.
                h.service.foregroundOverride = h.context.packageName
                elapsed.set(frozen - 100L)
                approvedRef.set(
                    h.confirmation.approve(
                        instanceId = pending.instanceId,
                        requestId = call.id,
                        sessionId = started.first,
                    )
                )
            }, "live-restore-cross-approver").apply { isDaemon = true; start() }
            // Cross the deadline exactly at restore scheduling.
            h.service.beforeReturnToForegroundHook = {
                elapsed.set(frozen)
            }
            val outcome = runBlocking { manager.handleLiveToolForTest(call, context) }
            approver.join(3_000)
            assertTrue("approval before deadline must be accepted", approvedRef.get() == true)
            assertEquals("deadline crossed at restore scheduling", frozen, elapsed.get())
            assertFalse("crossing deadline must not succeed: $outcome", outcome.ok)
            assertFalse("crossing deadline must not dispatch", outcome.actionDispatched)
            assertTrue("no device action may run: ${h.service.actions}", h.service.actions.isEmpty())
            assertTrue("restore should be attempted once and guarded: ${h.service.restoreCalls}",
                h.service.restoreCalls.size == 1)
            val restore = h.service.restoreCalls.single()
            assertEquals("com.demo", restore.packageName)
            assertTrue("restore must see deadline expired at scheduling: $restore", restore.guardExpired)
            assertEquals("foreground must remain DroidCue, not restored",
                h.context.packageName, h.service.foregroundOverride)
        } finally {
            h.service.beforeReturnToForegroundHook = null
            runCatching { manager.stopByUser() }
        }
    }

    // ------------------------------------------------------------------
    // Test coverage gaps: external finish exit recheck after budget entry
    // ------------------------------------------------------------------

    @Test
    fun h704ExternalFinishCrossingDeadlineExactlyAtExitRecheckIsNotAccepted() {
        val base = 3_000_000L
        val reads = AtomicInteger(0)
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = {
                // Reads 1..2: budget construction + entry expiry check (not expired).
                // Read 3+: finish branch exit recheck (crossed deadline).
                if (reads.incrementAndGet() <= 2) base else base + 500L
            },
            pause = {},
        )
        val outcome = runBlocking {
            h.agent.executeExternalTool(
                call = ModelToolCall(
                    "c_finish_exit_late", "finish",
                    buildJsonObject { put("summary", "完成") },
                ),
                settings = h.settings.state.value,
                deadlineElapsedMs = base + 100L,
            )
        }
        assertFalse("late exit recheck must not succeed: $outcome", outcome.ok)
        assertEquals("timeout", outcome.status)
        assertTrue("must come from finish exit recheck: ${outcome.message}",
            outcome.message.contains("未接受完成结果"))
        assertFalse("must not carry success text: ${outcome.message}", outcome.message.contains("已完成"))
    }

    // ------------------------------------------------------------------
    // Helper fixtures
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // v0.15.13 residuals: H10-02 schedule/cancel barrier, M10-02 intent/startup,
    // M10-03 unified receipts, M10-05 STARTING TTL stateFor
    // ------------------------------------------------------------------

    @Test
    fun h1002ResidualSchedulePausedBeforeWriteAfterClearRebuildsNoTriggerAlarmOrNotification() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearListener { scheduler.resetAfterDataCleared() }
        clearScheduledPrefs(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val shadowAlarm = Shadows.shadowOf(alarmManager)
        val now = System.currentTimeMillis()
        val wf = WorkflowDefinition(
            id = "wf_h1002_sched", name = "调度屏障流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        scheduler.beforeScheduleWriteHook = {
            if (Thread.currentThread().name == "schedule-h1002-stale") {
                paused.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("schedule hook timeout")
            }
        }
        val worker = Thread({
            scheduler.schedule(wf, now = System.currentTimeMillis())
        }, "schedule-h1002-stale").apply { isDaemon = true; start() }
        try {
            assertTrue("schedule must pause after freezing epoch", paused.await(3, TimeUnit.SECONDS))
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            release.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            assertTrue("stale schedule must not recreate trigger plan",
                SharedPrefsScheduledTriggerPersistence(context).snapshot().isEmpty())
            assertTrue("stale schedule must not re-arm alarms: ${shadowAlarm.scheduledAlarms}",
                shadowAlarm.scheduledAlarms.isEmpty())
            assertTrue("stale schedule must not recreate retry credential",
                SharedPrefsScheduledRetryPersistence(context).snapshot().isEmpty())
            assertNull("stale schedule must not rebuild retry notification",
                Shadows.shadowOf(nm).getNotification(
                    WorkflowMissedRunPolicy.notificationTag(wf.id),
                    WorkflowMissedRunPolicy.notificationId(wf.id),
                ))
            // Normal schedule/cancel in the new generation must not regress.
            scheduler.beforeScheduleWriteHook = null
            h.db.saveWorkflow(wf)
            scheduler.schedule(wf, now = System.currentTimeMillis())
            val instance = SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id]
            assertNotNull("normal schedule must record trigger instance", instance)
            assertEquals("normal schedule must arm exactly one alarm", 1, shadowAlarm.scheduledAlarms.size)
            scheduler.cancel(wf.id)
            assertTrue("normal cancel must clear trigger plan",
                SharedPrefsScheduledTriggerPersistence(context).snapshot().isEmpty())
            assertTrue("normal cancel must remove alarm", shadowAlarm.scheduledAlarms.isEmpty())
        } finally {
            scheduler.beforeScheduleWriteHook = null
            release.countDown()
            worker.join(2_000)
            clearScheduledPrefs(context)
        }
    }

    @Test
    fun h1002ResidualCancelPausedBeforeClearAfterClearLeavesNothingRebuiltOrResurrected() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearListener { scheduler.resetAfterDataCleared() }
        clearScheduledPrefs(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val shadowAlarm = Shadows.shadowOf(alarmManager)
        val now = System.currentTimeMillis()
        val wf = WorkflowDefinition(
            id = "wf_h1002_cancel", name = "取消屏障流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        scheduler.schedule(wf, now = now)
        val instance = SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id]
            ?: error("scheduled instance missing")
        scheduler.postNotExecuted(
            workflow = wf,
            scheduledAt = instance.scheduledAt,
            triggerToken = instance.token,
            reason = "测试旧代次通知",
            kind = ScheduledRetryPolicy.KIND_MISSED,
            autoDisabledOnce = false,
        )
        assertNotNull("retry credential must exist before clear",
            SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
        assertNotNull("retry notification must exist before clear",
            Shadows.shadowOf(nm).getNotification(
                WorkflowMissedRunPolicy.notificationTag(wf.id),
                WorkflowMissedRunPolicy.notificationId(wf.id),
            ))
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        scheduler.beforeCancelWriteHook = {
            if (Thread.currentThread().name == "cancel-h1002-stale") {
                paused.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("cancel hook timeout")
            }
        }
        val worker = Thread({
            scheduler.cancel(wf.id)
        }, "cancel-h1002-stale").apply { isDaemon = true; start() }
        try {
            assertTrue("cancel must pause after freezing epoch", paused.await(3, TimeUnit.SECONDS))
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            assertTrue("clear listener must clear trigger plan",
                SharedPrefsScheduledTriggerPersistence(context).snapshot().isEmpty())
            assertTrue("clear listener must clear retry credential",
                SharedPrefsScheduledRetryPersistence(context).snapshot().isEmpty())
            assertNull("clear listener must clear retry notification",
                Shadows.shadowOf(nm).getNotification(
                    WorkflowMissedRunPolicy.notificationTag(wf.id),
                    WorkflowMissedRunPolicy.notificationId(wf.id),
                ))
            assertTrue("clear listener must remove alarms", shadowAlarm.scheduledAlarms.isEmpty())

            // New-generation schedule/retry state must survive the resumed stale cancel.
            val freshNow = System.currentTimeMillis()
            val freshTrigger = ScheduledTriggerInstance(
                workflowId = wf.id,
                scheduledAt = freshNow + 3_600_000L,
                token = "trg_fresh_h1002",
                workflowVersion = wf.version,
                workflowUpdatedAt = wf.updatedAt,
            )
            SharedPrefsScheduledTriggerPersistence(context).write(freshTrigger)
            val freshCredential = ScheduledRetryCredential(
                workflowId = wf.id,
                workflowName = wf.name,
                scheduledAt = freshTrigger.scheduledAt,
                triggerToken = freshTrigger.token,
                workflowVersion = wf.version,
                workflowUpdatedAt = wf.updatedAt,
                kind = ScheduledRetryPolicy.KIND_MISSED,
                autoDisabledOnce = false,
                createdAt = freshNow,
            )
            SharedPrefsScheduledRetryPersistence(context).write(freshCredential)
            NotificationHelper.postScheduledRunNotExecuted(context, freshCredential, "新代次通知")

            release.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            assertEquals("stale cancel must not clear new-generation trigger plan",
                freshTrigger, SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id])
            assertEquals("stale cancel must not clear new-generation retry credential",
                freshCredential, SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
            assertNotNull("stale cancel must not clear new-generation retry notification",
                Shadows.shadowOf(nm).getNotification(
                    WorkflowMissedRunPolicy.notificationTag(wf.id),
                    WorkflowMissedRunPolicy.notificationId(wf.id),
                ))
            assertTrue("stale cancel must not rebuild alarms: ${shadowAlarm.scheduledAlarms}",
                shadowAlarm.scheduledAlarms.isEmpty())

            // Normal schedule + retry notification + cancel cleanup still works in the new generation.
            scheduler.beforeCancelWriteHook = null
            h.db.saveWorkflow(wf)
            scheduler.schedule(wf, now = System.currentTimeMillis())
            val fresh = SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id]
                ?: error("fresh trigger missing")
            scheduler.postNotExecuted(
                workflow = wf,
                scheduledAt = fresh.scheduledAt,
                triggerToken = fresh.token,
                reason = "测试新代次通知",
                kind = ScheduledRetryPolicy.KIND_MISSED,
                autoDisabledOnce = false,
            )
            assertNotNull("fresh retry credential must exist",
                SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
            assertNotNull("fresh retry notification must exist",
                Shadows.shadowOf(nm).getNotification(
                    WorkflowMissedRunPolicy.notificationTag(wf.id),
                    WorkflowMissedRunPolicy.notificationId(wf.id),
                ))
            scheduler.cancel(wf.id)
            assertTrue("normal cancel clears trigger",
                SharedPrefsScheduledTriggerPersistence(context).snapshot().isEmpty())
            assertTrue("normal cancel clears retry credential",
                SharedPrefsScheduledRetryPersistence(context).snapshot().isEmpty())
            assertNull("normal cancel clears retry notification",
                Shadows.shadowOf(nm).getNotification(
                    WorkflowMissedRunPolicy.notificationTag(wf.id),
                    WorkflowMissedRunPolicy.notificationId(wf.id),
                ))
            assertTrue("normal cancel removes alarms", shadowAlarm.scheduledAlarms.isEmpty())
        } finally {
            scheduler.beforeCancelWriteHook = null
            release.countDown()
            worker.join(2_000)
            clearScheduledPrefs(context)
        }
    }

    @Test
    fun m1002ResidualCompensationIntentPersistFailureFailsClosedWithoutDestructiveCleanup() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_m1002_intent_fail", name = "补偿意图持久化失败流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val key = "K_m1002_intent_fail"
        val atAdmission = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == "submit-m1002-intent-fail") {
                atAdmission.countDown()
                if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("admission hook timeout")
            }
        }
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val receiptRef = AtomicReference<String?>()
        val worker = Thread({
            receiptRef.set(h.mcpServer.runTaskForTest(args, "client-m1002-intent-fail"))
        }, "submit-m1002-intent-fail").apply { isDaemon = true; start() }
        try {
            assertTrue("admission must pause before row save", atAdmission.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
            assertTrue("cancel accepted while pending", h.taskEngine.cancelTaskById(externalId, "mcp_stop"))
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_comp_insert_m1002 BEFORE INSERT ON task_compensations " +
                    "BEGIN SELECT RAISE(ABORT, 'compensation intent write failed'); END",
            )
            releaseAdmission.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            val body = mcpPayload(receiptRef.get().orEmpty())
            assertCompensationReceiptFields(body, externalId, "intent-persist-first", "mcp_stop")
            val summary = body["result"]?.jsonObject?.get("summary")?.jsonPrimitive?.contentOrNull.orEmpty()
            assertTrue("summary must name intent persistence failure: $summary",
                summary.contains("补偿意图持久化失败"))

            // H19-05: the pre-INSERT cancel already confirmed the CANCELLED placeholder fact; the
            // resumed admission must not overwrite it with RUNNING or delete its alias/idempotency
            // identity when the post-cancel cleanup intent write fails.
            val internalId = h.db.getMcpTaskInternalId(externalId) ?: error("alias must remain intact")
            val row = h.db.getTask(internalId) ?: error("task row must remain intact")
            assertEquals("confirmed cancelled placeholder must not be overwritten", TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertNull("confirmed fact releases idempotency internal binding",
                h.db.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            assertTrue("no intent row can exist", h.db.loadTaskCompensations().isEmpty())
            val pending = h.taskEngine.statusFor(externalId)
            assertNotNull("fail-closed ticket must stay queryable", pending)
            assertEquals("failed", pending?.status)
            assertEquals("persistence_unavailable", pending?.errorCode)
            assertEquals("mcp_stop", pending?.cancelReason)
            assertTrue(pending?.compensationPending == true)
            assertFalse("temporary compensation state must not be terminal", pending?.terminal == true)

            // stop_task shares the same compensation receipt structure while pending.
            val stopBody = mcpPayload(h.mcpServer.stopTaskForTest(externalId))
            assertCompensationReceiptFields(stopBody, externalId, "intent-persist-stop", "mcp_stop")
            assertEquals("false", stopBody["cancel_accepted"]?.jsonPrimitive?.contentOrNull)
            assertEquals("false", stopBody["terminal"]?.jsonPrimitive?.contentOrNull)
            val getBody = mcpPayload(h.mcpServer.getTaskForTest(externalId, waitSeconds = 0))
            assertCompensationReceiptFields(getBody, externalId, "intent-persist-get", "mcp_stop")
            val stopResult = stopBody["result"]?.jsonObject ?: error("stop missing result: $stopBody")
            val getResult = getBody["result"]?.jsonObject ?: error("get missing result: $getBody")
            listOf("summary", "error_code", "cancel_reason", "compensation_pending").forEach { field ->
                assertEquals("stop_task($field) must match get_task",
                    getResult[field]?.jsonPrimitive?.contentOrNull,
                    stopResult[field]?.jsonPrimitive?.contentOrNull)
            }

            // Once SQLite is writable again the persisted intent is written first, then cleanup
            // completes to the real CANCELLED terminal fact.
            h.db.writableDatabase.execSQL("DROP TRIGGER fail_comp_insert_m1002")
            waitUntil(5_000L) { h.taskEngine.statusFor(externalId)?.status == "cancelled" }
            val finalStatus = h.taskEngine.statusFor(externalId)
            assertEquals("cancelled", finalStatus?.status)
            assertEquals("mcp_stop", finalStatus?.cancelReason)
            assertTrue(finalStatus?.terminal == true)
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(internalId)?.status)
            assertEquals("mcp_stop", h.db.getTask(internalId)?.cancelReason)
            assertEquals("alias preserved", internalId, h.db.getMcpTaskInternalId(externalId))
            assertNull("idempotency binding cleared",
                h.db.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            assertTrue("compensation intent removed after completion", h.db.loadTaskCompensations().isEmpty())
            val finalStop = mcpPayload(h.mcpServer.stopTaskForTest(externalId))
            assertEquals("cancelled", finalStop["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop",
                finalStop["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            val reuse = mcpPayload(h.mcpServer.runTaskForTest(args, "client-m1002-intent-fail-reuse"))
            assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, reuse["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop", reuse["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            assertEquals(0, h.provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_insert_m1002") }
            releaseAdmission.countDown()
            worker.join(2_000)
        }
    }

    @Test
    fun m1002ResidualFinalizeCancelCrashWindowRecoversToCancelledOnRestart() {
        val context = app()
        val wf = WorkflowDefinition(
            id = "wf_m1002_crash_ok", name = "取消崩溃窗口流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        val key = "K_m1002_crash_ok"
        val externalId = "t_m1002_crash_ok"
        val (db, internalId) = prepareFinalizeCancelCrashState(
            wf, key, externalId, "submit-m1002-crash-ok",
        )
        db.close()
        val db2 = AppDatabase(context)
        val h2 = harness(
            ScriptedProvider(listOf({ finishDecision("重启不应执行") })),
            database = db2,
        )
        try {
            val row = db2.getTask(internalId) ?: error("cancelled row missing")
            assertEquals("FINALIZE_CANCEL must close RUNNING row to CANCELLED",
                TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertFalse("row must not be rewritten as interrupted FAILED", row.errorCode == "interrupted")
            assertEquals("alias preserved through cancel finalize",
                internalId, db2.getMcpTaskInternalId(externalId))
            assertNull("idempotency internal binding cleared",
                db2.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            assertTrue("compensation intent removed after recovery", db2.loadTaskCompensations().isEmpty())
            val status = h2.taskEngine.statusFor(externalId)
            assertNotNull(status)
            assertEquals("cancelled", status?.status)
            assertEquals("mcp_stop", status?.cancelReason)
            assertTrue(status?.terminal == true)
            assertFalse("completed compensation must not stay pending",
                status?.compensationPending == true)

            val stopBody = mcpPayload(h2.mcpServer.stopTaskForTest(externalId))
            assertEquals("false", stopBody["cancel_accepted"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, stopBody["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals("cancelled", stopBody["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("true", stopBody["terminal"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop",
                stopBody["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            assertNull("completed stop_task must not report compensation_pending",
                stopBody["result"]?.jsonObject?.get("compensation_pending"))

            val args = buildJsonObject {
                put("instruction", "执行 ${wf.name}")
                put("idempotency_key", key)
                put("on_busy", "reject")
            }
            val reuse = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1002-crash-reuse"))
            assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, reuse["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop", reuse["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            assertEquals(0, h2.provider.decideCalls.get())
            assertTrue(h2.service.actions.isEmpty())
        } finally {
            runCatching { db2.close() }
        }
    }

    @Test
    fun m1002ResidualFinalizeCancelCompensationFailureSkipsRecoveryAndStaysFailClosed() {
        val context = app()
        val wf = WorkflowDefinition(
            id = "wf_m1002_crash_fail", name = "取消补偿失败重启流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        val key = "K_m1002_crash_fail"
        val externalId = "t_m1002_crash_fail"
        val (db, internalId) = prepareFinalizeCancelCrashState(
            wf, key, externalId, "submit-m1002-crash-fail",
        )
        db.close()
        val db2 = AppDatabase(context)
        db2.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_cancel_m1002 BEFORE UPDATE ON tasks " +
                "WHEN NEW.status = 'cancelled' " +
                "BEGIN SELECT RAISE(ABORT, 'cancel update failed'); END",
        )
        val h2 = harness(
            ScriptedProvider(listOf({ finishDecision("重启不应执行") })),
            database = db2,
        )
        try {
            val row = db2.getTask(internalId) ?: error("task row missing after restart")
            assertEquals("startup recovery must skip FINALIZE_CANCEL task row", TaskStatus.RUNNING, row.status)
            assertNull("row must not be marked interrupted", row.errorCode)
            assertTrue("durable intent survives failed startup compensation",
                db2.loadTaskCompensations().any { it.internalId == internalId && it.mode == "FINALIZE_CANCEL" })
            assertEquals("alias preserved", internalId, db2.getMcpTaskInternalId(externalId))

            val pending = h2.taskEngine.statusFor(externalId)
            assertNotNull("fail-closed compensation ticket must be queryable", pending)
            assertEquals("failed", pending?.status)
            assertEquals("persistence_unavailable", pending?.errorCode)
            assertEquals("mcp_stop", pending?.cancelReason)
            assertTrue(pending?.compensationPending == true)
            assertFalse("temporary compensation state must not be terminal", pending?.terminal == true)

            // M10-03: restart + compensation-pending stop_task receipt matches get_task fields.
            val stopBody = mcpPayload(h2.mcpServer.stopTaskForTest(externalId))
            assertCompensationReceiptFields(stopBody, externalId, "restart-compensation-stop", "mcp_stop")
            assertEquals("false", stopBody["cancel_accepted"]?.jsonPrimitive?.contentOrNull)
            assertEquals("false", stopBody["terminal"]?.jsonPrimitive?.contentOrNull)
            val getBody = mcpPayload(h2.mcpServer.getTaskForTest(externalId, waitSeconds = 0))
            assertCompensationReceiptFields(getBody, externalId, "restart-compensation-get", "mcp_stop")
            val stopResult = stopBody["result"]?.jsonObject ?: error("stop missing result: $stopBody")
            val getResult = getBody["result"]?.jsonObject ?: error("get missing result: $getBody")
            listOf("summary", "error_code", "cancel_reason", "compensation_pending").forEach { field ->
                assertEquals("restart stop_task($field) must match get_task",
                    getResult[field]?.jsonPrimitive?.contentOrNull,
                    stopResult[field]?.jsonPrimitive?.contentOrNull)
            }
            assertEquals(0, h2.provider.decideCalls.get())
            assertTrue(h2.service.actions.isEmpty())

            db2.writableDatabase.execSQL("DROP TRIGGER fail_task_cancel_m1002")
            waitUntil(5_000L) { h2.taskEngine.statusFor(externalId)?.status == "cancelled" }
            val finalStatus = h2.taskEngine.statusFor(externalId)
            assertEquals("cancelled", finalStatus?.status)
            assertEquals("mcp_stop", finalStatus?.cancelReason)
            assertTrue(finalStatus?.terminal == true)
            assertEquals(TaskStatus.CANCELLED, db2.getTask(internalId)?.status)
            assertEquals("mcp_stop", db2.getTask(internalId)?.cancelReason)
            assertEquals("alias preserved", internalId, db2.getMcpTaskInternalId(externalId))
            assertNull("idempotency binding cleared",
                db2.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            assertTrue("compensation intent removed after completion", db2.loadTaskCompensations().isEmpty())
            assertEquals(0, h2.provider.decideCalls.get())
            assertTrue(h2.service.actions.isEmpty())
        } finally {
            runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_cancel_m1002") }
            runCatching { db2.close() }
        }
    }

    @Test
    fun m1005ResidualCancelledStartingTicketExpiredTtlNeverReportsStarting() {
        var now = 10_000L
        val queue = McpTaskQueue(terminalTtlMs = 1_000L, clock = { now })
        val a = QueuedMcpTask(id = "A", instruction = "a", submittedAt = 1L)
        assertNotNull("initial enqueue", queue.enqueue(a, limit = 1))
        assertEquals("A", queue.takeNextForStart { true }?.id)
        val live = queue.stateFor("A") as? McpQueueState.Queued ?: error("live STARTING state missing")
        assertTrue("live STARTING must report starting=true", live.starting)
        assertEquals(1, queue.size())
        assertEquals("A", queue.startingTaskId())
        assertFalse(queue.isEmpty())

        assertTrue(queue.cancelQueued("A", "mcp_stop", "cancelled"))
        val terminal = queue.stateFor("A") as? McpQueueState.Terminal
            ?: error("cancelled STARTING must report terminal while within TTL")
        assertEquals(QueuedMcpTaskOutcome.CANCELLED, terminal.terminal.outcome)
        assertEquals("mcp_stop", terminal.terminal.cancelReason)
        assertTrue(queue.isEmpty())
        assertEquals(0, queue.size())
        assertTrue(queue.snapshot().isEmpty())
        assertNull(queue.head())
        assertNull(queue.startingTaskId())

        now += 500L
        val stillTerminal = queue.stateFor("A") as? McpQueueState.Terminal
            ?: error("terminal record must stay queryable within TTL")
        assertEquals(QueuedMcpTaskOutcome.CANCELLED, stillTerminal.terminal.outcome)

        now += 1_000L
        assertNull("expired cancelled STARTING ticket must never report starting=true",
            queue.stateFor("A"))
        assertTrue(queue.isEmpty())
        assertEquals(0, queue.size())
        assertTrue(queue.snapshot().isEmpty())
        assertNull(queue.head())
        assertNull(queue.startingTaskId())
        assertFalse("late completeStart still validated after terminal TTL",
            queue.completeStart(a, McpQueueStart.Started("A")))
        assertTrue("late completeStart must not create live work", queue.isEmpty())
        assertEquals(0, queue.size())
        assertNull("late completeStart must not rebuild pruned CANCELLED terminal",
            queue.stateFor("A"))
        assertTrue(queue.snapshot().isEmpty())
        assertNull(queue.startingTaskId())
        assertTrue(queue.head() == null)

        // Normal uncancelled STARTING inside TTL is unchanged.
        var now2 = 20_000L
        val normal = McpTaskQueue(terminalTtlMs = 1_000L, clock = { now2 })
        val b = QueuedMcpTask(id = "B", instruction = "b", submittedAt = 2L)
        assertNotNull(normal.enqueue(b, limit = 1))
        assertEquals("B", normal.takeNextForStart { true }?.id)
        now2 += 500L
        val normalState = normal.stateFor("B") as? McpQueueState.Queued
            ?: error("live STARTING must stay queryable within TTL")
        assertTrue(normalState.starting)
        assertEquals(1, normal.size())
        assertFalse(normal.isEmpty())
        assertEquals("B", normal.startingTaskId())
        assertEquals(listOf(b), normal.snapshot())
        assertTrue("normal STARTING commits", normal.completeStart(b, McpQueueStart.Started("B")))
        assertTrue(normal.isEmpty())
    }

    // ------------------------------------------------------------------
    // v0.15.14: H12-01/H12-02, M12-01..M12-04 and residual test gaps
    // ------------------------------------------------------------------

    private class ToggleThrowingAliasStore(
        private val delegate: McpTaskAliasStore,
    ) : McpTaskAliasStore {
        @Volatile var failResolve: Boolean = false
        override fun saveAlias(externalId: String, internalId: String, updatedAt: Long) =
            delegate.saveAlias(externalId, internalId, updatedAt)
        override fun resolveInternalId(externalId: String): String? {
            if (failResolve) throw IllegalStateException("SQLite alias read failed")
            return delegate.resolveInternalId(externalId)
        }
        override fun resolveExternalId(internalId: String): String? {
            if (failResolve) throw IllegalStateException("SQLite alias reverse read failed")
            return delegate.resolveExternalId(internalId)
        }
        override fun deleteAlias(externalId: String) = delegate.deleteAlias(externalId)
        override fun clear() = delegate.clear()
    }

    @Test
    fun h1201SnapshotRefreshAcrossClearDiscardsStaleListAndRejectsOldOperations() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        val wf = WorkflowDefinition(
            id = "wf_h1201_snapshot",
            name = "快照竞态流程",
            enabled = true,
            trigger = Trigger(
                type = "schedule",
                kind = "once",
                atMillis = System.currentTimeMillis() + 3_600_000L,
            ),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        clearScheduledPrefs(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val shadowAlarm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
        val snapScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += snapScope
        val snapshots = UiDataSnapshots(h.db, h.taskEngine, snapScope)
        runBlocking { snapshots.refresh().join() }
        val oldEpoch = h.taskEngine.currentDataEpoch()
        assertEquals(oldEpoch, snapshots.workflows.value.epoch)
        assertEquals(listOf(wf.id), snapshots.workflows.value.workflows.map { it.id })
        assertEquals(oldEpoch, snapshots.history.value.epoch)
        val oldSnapshot: WorkflowsSnapshot = snapshots.workflows.value

        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        snapshots.beforePublishHook = { epoch ->
            if (epoch == oldEpoch) {
                paused.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("snapshot publish hook timeout")
            }
        }
        val jobA = snapshots.refresh()
        try {
            assertTrue("old refresh must pause before publish", paused.await(3, TimeUnit.SECONDS))
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            val newEpoch = h.taskEngine.currentDataEpoch()
            assertTrue("clear must advance data epoch", newEpoch > oldEpoch)
            snapshots.beforePublishHook = null
            runBlocking { snapshots.refresh().join() }
            assertEquals("new refresh must publish new epoch", newEpoch, snapshots.workflows.value.epoch)
            assertTrue("new refresh must publish empty workflows", snapshots.workflows.value.workflows.isEmpty())
            assertEquals(newEpoch, snapshots.history.value.epoch)
            assertTrue(snapshots.history.value.items.isEmpty())

            release.countDown()
            runBlocking { jobA.join() }
            assertTrue("stale refresh must not republish old workflow list",
                snapshots.workflows.value.workflows.isEmpty())
            assertEquals(newEpoch, snapshots.workflows.value.epoch)
            assertTrue("stale history refresh must be discarded",
                snapshots.history.value.items.isEmpty())

            val oldWorkflow = oldSnapshot.workflows.single()
            val oldRun = h.runner.run(oldWorkflow, dataEpoch = oldSnapshot.epoch)
            assertTrue("old snapshot manual run must be rejected as cleared: $oldRun",
                oldRun is RunStart.Error && oldRun.code == "data_cleared")
            assertFalse("old snapshot save/enable must fail closed",
                WorkflowUiActions.saveWorkflow(
                    h.taskEngine, h.db, scheduler, oldWorkflow.copy(enabled = true),
                    oldSnapshot.epoch, schedule = true,
                ).saved)
            assertFalse("old snapshot delete must fail closed",
                WorkflowUiActions.deleteWorkflow(
                    h.taskEngine, h.db, scheduler, wf.id, oldSnapshot.epoch,
                ))
            assertFalse("old snapshot schedule must reject stale epoch",
                scheduler.schedule(oldWorkflow, dataEpoch = oldSnapshot.epoch))
            assertNull("old workflow must not be written back", h.db.getWorkflow(wf.id))
            assertTrue("no schedule/alarm may be created",
                SharedPrefsScheduledTriggerPersistence(context).snapshot().isEmpty() &&
                    shadowAlarm.scheduledAlarms.isEmpty())
            assertEquals(0, h.provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())
            assertNull(h.runner.current.value)
        } finally {
            snapshots.beforePublishHook = null
            release.countDown()
            runCatching { runBlocking { jobA.join() } }
        }
    }

    @Test
    fun h1202CompensationLoadFailureIsRetryableAndProtectsFinalizeCancelRow() {
        val context = app()
        val wf = WorkflowDefinition(
            id = "wf_h1202_load_fail",
            name = "补偿加载失败流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        val key = "K_h1202_load_fail"
        val externalId = "t_h1202_load_fail"
        val (db, internalId) = prepareFinalizeCancelCrashState(
            wf, key, externalId, "submit-h1202-load-fail",
        )
        db.close()
        val db2 = AppDatabase(context)
        try {
            db2.writableDatabase.execSQL(
                "ALTER TABLE task_compensations RENAME TO task_compensations_offline",
            )
            val h2 = harness(
                ScriptedProvider(listOf({ finishDecision("重启不应执行") })),
                database = db2,
            )
            assertNotNull("failed compensation load must keep startup recovery unavailable",
                h2.taskEngine.startupRecoveryUnavailable())
            assertNull("failed load must not be treated as empty compensation table",
                h2.taskEngine.statusFor(externalId))
            val row = db2.getTask(internalId) ?: error("task row missing")
            assertEquals("RUNNING row must not be rewritten as interrupted FAILED while load fails",
                TaskStatus.RUNNING, row.status)
            assertNull("row must not get interrupted errorCode", row.errorCode)

            db2.writableDatabase.execSQL(
                "ALTER TABLE task_compensations_offline RENAME TO task_compensations",
            )
            val status = h2.taskEngine.statusFor(externalId)
                ?: error("retry after table recovery must resolve status")
            assertEquals("cancelled", status.status)
            assertEquals("mcp_stop", status.cancelReason)
            assertTrue(status.terminal)
            assertFalse("completed compensation must not stay pending", status.compensationPending)
            val recovered = db2.getTask(internalId) ?: error("recovered row missing")
            assertEquals(TaskStatus.CANCELLED, recovered.status)
            assertEquals("mcp_stop", recovered.cancelReason)
            assertNull("row must not be interrupted FAILED", recovered.errorCode?.takeIf { it == "interrupted" })
            assertTrue("compensation intent removed", db2.loadTaskCompensations().isEmpty())
            assertEquals("alias preserved", internalId, db2.getMcpTaskInternalId(externalId))
            assertNull("idempotency binding cleared",
                db2.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            assertEquals(0, h2.provider.decideCalls.get())
            assertTrue(h2.service.actions.isEmpty())
        } finally {
            runCatching { db2.writableDatabase.execSQL("ALTER TABLE task_compensations_offline RENAME TO task_compensations") }
            runCatching { db2.close() }
        }
    }

    @Test
    fun h1202CorruptCompensationPayloadProtectsRowAndClosesWithRowCancelSource() {
        val context = app()
        val wf = WorkflowDefinition(
            id = "wf_h1202_corrupt",
            name = "补偿载荷损坏流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        val key = "K_h1202_corrupt"
        val externalId = "t_h1202_corrupt"
        val (db, internalId) = prepareFinalizeCancelCrashState(
            wf, key, externalId, "submit-h1202-corrupt",
        )
        db.writableDatabase.execSQL(
            "UPDATE tasks SET cancel_reason = ? WHERE id = ?",
            arrayOf("mcp_stop", internalId),
        )
        db.writableDatabase.execSQL(
            "UPDATE task_compensations SET payload_json = ? WHERE internal_id = ?",
            arrayOf("{corrupt-json", internalId),
        )
        val loaded = db.loadTaskCompensations()
        assertEquals("corrupt row must not be silently dropped", 1, loaded.size)
        assertTrue("corrupt row must be marked", loaded.single().payloadCorrupt)
        assertEquals("protected internal id must be preserved", internalId, loaded.single().internalId)
        db.close()

        val db2 = AppDatabase(context)
        val h2 = harness(
            ScriptedProvider(listOf({ finishDecision("重启不应执行") })),
            database = db2,
        )
        try {
            val status = h2.taskEngine.statusFor(externalId)
                ?: error("corrupt compensation must still resolve")
            assertEquals("cancelled", status.status)
            assertEquals("mcp_stop", status.cancelReason)
            assertTrue(status.terminal)
            val row = db2.getTask(internalId) ?: error("protected row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertTrue("row must not be interrupted FAILED", row.errorCode != "interrupted")
            assertTrue("repaired compensation intent removed", db2.loadTaskCompensations().isEmpty())
            assertEquals("alias preserved", internalId, db2.getMcpTaskInternalId(externalId))
            assertNull("idempotency binding cleared",
                db2.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            assertEquals(0, h2.provider.decideCalls.get())
            assertTrue(h2.service.actions.isEmpty())
        } finally {
            runCatching { db2.close() }
        }
    }

    @Test
    fun m1201ClearFreezeRevokesOldAlarmAndPreservesNewEpochPlan() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearListener { scheduler.resetAfterDataCleared() }
        clearScheduledPrefs(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val shadowAlarm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
        val now = System.currentTimeMillis()
        val wfOld = WorkflowDefinition(
            id = "wf_m1201_old",
            name = "旧闹钟流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wfOld)
        scheduler.schedule(wfOld, now = now)
        assertNotNull("old trigger plan exists",
            SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfOld.id])
        assertEquals("old alarm armed", 1, shadowAlarm.scheduledAlarms.size)

        val atListeners = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.taskEngine.beforeDataClearListenersHook = {
            if (Thread.currentThread().name == "clear-m1201") {
                atListeners.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("clear listener hook timeout")
            }
        }
        val clearThread = Thread({
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
        }, "clear-m1201").apply { isDaemon = true; start() }
        var scheduleThread: Thread? = null
        var workerThread: Thread? = null
        val scheduleResult = AtomicReference<Boolean?>()
        val workerResult = AtomicReference<Any?>()
        try {
            assertTrue("clear must pause before listeners", atListeners.await(3, TimeUnit.SECONDS))
            val newEpoch = h.taskEngine.currentDataEpoch()
            val wfNew = WorkflowDefinition(
                id = "wf_m1201_new",
                name = "新代次流程",
                enabled = true,
                trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 7_200_000L),
                steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
            )
            h.db.saveWorkflow(wfNew)
            scheduleThread = Thread({
                scheduleResult.set(scheduler.schedule(wfNew, now = now + 10, dataEpoch = newEpoch))
            }, "schedule-m1201").apply { isDaemon = true; start() }
            workerThread = Thread({
                workerResult.set(WorkflowMissedRunWorker.runMissedCheck(scheduler))
            }, "worker-m1201").apply { isDaemon = true; start() }
            Thread.sleep(150)
            assertTrue("new schedule must wait for clear cleanup freeze", scheduleThread.isAlive)
            assertTrue("new worker inspection must wait for clear cleanup freeze", workerThread.isAlive)

            release.countDown()
            clearThread.join(5_000)
            scheduleThread.join(5_000)
            workerThread.join(5_000)
            assertFalse(clearThread.isAlive)
            assertFalse(scheduleThread.isAlive)
            assertFalse(workerThread.isAlive)
            assertEquals(true, scheduleResult.get())
            assertNotNull(workerResult.get())

            val snapshot = SharedPrefsScheduledTriggerPersistence(context).snapshot()
            assertNull("old trigger plan must be revoked", snapshot[wfOld.id])
            val fresh = snapshot[wfNew.id] ?: error("new epoch trigger plan missing")
            assertEquals(wfNew.version, fresh.workflowVersion)
            assertEquals(wfNew.trigger.atMillis, fresh.scheduledAt)
            assertEquals("only new alarm must remain armed", 1, shadowAlarm.scheduledAlarms.size)
            assertNull("old retry credential must not be recreated",
                SharedPrefsScheduledRetryPersistence(context).snapshot()[wfOld.id])
            assertNull("old retry notification must not exist",
                Shadows.shadowOf(nm).getNotification(
                    WorkflowMissedRunPolicy.notificationTag(wfOld.id),
                    WorkflowMissedRunPolicy.notificationId(wfOld.id),
                ))
        } finally {
            h.taskEngine.beforeDataClearListenersHook = null
            release.countDown()
            clearThread.join(2_000)
            scheduleThread?.join(2_000)
            workerThread?.join(2_000)
            clearScheduledPrefs(context)
        }
    }

    @Test
    fun h1002RealNewGenerationScheduleAndCancelInterleaveWithPausedOldSnapshot() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearListener { scheduler.resetAfterDataCleared() }
        clearScheduledPrefs(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val shadowAlarm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
        val now = System.currentTimeMillis()
        val oldAt = now + 3_600_000L
        val oldWf = WorkflowDefinition(
            id = "wf_h1002_real",
            name = "真实调度交错流程",
            version = 1,
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = oldAt),
            updatedAt = now,
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(oldWf)
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        scheduler.beforeScheduleWriteHook = {
            if (Thread.currentThread().name == "old-schedule-h1002") {
                paused.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("old schedule hook timeout")
            }
        }
        val oldResult = AtomicReference<Boolean?>()
        val oldThread = Thread({
            oldResult.set(scheduler.schedule(oldWf, now = now))
        }, "old-schedule-h1002").apply { isDaemon = true; start() }
        try {
            assertTrue("old schedule must pause before writes", paused.await(3, TimeUnit.SECONDS))
            val oldEpoch = h.taskEngine.currentDataEpoch()
            h.mcpServer.clearAllState()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            val newEpoch = h.taskEngine.currentDataEpoch()
            assertTrue(newEpoch > oldEpoch)
            assertFalse("old snapshot epoch must not schedule into new generation",
                scheduler.schedule(oldWf, now = now, dataEpoch = oldEpoch))

            val newAt = now + 7_200_000L
            val newWf = oldWf.copy(
                version = 2,
                trigger = Trigger(type = "schedule", kind = "once", atMillis = newAt),
                updatedAt = now + 1,
            )
            h.db.saveWorkflow(newWf)
            assertTrue("real new-generation schedule must succeed",
                scheduler.schedule(newWf, now = now + 10, dataEpoch = newEpoch))
            val fresh = SharedPrefsScheduledTriggerPersistence(context).snapshot()[newWf.id]
                ?: error("new plan missing after real schedule")
            assertEquals(newAt, fresh.scheduledAt)
            assertEquals(2, fresh.workflowVersion)
            assertEquals(1, shadowAlarm.scheduledAlarms.size)

            scheduler.beforeScheduleWriteHook = null
            release.countDown()
            oldThread.join(5_000)
            assertFalse(oldThread.isAlive)
            assertEquals("stale old schedule must report failure", false, oldResult.get())
            val afterOld = SharedPrefsScheduledTriggerPersistence(context).snapshot()[newWf.id]
                ?: error("new plan lost after stale old schedule resume")
            assertEquals("stale old schedule must not overwrite new plan", fresh, afterOld)
            assertEquals("stale old schedule must not touch new alarm", 1, shadowAlarm.scheduledAlarms.size)
        } finally {
            scheduler.beforeScheduleWriteHook = null
            release.countDown()
            oldThread.join(2_000)
            clearScheduledPrefs(context)
        }

        // Old cancel paused before writes; clear + real new-generation schedule must survive it.
        runCatching { scheduler.cancel("wf_h1002_real") }
        h.taskEngine.resetAfterDataCleared()
        h.db.clearAllData()
        val cancelWf = WorkflowDefinition(
            id = "wf_h1002_cancel_real",
            name = "真实取消交错流程",
            version = 1,
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
            updatedAt = now,
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(cancelWf)
        assertTrue(scheduler.schedule(cancelWf, now = now))
        val cancelPaused = CountDownLatch(1)
        val cancelRelease = CountDownLatch(1)
        scheduler.beforeCancelWriteHook = {
            if (Thread.currentThread().name == "old-cancel-h1002") {
                cancelPaused.countDown()
                if (!cancelRelease.await(5, TimeUnit.SECONDS)) error("old cancel hook timeout")
            }
        }
        val cancelResult = AtomicReference<Boolean?>()
        val cancelThread = Thread({
            cancelResult.set(scheduler.cancel(cancelWf.id))
        }, "old-cancel-h1002").apply { isDaemon = true; start() }
        try {
            assertTrue("old cancel must pause before writes", cancelPaused.await(3, TimeUnit.SECONDS))
            val oldEpoch = h.taskEngine.currentDataEpoch()
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            val newEpoch = h.taskEngine.currentDataEpoch()
            val newWf = cancelWf.copy(
                version = 2,
                trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 9_000_000L),
                updatedAt = now + 2,
            )
            h.db.saveWorkflow(newWf)
            assertTrue(scheduler.schedule(newWf, now = now + 10, dataEpoch = newEpoch))
            val fresh = SharedPrefsScheduledTriggerPersistence(context).snapshot()[newWf.id]
                ?: error("new plan missing before stale cancel resumes")
            assertFalse("old cancel with stale snapshot epoch must not clear new plan",
                scheduler.cancel(newWf.id, dataEpoch = oldEpoch))
            assertEquals(newWf.trigger.atMillis, fresh.scheduledAt)
            assertEquals(1, shadowAlarm.scheduledAlarms.size)

            cancelRelease.countDown()
            cancelThread.join(5_000)
            assertFalse(cancelThread.isAlive)
            assertEquals("stale old cancel must report failure", false, cancelResult.get())
            assertEquals("new plan must survive stale cancel resume",
                fresh, SharedPrefsScheduledTriggerPersistence(context).snapshot()[newWf.id])
            assertEquals("new alarm must survive stale cancel resume",
                1, shadowAlarm.scheduledAlarms.size)
        } finally {
            scheduler.beforeCancelWriteHook = null
            cancelRelease.countDown()
            cancelThread.join(2_000)
            clearScheduledPrefs(context)
        }
    }

    @Test
    fun m1202AliasReadFailureStillReturnsStructuredCompensationReceipts() {
        val context = app()
        val db = AppDatabase(context)
        val alias = ToggleThrowingAliasStore(DbMcpTaskAliasStore(db))
        val h = harness(
            ScriptedProvider(listOf({ finishDecision("不应执行") })),
            database = db,
            aliasStoreOverride = alias,
        )
        val wf = WorkflowDefinition(
            id = "wf_m1202_alias",
            name = "别名读取异常补偿流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val key = "K_m1202_alias"
        val atAdmission = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == "submit-m1202-alias") {
                atAdmission.countDown()
                if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("alias admission timeout")
            }
        }
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val receiptRef = AtomicReference<String?>()
        val worker = Thread({
            receiptRef.set(h.mcpServer.runTaskForTest(args, "client-m1202-alias"))
        }, "submit-m1202-alias").apply { isDaemon = true; start() }
        try {
            assertTrue("admission must pause", atAdmission.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
            assertTrue("cancel accepted while pending", h.taskEngine.cancelTaskById(externalId, "mcp_stop"))
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_comp_insert_m1202_alias BEFORE INSERT ON task_compensations " +
                    "BEGIN SELECT RAISE(ABORT, 'compensation intent write failed'); END",
            )
            alias.failResolve = true
            releaseAdmission.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)

            val raw = receiptRef.get().orEmpty()
            assertFalse("alias failure must not become -32603: $raw", raw.contains("-32603"))
            val first = mcpPayload(raw)
            assertCompensationReceiptFields(first, externalId, "alias-first", "mcp_stop")
            val getRaw = h.mcpServer.getTaskForTest(externalId, 0)
            assertFalse("get_task must not become -32603: $getRaw", getRaw.contains("-32603"))
            val getBody = mcpPayload(getRaw)
            assertCompensationReceiptFields(getBody, externalId, "alias-get", "mcp_stop")
            val stopRaw = h.mcpServer.stopTaskForTest(externalId)
            assertFalse("stop_task must not become -32603: $stopRaw", stopRaw.contains("-32603"))
            val stopBody = mcpPayload(stopRaw)
            assertCompensationReceiptFields(stopBody, externalId, "alias-stop", "mcp_stop")
            val firstResult = first["result"]?.jsonObject ?: error("first missing result")
            val getResult = getBody["result"]?.jsonObject ?: error("get missing result")
            val stopResult = stopBody["result"]?.jsonObject ?: error("stop missing result")
            listOf("summary", "error_code", "cancel_reason", "compensation_pending").forEach { field ->
                assertEquals("first/get $field must match",
                    getResult[field]?.jsonPrimitive?.contentOrNull,
                    firstResult[field]?.jsonPrimitive?.contentOrNull)
                assertEquals("stop/get $field must match",
                    getResult[field]?.jsonPrimitive?.contentOrNull,
                    stopResult[field]?.jsonPrimitive?.contentOrNull)
            }
            assertEquals("progress shape must align",
                getBody["progress"]?.jsonObject?.keys,
                first["progress"]?.jsonObject?.keys)
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            alias.failResolve = false
            runCatching {
                h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_insert_m1202_alias")
            }
            releaseAdmission.countDown()
            worker.join(2_000)
        }
    }

    @Test
    fun m1202CompletedRollbackFallbackHasFullShapeAndOmitsCompensationPending() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_m1202_rollback_window",
            name = "回滚完成窗口流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        h.runner.beforeGateCheckHook = { h.gate.tryAcquire("blocker") }
        h.db.writableDatabase.execSQL("CREATE TABLE ctrl_m1202 (v INTEGER)")
        h.db.writableDatabase.execSQL("INSERT INTO ctrl_m1202 VALUES (0)")
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER comp_count_m1202 AFTER INSERT ON task_compensations " +
                "BEGIN UPDATE ctrl_m1202 SET v = v + 1; END",
        )
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_delete_once_m1202 BEFORE DELETE ON tasks " +
                "WHEN (SELECT v FROM ctrl_m1202) = 1 " +
                "BEGIN SELECT RAISE(ABORT, 'rollback fail once'); END",
        )
        try {
            val raw = h.mcpServer.runTaskForTest(
                buildJsonObject {
                    put("instruction", "执行 ${wf.name}")
                    put("idempotency_key", "K_m1202_roll")
                    put("on_busy", "reject")
                },
                "client-m1202-roll",
            )
            assertFalse("rollback completion window must not become -32603: $raw", raw.contains("-32603"))
            val body = mcpPayload(raw)
            assertEquals("failed", body["status"]?.jsonPrimitive?.contentOrNull)
            val result = body["result"]?.jsonObject ?: error("missing result in $body")
            assertEquals("persistence_unavailable", result["error_code"]?.jsonPrimitive?.contentOrNull)
            assertTrue("fallback must carry cancel_reason key", result.containsKey("cancel_reason"))
            assertFalse("completed rollback must not claim compensation_pending",
                result.containsKey("compensation_pending"))
            assertTrue("fallback summary must be explicit",
                !result["summary"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())
            assertTrue("progress must be structured object", body["progress"] is JsonObject)
            assertTrue("task rows rolled back: ${h.db.listTasks()}", h.db.listTasks().isEmpty())
            assertTrue("compensation row cleaned", h.db.loadTaskCompensations().isEmpty())
            val taskId = body["task_id"]?.jsonPrimitive?.contentOrNull
            val getRaw = h.mcpServer.getTaskForTest(taskId, 0)
            assertTrue("rolled back task id should be unknown, got=$getRaw", getRaw.contains("-32602"))
        } finally {
            h.runner.beforeGateCheckHook = null
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_delete_once_m1202") }
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS comp_count_m1202") }
            runCatching { h.db.writableDatabase.execSQL("DROP TABLE IF EXISTS ctrl_m1202") }
        }
    }

    @Test
    fun m1202StopTaskStatusUnavailableFallbackHasUnifiedShapeAndCancelReasonField() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        h.db.writableDatabase.execSQL("DROP TABLE tasks")
        val raw = h.mcpServer.stopTaskForTest(null)
        assertFalse("statusFor failure must not become -32603: $raw", raw.contains("-32603"))
        val body = mcpPayload(raw)
        assertEquals("false", body["ok"]?.jsonPrimitive?.contentOrNull)
        assertEquals("false", body["cancel_accepted"]?.jsonPrimitive?.contentOrNull)
        assertTrue("progress must be unified object", body["progress"] is JsonObject)
        val result = body["result"]?.jsonObject ?: error("unavailable stop_task missing result: $body")
        assertTrue("result must include cancel_reason field", result.containsKey("cancel_reason"))
        assertTrue("result must include error_code", result.containsKey("error_code"))
        assertTrue("result must include summary", !result["summary"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())
        assertTrue("result must include steps/elapsed_ms",
            result.containsKey("steps") && result.containsKey("elapsed_ms"))
        assertTrue("pending_user_action field must exist", body.containsKey("pending_user_action"))
        assertTrue("called_at field must exist", body.containsKey("called_at"))
    }

    @Test
    fun m1203CancelBeforeTaskInsertFailureStaysQueryableAcrossRestartAndClosure() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val key = "K_m1203_insert"
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_insert_m1203 BEFORE INSERT ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'task insert failed'); END",
        )
        var dbClosed = false
        val atAdmission = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == "submit-m1203") {
                atAdmission.countDown()
                if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("m1203 admission timeout")
            }
        }
        val args = buildJsonObject {
            put("instruction", "启动前取消保存失败任务")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val receiptRef = AtomicReference<String?>()
        val worker = Thread({
            receiptRef.set(h.mcpServer.runTaskForTest(args, "client-m1203"))
        }, "submit-m1203").apply { isDaemon = true; start() }
        try {
            assertTrue("admission must pause before first row save",
                atAdmission.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
            val stopPendingRaw = h.mcpServer.stopTaskForTest(externalId)
            assertFalse(stopPendingRaw.contains("-32603"))
            val stopPending = mcpPayload(stopPendingRaw)
            // H19-05: journal success alone is not a complete fact; while the first INSERT is
            // blocked the receipt stays non-terminal compensation pending, not an early CANCELLED.
            assertCompensationReceiptFields(stopPending, externalId, "m1203-stop-pending", "mcp_stop")
            assertEquals("false", stopPending["cancel_accepted"]?.jsonPrimitive?.contentOrNull)
            assertEquals("false", stopPending["terminal"]?.jsonPrimitive?.contentOrNull)
            releaseAdmission.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)

            val raw = receiptRef.get().orEmpty()
            assertFalse("m1203 submit must not become -32603: $raw", raw.contains("-32603"))
            val first = mcpPayload(raw)
            assertCompensationReceiptFields(first, externalId, "m1203-first", "mcp_stop")
            assertTrue("no task row may be fabricated while insert fails", h.db.listTasks().isEmpty())
            assertTrue("durable FINALIZE_CANCEL intent must exist",
                h.db.loadTaskCompensations().any {
                    it.internalId == externalId && it.mode == "FINALIZE_CANCEL"
                })
            val getBody = mcpPayload(h.mcpServer.getTaskForTest(externalId, 0))
            assertCompensationReceiptFields(getBody, externalId, "m1203-get", "mcp_stop")
            val stopBody = mcpPayload(h.mcpServer.stopTaskForTest(externalId))
            assertCompensationReceiptFields(stopBody, externalId, "m1203-stop", "mcp_stop")
            val reusePending = mcpPayload(h.mcpServer.runTaskForTest(args, "client-m1203-reuse"))
            assertCompensationReceiptFields(reusePending, externalId, "m1203-reuse-pending", "mcp_stop")
            assertEquals(0, h.provider.decideCalls.get())

            h.db.close()
            dbClosed = true
            val db2 = AppDatabase(context)
            val h2 = harness(
                ScriptedProvider(listOf({ finishDecision("重启不应执行") })),
                database = db2,
            )
            try {
                val pending = h2.taskEngine.statusFor(externalId)
                    ?: error("restored compensation must stay queryable")
                assertEquals("persistence_unavailable", pending.errorCode)
                assertEquals("mcp_stop", pending.cancelReason)
                assertTrue(pending.compensationPending)
                assertTrue("startup must not fabricate task row", db2.listTasks().isEmpty())
                val reuseRestart = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1203-restart"))
                assertCompensationReceiptFields(reuseRestart, externalId, "m1203-restart-reuse", "mcp_stop")

                db2.writableDatabase.execSQL("DROP TRIGGER fail_task_insert_m1203")
                waitUntil(5_000L) { h2.taskEngine.statusFor(externalId)?.status == "cancelled" }
                val finalStatus = h2.taskEngine.statusFor(externalId)
                assertEquals("cancelled", finalStatus?.status)
                assertEquals("mcp_stop", finalStatus?.cancelReason)
                assertTrue(finalStatus?.terminal == true)
                assertFalse("completed compensation must not stay pending",
                    finalStatus?.compensationPending == true)
                val row = db2.listTasks().singleOrNull { it.instruction == "启动前取消保存失败任务" }
                    ?: error("CANCELLED placeholder row missing")
                assertEquals(TaskStatus.CANCELLED, row.status)
                assertEquals("mcp_stop", row.cancelReason)
                val getFinal = mcpPayload(h2.mcpServer.getTaskForTest(externalId, 0))
                assertEquals("cancelled", getFinal["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals("mcp_stop",
                    getFinal["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
                val stopFinal = mcpPayload(h2.mcpServer.stopTaskForTest(externalId))
                assertEquals("cancelled", stopFinal["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals("mcp_stop",
                    stopFinal["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
                val reuseFinal = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-m1203-final"))
                assertEquals("cancelled", reuseFinal["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals(externalId, reuseFinal["task_id"]?.jsonPrimitive?.contentOrNull)
                assertEquals("mcp_stop",
                    reuseFinal["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
                assertEquals(0, h2.provider.decideCalls.get())
                assertTrue(h2.service.actions.isEmpty())
            } finally {
                runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_insert_m1203") }
                runCatching { db2.close() }
            }
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            if (!dbClosed) {
                runCatching {
                    h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_insert_m1203")
                }
            }
            releaseAdmission.countDown()
            worker.join(2_000)
        }
    }

    @Test
    fun m1203FirstRowInsertFailurePlaceholderCancellationIsQueryableAndReusable() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val key = "K_m1203_placeholder"
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_insert_m1203b BEFORE INSERT ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'task insert failed once'); END",
        )
        val dropped = AtomicBoolean(false)
        val atAdmission = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == "submit-m1203b") {
                atAdmission.countDown()
                if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("m1203b admission timeout")
            }
        }
        h.taskEngine.beforeAbandonStartRollbackHook = {
            if (Thread.currentThread().name == "submit-m1203b" && dropped.compareAndSet(false, true)) {
                h.db.writableDatabase.execSQL("DROP TRIGGER fail_task_insert_m1203b")
            }
        }
        val args = buildJsonObject {
            put("instruction", "首次保存失败占位取消任务")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val receiptRef = AtomicReference<String?>()
        val worker = Thread({
            receiptRef.set(h.mcpServer.runTaskForTest(args, "client-m1203b"))
        }, "submit-m1203b").apply { isDaemon = true; start() }
        try {
            assertTrue(atAdmission.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
            // H19-05: blocked placeholder INSERT keeps the cancel non-terminal pending instead of
            // reporting success from the journal alone.
            val pendingReceipt = h.taskEngine.cancelTaskByIdWithReceipt(externalId, "mcp_stop")
            assertFalse(pendingReceipt.accepted)
            assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, pendingReceipt.status)
            releaseAdmission.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            val raw = receiptRef.get().orEmpty()
            assertFalse("placeholder cancel must not become -32603: $raw", raw.contains("-32603"))
            val first = mcpPayload(raw)
            assertEquals("cancelled", first["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, first["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop",
                first["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            assertTrue("placeholder cancellation must be terminal",
                first["result"]?.jsonObject?.get("error_code") == null ||
                    first["result"]?.jsonObject?.get("error_code").toString() == "null")
            val row = h.db.getTask(externalId) ?: error("CANCELLED placeholder row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            val getBody = mcpPayload(h.mcpServer.getTaskForTest(externalId, 0))
            assertEquals("cancelled", getBody["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop",
                getBody["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            val stopBody = mcpPayload(h.mcpServer.stopTaskForTest(externalId))
            assertEquals("cancelled", stopBody["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop",
                stopBody["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            val reuse = mcpPayload(h.mcpServer.runTaskForTest(args, "client-m1203b-reuse"))
            assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, reuse["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop",
                reuse["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            assertEquals(0, h.provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            h.taskEngine.beforeAbandonStartRollbackHook = null
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_insert_m1203b") }
            releaseAdmission.countDown()
            worker.join(2_000)
        }
    }

    @Test
    fun m1002IntentNotPersistedBeforeCrashDoesNotTerminalizeRunningAsInterrupted() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val key = "K_m1002_gap_crash"
        val atAdmission = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == "submit-m1002-gap") {
                atAdmission.countDown()
                if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("m1002 gap admission timeout")
            }
        }
        val args = buildJsonObject {
            put("instruction", "补偿意图未写入崩溃任务")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val receiptRef = AtomicReference<String?>()
        val worker = Thread({
            receiptRef.set(h.mcpServer.runTaskForTest(args, "client-m1002-gap"))
        }, "submit-m1002-gap").apply { isDaemon = true; start() }
        var dbClosed = false
        try {
            assertTrue(atAdmission.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_task_insert_m1002_gap BEFORE INSERT ON tasks " +
                    "BEGIN SELECT RAISE(ABORT, 'task insert write failed'); END",
            )
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_comp_insert_m1002_gap BEFORE INSERT ON task_compensations " +
                    "BEGIN SELECT RAISE(ABORT, 'compensation intent write failed'); END",
            )
            assertFalse("blocked placeholder/intent must stay pending",
                h.taskEngine.cancelTaskById(externalId, "mcp_stop"))
            releaseAdmission.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            val firstBody = mcpPayload(receiptRef.get().orEmpty())
            assertCompensationReceiptFields(firstBody, externalId, "m1002-gap-first", "mcp_stop")
            val internalId = h.db.getMcpTaskInternalId(externalId) ?: externalId
            // H19-05: both placeholder INSERT and cleanup-intent write were blocked before the
            // cancel was accepted; no RUNNING row may be fabricated and protection stays pending.
            assertNull("blocked placeholder must not fabricate a task row", h.db.getTask(internalId))
            assertTrue("compensation table has no persisted intent",
                h.db.loadTaskCompensations().isEmpty())

            h.db.close()
            dbClosed = true
            val db2 = AppDatabase(context)
            val h2 = harness(
                ScriptedProvider(listOf({ finishDecision("重启不应执行") })),
                database = db2,
            )
            try {
                val pending = h2.taskEngine.statusFor(externalId)
                    ?: error("restart must surface protected cancellation")
                assertNull("no RUNNING row may be fabricated while protection is pending",
                    db2.getTask(internalId)?.takeIf { it.status == TaskStatus.RUNNING && it.errorCode == null })
                assertEquals("persistence_unavailable", pending.errorCode)
                assertEquals("mcp_stop", pending.cancelReason)
                assertTrue(pending.compensationPending)
                assertTrue("intent still blocked while trigger active",
                    db2.loadTaskCompensations().isEmpty())

                db2.writableDatabase.execSQL("DROP TRIGGER fail_comp_insert_m1002_gap")
                db2.writableDatabase.execSQL("DROP TRIGGER fail_task_insert_m1002_gap")
                waitUntil(5_000L) { h2.taskEngine.statusFor(externalId)?.status == "cancelled" }
                val finalStatus = h2.taskEngine.statusFor(externalId)
                assertEquals("cancelled", finalStatus?.status)
                assertEquals("mcp_stop", finalStatus?.cancelReason)
                assertTrue(finalStatus?.terminal == true)
                assertFalse(finalStatus?.compensationPending == true)
                val finalRow = db2.getTask(internalId)
                assertEquals(TaskStatus.CANCELLED, finalRow?.status)
                assertEquals("mcp_stop", finalRow?.cancelReason)
                assertTrue("compensation intent cleaned after closure",
                    db2.loadTaskCompensations().isEmpty())
                assertNull("idempotency internal binding cleared",
                    db2.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
                val aliasNow = db2.getMcpTaskInternalId(externalId)
                assertTrue("alias optional for same-id direct task: $aliasNow",
                    aliasNow == null || aliasNow == internalId)
                assertEquals(0, h2.provider.decideCalls.get())
                assertTrue(h2.service.actions.isEmpty())
            } finally {
                runCatching {
                    db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_insert_m1002_gap")
                    db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_insert_m1002_gap")
                }
                runCatching { db2.close() }
            }
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            if (!dbClosed) {
                runCatching {
                    h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_insert_m1002_gap")
                    h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_insert_m1002_gap")
                }
            }
            releaseAdmission.countDown()
            worker.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // v0.15.15: H12-03 residual clear/recorder/cancel-marker/cleanup/read fixes
    // ------------------------------------------------------------------

    @Test
    fun h1203ClearTransactionFailureKeepsEpochAndStateThenRetries() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("旧任务完成") })))
        val wf = WorkflowDefinition(
            id = "wf_h1203_clear_fail",
            name = "清除失败保留流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val submitted = h.taskEngine.submit("清除失败保留任务", TaskSource.APP)
        assertTrue("submit must start: $submitted", submitted is SubmitResult.Started)
        val taskId = (submitted as SubmitResult.Started).taskId
        waitUntil(5_000L) { h.db.getTask(taskId)?.status?.isTerminal == true }
        val beforeTask = h.db.getTask(taskId) ?: error("task row missing before clear")
        val beforeMemory = h.taskEngine.current.value ?: error("terminal memory state missing")
        val oldEpoch = h.taskEngine.currentDataEpoch()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += scope
        val snapshots = UiDataSnapshots(h.db, h.taskEngine, scope)
        runBlocking { snapshots.refresh().join() }
        assertEquals(oldEpoch, snapshots.workflows.value.epoch)
        assertEquals(listOf(wf.id), snapshots.workflows.value.workflows.map { it.id })
        val oldHistoryItems = snapshots.history.value.items
        assertTrue(oldHistoryItems.isNotEmpty())

        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_clear_workflows_h1203 BEFORE DELETE ON workflows " +
                "BEGIN SELECT RAISE(ABORT, 'clear delete failed'); END"
        )
        try {
            val receipt = h.taskEngine.resetAfterDataCleared()
            assertFalse("failed clear transaction must not report success", receipt.cleared)
            assertTrue("receipt must name failure: ${receipt.error}",
                receipt.error.orEmpty().contains("清除本地数据失败"))
            assertNotNull("clear failure must be queryable", h.taskEngine.dataClearUnavailable())
            assertEquals("epoch must not advance", oldEpoch, h.taskEngine.currentDataEpoch())
            // Transaction rollback restores every table (tasks deleted before workflows).
            assertEquals(beforeTask, h.db.getTask(taskId))
            assertNotNull("workflow row must remain", h.db.getWorkflow(wf.id))
            assertEquals("in-memory terminal state must remain consistent",
                taskId, h.taskEngine.current.value?.id)
            assertEquals(beforeMemory.status, h.taskEngine.current.value?.status)

            // Refresh after failed clear publishes the old consistent snapshot, never a half state.
            runBlocking { snapshots.refresh().join() }
            assertEquals(oldEpoch, snapshots.workflows.value.epoch)
            assertEquals(listOf(wf.id), snapshots.workflows.value.workflows.map { it.id })
            assertEquals(oldEpoch, snapshots.history.value.epoch)
            assertEquals(oldHistoryItems.size, snapshots.history.value.items.size)
            assertNull(snapshots.readFailure.value)
        } finally {
            h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_clear_workflows_h1203")
        }

        val retry = h.taskEngine.resetAfterDataCleared()
        assertTrue("retry after fault removal must succeed: ${retry.error}", retry.cleared)
        assertNull(retry.error)
        assertNull(h.taskEngine.dataClearUnavailable())
        val newEpoch = h.taskEngine.currentDataEpoch()
        assertTrue("successful retry must advance epoch", newEpoch > oldEpoch)
        assertNull(h.db.getWorkflow(wf.id))
        assertNull(h.db.getTask(taskId))
        assertTrue(h.db.listHistory().isEmpty())
        assertNull(h.taskEngine.current.value)
        runBlocking { snapshots.refresh().join() }
        assertEquals(newEpoch, snapshots.workflows.value.epoch)
        assertTrue(snapshots.workflows.value.workflows.isEmpty())
        assertEquals(newEpoch, snapshots.history.value.epoch)
        assertTrue(snapshots.history.value.items.isEmpty())
        assertNull(snapshots.readFailure.value)
    }

    @Test
    fun h1203RecorderStopInterleavedWithClearNeverSavesOldDraft() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        clearScheduledPrefs(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        createdScopes += scope
        val recorder = WorkflowRecorder(context, h.db, scope, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearPreHook { recorder.invalidateForDataClear() }
        val service = DroidCueAccessibilityService.instance as FakeService
        fun fireWindow(pkg: String) {
            val listener = service.eventListener ?: error("recorder listener missing")
            val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            event.setPackageName(pkg)
            listener(event, service)
        }
        fun startWithOneStep() {
            assertTrue("recorder must start", recorder.start())
            fireWindow("com.demo.alpha")
            fireWindow("com.demo.beta")
            assertTrue("recorder must capture at least one step", recorder.state.value.stepCount >= 1)
        }

        startWithOneStep()
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        recorder.beforeSaveDraftHook = {
            if (Thread.currentThread().name == "stop-h1203-recorder") {
                paused.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("recorder stop hook timeout")
            }
        }
        val stopThread = Thread({ recorder.stop() }, "stop-h1203-recorder").apply {
            isDaemon = true
            start()
        }
        try {
            assertTrue("stop must pause before the barrier/DB write", paused.await(3, TimeUnit.SECONDS))
            h.mcpServer.clearAllState()
            val receipt = h.taskEngine.resetAfterDataCleared()
            assertTrue("clear must succeed: ${receipt.error}", receipt.cleared)
            recorder.beforeSaveDraftHook = null
            release.countDown()
            stopThread.join(5_000)
            assertFalse(stopThread.isAlive)
            assertTrue("old-generation stop must not write draft: ${h.db.listWorkflows()}",
                h.db.listWorkflows().isEmpty())
            assertNull("old-generation stop must not publish draftId", recorder.state.value.draftId)
            assertFalse(recorder.state.value.active)
            assertTrue("clear must not create trigger plan",
                SharedPrefsScheduledTriggerPersistence(context).snapshot().isEmpty())
            val shadowAlarm = Shadows.shadowOf(
                context.getSystemService(AlarmManager::class.java) as AlarmManager
            )
            assertTrue("clear must not create alarm", shadowAlarm.scheduledAlarms.isEmpty())
            val snapshots = UiDataSnapshots(h.db, h.taskEngine, scope)
            runBlocking { snapshots.refresh().join() }
            assertTrue("UI workflow list must be empty", snapshots.workflows.value.workflows.isEmpty())
            assertTrue("UI history list must be empty", snapshots.history.value.items.isEmpty())
        } finally {
            recorder.beforeSaveDraftHook = null
            release.countDown()
            stopThread.join(2_000)
        }

        // First clear, then stop/discard must never write the old generation draft.
        startWithOneStep()
        assertTrue(h.taskEngine.resetAfterDataCleared().cleared)
        recorder.stop()
        recorder.discard()
        assertTrue("stop/discard after clear must not write draft", h.db.listWorkflows().isEmpty())
        assertNull(recorder.state.value.draftId)

        // Normal record/stop still persists a draft; normal discard writes nothing.
        startWithOneStep()
        recorder.stop()
        val savedDraft = recorder.state.value.draftId
        assertNotNull("normal stop must publish draft id", savedDraft)
        assertEquals(1, h.db.listWorkflows().size)
        assertEquals(savedDraft, h.db.listWorkflows().single().id)
        assertTrue(h.db.getWorkflow(savedDraft!!)?.draft == true)

        startWithOneStep()
        recorder.discard()
        assertNull("discard must not publish draft id", recorder.state.value.draftId)
        assertEquals("discard must not save a new draft", 1, h.db.listWorkflows().size)
        clearScheduledPrefs(context)
    }

    @Test
    fun h1203DoubleCancelPersistenceFailureSurvivesRestartToCancelled() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_h1203_double_cancel_fail",
            name = "双写失败取消保护流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val key = "K_h1203_double_cancel_fail"
        val atAdmission = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == "submit-h1203-double") {
                atAdmission.countDown()
                if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("h1203 double admission timeout")
            }
        }
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val receiptRef = AtomicReference<String?>()
        val worker = Thread({
            receiptRef.set(h.mcpServer.runTaskForTest(args, "client-h1203-double"))
        }, "submit-h1203-double").apply { isDaemon = true; start() }
        var dbClosed = false
        try {
            assertTrue(atAdmission.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
            // H19-05: inject BOTH first-INSERT and compensation-intent failures BEFORE cancelling so
            // the full fact cannot be confirmed from journal success alone; the journal remains the
            // crash-recovery basis and the cancellation stays non-terminal/pending across restart.
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_task_insert_h1203 BEFORE INSERT ON tasks " +
                    "BEGIN SELECT RAISE(ABORT, 'task insert failed'); END",
            )
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_comp_insert_h1203 BEFORE INSERT ON task_compensations " +
                    "BEGIN SELECT RAISE(ABORT, 'intent write failed'); END",
            )
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_task_cancel_marker_h1203 BEFORE UPDATE OF cancel_reason ON tasks " +
                    "BEGIN SELECT RAISE(ABORT, 'cancel marker write failed'); END",
            )
            val cancelReceipt = h.taskEngine.cancelTaskByIdWithReceipt(externalId, "mcp_stop")
            assertFalse("unconfirmed cancel must not report success", cancelReceipt.accepted)
            assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, cancelReceipt.status)
            releaseAdmission.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            val firstBody = mcpPayload(receiptRef.get().orEmpty())
            assertCompensationReceiptFields(firstBody, externalId, "h1203-double-first", "mcp_stop")
            val summary = firstBody["result"]?.jsonObject?.get("summary")?.jsonPrimitive?.contentOrNull.orEmpty()
            assertTrue("receipt must surface compensation intent persistence failure: $summary",
                summary.contains("补偿意图持久化失败"))
            val internalId = h.db.getMcpTaskInternalId(externalId) ?: error("alias missing")
            assertNull("blocked INSERT must not fabricate a task row", h.db.getTask(internalId))
            assertTrue("compensation intent not persisted", h.db.loadTaskCompensations().isEmpty())
            assertTrue("durable journal must hold cancel source",
                SharedPrefsCancelMarkerJournal(context).snapshot()
                    .any { it.taskId == internalId && it.source == "mcp_stop" })

            val pending = h.taskEngine.statusFor(externalId)
                ?: error("pending protection must stay queryable")
            assertEquals("failed", pending.status)
            assertEquals("persistence_unavailable", pending.errorCode)
            assertEquals("mcp_stop", pending.cancelReason)
            assertTrue(pending.compensationPending)
            val stopPending = mcpPayload(h.mcpServer.stopTaskForTest(externalId))
            assertCompensationReceiptFields(stopPending, externalId, "h1203-double-stop", "mcp_stop")
            assertEquals("false", stopPending["cancel_accepted"]?.jsonPrimitive?.contentOrNull)
            assertEquals("false", stopPending["terminal"]?.jsonPrimitive?.contentOrNull)

            h.db.close()
            dbClosed = true
            val db2 = AppDatabase(context)
            val h2 = harness(
                ScriptedProvider(listOf({ finishDecision("重启不应执行") })),
                database = db2,
            )
            try {
                assertNull("blocked INSERT must still not fabricate a row after restart",
                    db2.getTask(internalId))
                val pendingRestart = h2.taskEngine.statusFor(externalId)
                    ?: error("journal protection must survive restart")
                assertEquals("failed", pendingRestart.status)
                assertEquals("persistence_unavailable", pendingRestart.errorCode)
                assertEquals("mcp_stop", pendingRestart.cancelReason)
                assertTrue(pendingRestart.compensationPending)
                val getPending = mcpPayload(h2.mcpServer.getTaskForTest(externalId, 0))
                assertCompensationReceiptFields(getPending, externalId, "h1203-double-restart-get", "mcp_stop")
                val awaitPending = mcpPayload(h2.mcpServer.getTaskForTest(externalId, waitSeconds = 1))
                assertCompensationReceiptFields(awaitPending, externalId, "h1203-double-restart-await", "mcp_stop")
                val stopRestart = mcpPayload(h2.mcpServer.stopTaskForTest(externalId))
                assertCompensationReceiptFields(stopRestart, externalId, "h1203-double-restart-stop", "mcp_stop")

                db2.writableDatabase.execSQL("DROP TRIGGER fail_task_insert_h1203")
                db2.writableDatabase.execSQL("DROP TRIGGER fail_comp_insert_h1203")
                db2.writableDatabase.execSQL("DROP TRIGGER fail_task_cancel_marker_h1203")
                waitUntil(5_000L) { h2.taskEngine.statusFor(externalId)?.status == "cancelled" }
                val finalStatus = h2.taskEngine.statusFor(externalId)
                assertEquals("cancelled", finalStatus?.status)
                assertEquals("mcp_stop", finalStatus?.cancelReason)
                assertTrue(finalStatus?.terminal == true)
                assertFalse(finalStatus?.compensationPending == true)
                val finalRow = db2.getTask(internalId)
                assertEquals(TaskStatus.CANCELLED, finalRow?.status)
                assertEquals("mcp_stop", finalRow?.cancelReason)
                assertTrue("compensation intent removed", db2.loadTaskCompensations().isEmpty())
                assertEquals("alias preserved", internalId, db2.getMcpTaskInternalId(externalId))
                assertNull("idempotency internal binding cleared",
                    db2.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
                assertTrue("journal entry cleared after closure",
                    SharedPrefsCancelMarkerJournal(context).snapshot().none { it.taskId == internalId })
                val getFinal = mcpPayload(h2.mcpServer.getTaskForTest(externalId, 0))
                assertEquals("cancelled", getFinal["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals("mcp_stop",
                    getFinal["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
                val stopFinal = mcpPayload(h2.mcpServer.stopTaskForTest(externalId))
                assertEquals("cancelled", stopFinal["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals("mcp_stop",
                    stopFinal["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
                val reuse = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-h1203-double-reuse"))
                assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals(externalId, reuse["task_id"]?.jsonPrimitive?.contentOrNull)
                assertEquals("mcp_stop",
                    reuse["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
                assertEquals(0, h2.provider.decideCalls.get())
                assertTrue(h2.service.actions.isEmpty())
            } finally {
                runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_insert_h1203") }
                runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_insert_h1203") }
                runCatching { db2.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_cancel_marker_h1203") }
                runCatching { db2.close() }
            }
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            if (!dbClosed) {
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_insert_h1203") }
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_insert_h1203") }
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_cancel_marker_h1203") }
            }
            releaseAdmission.countDown()
            worker.join(2_000)
        }
    }

    @Test
    fun h1203AllCancelPersistenceFailureStaysFailClosedUntilRetrySucceeds() {
        val context = app()
        val wf = WorkflowDefinition(
            id = "wf_h1203_all_fail",
            name = "全部持久化失败流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        val failingJournal = object : CancelMarkerJournal {
            override fun snapshot(): List<DurableCancelMarker> = emptyList()
            override fun put(marker: DurableCancelMarker) {
                throw IllegalStateException("journal write failed")
            }
            override fun remove(taskId: String) = Unit
            override fun clear() = Unit
        }
        val h = harness(
            ScriptedProvider(listOf({ finishDecision("不应执行") })),
            cancelMarkerJournal = failingJournal,
        )
        h.db.saveWorkflow(wf)
        val key = "K_h1203_all_persist_fail"
        val atAdmission = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == "submit-h1203-all-fail") {
                atAdmission.countDown()
                if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("h1203 all-fail admission timeout")
            }
        }
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val receiptRef = AtomicReference<String?>()
        val worker = Thread({
            receiptRef.set(h.mcpServer.runTaskForTest(args, "client-h1203-all-fail"))
        }, "submit-h1203-all-fail").apply { isDaemon = true; start() }
        try {
            assertTrue(atAdmission.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
            assertTrue(h.taskEngine.cancelTaskById(externalId, "mcp_stop"))
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_comp_insert_h1203_all BEFORE INSERT ON task_compensations " +
                    "BEGIN SELECT RAISE(ABORT, 'intent write failed'); END",
            )
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_task_cancel_marker_h1203_all BEFORE UPDATE OF cancel_reason ON tasks " +
                    "BEGIN SELECT RAISE(ABORT, 'cancel marker write failed'); END",
            )
            releaseAdmission.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            val firstBody = mcpPayload(receiptRef.get().orEmpty())
            assertCompensationReceiptFields(firstBody, externalId, "h1203-all-fail-first", "mcp_stop")
            val summary = firstBody["result"]?.jsonObject?.get("summary")?.jsonPrimitive?.contentOrNull.orEmpty()
            // H14-01: when the journal write also fails, the first guarded task write must not
            // leave an unprotected RUNNING row; it persists a CANCELLED placeholder instead.
            assertTrue("receipt must record persistence failure: $summary",
                summary.contains("补偿意图持久化失败"))
            val internalId = h.db.getMcpTaskInternalId(externalId) ?: error("alias missing")
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(internalId)?.status)
            assertEquals("mcp_stop", h.db.getTask(internalId)?.cancelReason)
            val pending = h.taskEngine.statusFor(externalId) ?: error("fail-closed status must stay queryable")
            assertEquals("failed", pending.status)
            assertEquals("persistence_unavailable", pending.errorCode)
            assertTrue(pending.compensationPending)
            val stopPending = mcpPayload(h.mcpServer.stopTaskForTest(externalId))
            assertCompensationReceiptFields(stopPending, externalId, "h1203-all-fail-stop", "mcp_stop")

            h.db.writableDatabase.execSQL("DROP TRIGGER fail_task_cancel_marker_h1203_all")
            // Still blocked by the intent trigger; the placeholder stays CANCELLED under fail-closed ticket.
            Thread.sleep(50)
            val stillBlocked = h.taskEngine.statusFor(externalId)
            assertEquals("failed", stillBlocked?.status)
            assertTrue(stillBlocked?.compensationPending == true)
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(internalId)?.status)

            h.db.writableDatabase.execSQL("DROP TRIGGER fail_comp_insert_h1203_all")
            waitUntil(5_000L) { h.taskEngine.statusFor(externalId)?.status == "cancelled" }
            val finalStatus = h.taskEngine.statusFor(externalId)
            assertEquals("cancelled", finalStatus?.status)
            assertEquals("mcp_stop", finalStatus?.cancelReason)
            assertTrue(finalStatus?.terminal == true)
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(internalId)?.status)
            assertEquals("mcp_stop", h.db.getTask(internalId)?.cancelReason)
            assertTrue(h.db.loadTaskCompensations().isEmpty())
            assertEquals(internalId, h.db.getMcpTaskInternalId(externalId))
            assertNull(h.db.loadMcpIdempotencyRecords().single { it.key == key }.internalId)
            assertEquals("alias preserved after closure",
                internalId, h.db.getMcpTaskInternalId(externalId))
            val reuse = mcpPayload(h.mcpServer.runTaskForTest(args, "client-h1203-all-fail-reuse"))
            assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, reuse["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop",
                reuse["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_insert_h1203_all") }
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_cancel_marker_h1203_all") }
            releaseAdmission.countDown()
            worker.join(2_000)
        }
    }

    @Test
    fun m1201ResidualAlarmAndNotificationCleanupFailuresRetryAndPreserveNewPlan() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }
        clearScheduledPrefs(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val shadowAlarm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
        val now = System.currentTimeMillis()
        val wfOld = WorkflowDefinition(
            id = "wf_m1201r_old",
            name = "旧清理失败流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wfOld)
        assertTrue(scheduler.schedule(wfOld, now = now))
        scheduler.postNotExecuted(
            workflow = wfOld,
            scheduledAt = now + 3_600_000L,
            triggerToken = "tok_m1201r",
            reason = WorkflowMissedRunPolicy.REASON_MISSED,
            kind = ScheduledRetryPolicy.KIND_MISSED,
            autoDisabledOnce = false,
        )
        val tag = WorkflowMissedRunPolicy.notificationTag(wfOld.id)
        val nid = WorkflowMissedRunPolicy.notificationId(wfOld.id)
        assertNotNull("old notification exists", Shadows.shadowOf(nm).getNotification(tag, nid))
        scheduler.cancelAlarmHook = { id ->
            if (id == wfOld.id) throw IllegalStateException("alarm cancel failed")
        }
        scheduler.cancelNotificationHook = { id ->
            if (id == wfOld.id) throw IllegalStateException("notification cancel failed")
        }
        try {
            val receipt = h.taskEngine.resetAfterDataCleared()
            assertTrue("clear must commit DB: ${receipt.error}", receipt.cleared)
            assertTrue("cleanup must remain pending", receipt.cleanupPending)
            assertTrue(scheduler.dataClearCleanupPending())
            val cleanupError = scheduler.dataClearCleanupError().orEmpty()
            assertTrue("cleanup error must name alarm failure: $cleanupError",
                cleanupError.contains("撤销系统闹钟"))
            assertTrue("cleanup error must name notification failure: $cleanupError",
                cleanupError.contains("撤销定时通知"))
            val newEpoch = h.taskEngine.currentDataEpoch()
            assertTrue("old trigger plan removed",
                SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfOld.id] == null)
            assertTrue("old retry credential removed",
                SharedPrefsScheduledRetryPersistence(context).snapshot()[wfOld.id] == null)
            assertEquals("old alarm still present", 1, shadowAlarm.scheduledAlarms.size)
            assertNotNull("old notification still present", Shadows.shadowOf(nm).getNotification(tag, nid))

            val wfNew = WorkflowDefinition(
                id = "wf_m1201r_new",
                name = "新代次清理后流程",
                enabled = true,
                trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 7_200_000L),
                steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
            )
            h.db.saveWorkflow(wfNew)
            assertFalse("new generation must stay frozen while cleanup pending",
                scheduler.schedule(wfNew, now = now + 10, dataEpoch = newEpoch))
            assertTrue(scheduler.dataClearCleanupPending())
            assertEquals(1, shadowAlarm.scheduledAlarms.size)
            assertNull(SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfNew.id])

            scheduler.cancelAlarmHook = null
            scheduler.cancelNotificationHook = null
            assertTrue("retry cleanup + new schedule must succeed",
                scheduler.schedule(wfNew, now = now + 10, dataEpoch = newEpoch))
            assertFalse("cleanup must complete", scheduler.dataClearCleanupPending())
            assertNull(scheduler.dataClearCleanupError())
            val snapshot = SharedPrefsScheduledTriggerPersistence(context).snapshot()
            assertNull(snapshot[wfOld.id])
            val fresh = snapshot[wfNew.id] ?: error("new generation plan missing")
            assertEquals(wfNew.trigger.atMillis, fresh.scheduledAt)
            assertEquals("only new alarm remains", 1, shadowAlarm.scheduledAlarms.size)
            assertNull("old notification must be revoked", Shadows.shadowOf(nm).getNotification(tag, nid))
        } finally {
            scheduler.cancelAlarmHook = null
            scheduler.cancelNotificationHook = null
            clearScheduledPrefs(context)
        }
    }

    @Test
    fun m1201ResidualTriggerPersistenceCleanupFailureRetriesAndPreservesNewPlan() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        clearScheduledPrefs(context)
        val delegate = SharedPrefsScheduledTriggerPersistence(context)
        var failRemoveId: String? = null
        var failSnapshot = false
        val persistence = object : ScheduledTriggerPersistence {
            override fun read(workflowId: String): ScheduledTriggerReadResult = delegate.read(workflowId)
            override fun write(instance: ScheduledTriggerInstance) = delegate.write(instance)
            override fun remove(workflowId: String) {
                if (workflowId == failRemoveId) throw IllegalStateException("trigger remove failed")
                delegate.remove(workflowId)
            }
            override fun snapshot(): Map<String, ScheduledTriggerInstance> {
                if (failSnapshot) throw IllegalStateException("trigger snapshot failed")
                return delegate.snapshot()
            }
        }
        val scheduler = WorkflowScheduler(context, h.db, triggerPersistence = persistence, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }
        val now = System.currentTimeMillis()
        val wfOld = WorkflowDefinition(
            id = "wf_m1201r_trigger_old",
            name = "触发器清理失败流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wfOld)
        assertTrue(scheduler.schedule(wfOld, now = now))
        failSnapshot = true
        try {
            val receipt = h.taskEngine.resetAfterDataCleared()
            assertTrue(receipt.cleared)
            assertTrue(receipt.cleanupPending)
            assertTrue(scheduler.dataClearCleanupPending())
            assertTrue(scheduler.dataClearCleanupError().orEmpty().contains("读取触发器计划"))
            assertNotNull("old trigger plan stays while snapshot failed",
                SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfOld.id])
            failSnapshot = false
            failRemoveId = wfOld.id
            assertFalse("trigger removal failure keeps cleanup pending",
                scheduler.retryDataClearCleanup())
            assertTrue(scheduler.dataClearCleanupError().orEmpty().contains("删除触发器计划"))
            assertNotNull("old trigger plan stays until confirmed removal",
                SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfOld.id])
            val newEpoch = h.taskEngine.currentDataEpoch()
            val wfNew = WorkflowDefinition(
                id = "wf_m1201r_trigger_new",
                name = "新代次触发器流程",
                enabled = true,
                trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 7_200_000L),
                steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
            )
            h.db.saveWorkflow(wfNew)
            assertFalse("new generation must fail closed while trigger cleanup pending",
                scheduler.schedule(wfNew, now = now + 10, dataEpoch = newEpoch))
            failRemoveId = null
            assertTrue("cleanup retry must clear old trigger",
                scheduler.retryDataClearCleanup())
            assertFalse(scheduler.dataClearCleanupPending())
            assertTrue(scheduler.schedule(wfNew, now = now + 10, dataEpoch = newEpoch))
            val snapshot = SharedPrefsScheduledTriggerPersistence(context).snapshot()
            assertNull(snapshot[wfOld.id])
            assertNotNull(snapshot[wfNew.id])
            val shadowAlarm = Shadows.shadowOf(
                context.getSystemService(AlarmManager::class.java) as AlarmManager
            )
            assertEquals("only new alarm remains", 1, shadowAlarm.scheduledAlarms.size)
        } finally {
            clearScheduledPrefs(context)
        }
    }

    @Test
    fun m1201ResidualRetryCredentialCleanupFailureRetriesAndPreservesNewPlan() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        clearScheduledPrefs(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val delegate = SharedPrefsScheduledRetryPersistence(context)
        var failRemoveId: String? = null
        val persistence = object : ScheduledRetryPersistence {
            override fun read(workflowId: String): ScheduledRetryCredential? = delegate.read(workflowId)
            override fun write(credential: ScheduledRetryCredential) = delegate.write(credential)
            override fun remove(workflowId: String) {
                if (workflowId == failRemoveId) throw IllegalStateException("retry remove failed")
                delegate.remove(workflowId)
            }
            override fun snapshot(): Map<String, ScheduledRetryCredential> = delegate.snapshot()
        }
        val scheduler = WorkflowScheduler(context, h.db, retryPersistence = persistence, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }
        val now = System.currentTimeMillis()
        val wfOld = WorkflowDefinition(
            id = "wf_m1201r_retry_old",
            name = "补跑凭据清理失败流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wfOld)
        scheduler.postNotExecuted(
            workflow = wfOld,
            scheduledAt = now + 3_600_000L,
            triggerToken = "tok_m1201r_retry",
            reason = WorkflowMissedRunPolicy.REASON_MISSED,
            kind = ScheduledRetryPolicy.KIND_MISSED,
            autoDisabledOnce = false,
        )
        failRemoveId = wfOld.id
        try {
            val receipt = h.taskEngine.resetAfterDataCleared()
            assertTrue(receipt.cleared)
            assertTrue(receipt.cleanupPending)
            assertTrue(scheduler.dataClearCleanupPending())
            assertTrue(scheduler.dataClearCleanupError().orEmpty().contains("删除补跑凭据"))
            assertNotNull("old retry credential stays until confirmed removal",
                SharedPrefsScheduledRetryPersistence(context).snapshot()[wfOld.id])
            val newEpoch = h.taskEngine.currentDataEpoch()
            val wfNew = WorkflowDefinition(
                id = "wf_m1201r_retry_new",
                name = "新代次补跑清理流程",
                enabled = true,
                trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 7_200_000L),
                steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
            )
            h.db.saveWorkflow(wfNew)
            assertFalse("new schedule must wait for retry credential cleanup",
                scheduler.schedule(wfNew, now = now + 10, dataEpoch = newEpoch))
            failRemoveId = null
            assertTrue("cleanup retry clears old credential then schedules new",
                scheduler.schedule(wfNew, now = now + 10, dataEpoch = newEpoch))
            assertFalse(scheduler.dataClearCleanupPending())
            assertNull(SharedPrefsScheduledRetryPersistence(context).snapshot()[wfOld.id])
            assertNotNull(SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfNew.id])
            assertNull("old retry notification revoked",
                Shadows.shadowOf(nm).getNotification(
                    WorkflowMissedRunPolicy.notificationTag(wfOld.id),
                    WorkflowMissedRunPolicy.notificationId(wfOld.id),
                ))
        } finally {
            clearScheduledPrefs(context)
        }
    }

    @Test
    fun h1201ResidualUiReadFailurePreservesSnapshotAndRetries() {
        val context = app()
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf1 = WorkflowDefinition(
            id = "wf_h1201r_one",
            name = "读取失败保留流程一",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        val wf2 = wf1.copy(id = "wf_h1201r_two", name = "读取失败保留流程二")
        h.db.saveWorkflow(wf1)
        h.db.saveTask(
            TaskRecord(
                id = "t_h1201r_one",
                source = TaskSource.APP.wire,
                instruction = "历史保留一",
                status = TaskStatus.SUCCEEDED,
                createdAt = 1L,
                startedAt = 1L,
                finishedAt = 2L,
                resultSummary = "完成",
            )
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += scope
        val snapshots = UiDataSnapshots(h.db, h.taskEngine, scope)
        runBlocking { snapshots.refresh().join() }
        val epoch = h.taskEngine.currentDataEpoch()
        assertEquals(listOf(wf1.id), snapshots.workflows.value.workflows.map { it.id })
        val historyBefore = snapshots.history.value
        assertEquals(1, historyBefore.items.size)
        assertNull(snapshots.readFailure.value)

        // workflows list read failure must preserve both snapshots and expose unavailable state.
        h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_offline_h1201r")
        try {
            runBlocking { snapshots.refresh().join() }
            val failure = snapshots.readFailure.value ?: error("workflow read failure must be exposed")
            assertTrue(failure.unavailable)
            assertNotNull("workflows error must be named", failure.workflowsError)
            assertNull("history read succeeded", failure.historyError)
            assertEquals("failed refresh must not overwrite workflows snapshot",
                listOf(wf1.id), snapshots.workflows.value.workflows.map { it.id })
            assertEquals(epoch, snapshots.workflows.value.epoch)
            assertEquals(historyBefore, snapshots.history.value)
        } finally {
            h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_h1201r RENAME TO workflows")
        }
        h.db.saveWorkflow(wf2)
        runBlocking { snapshots.retry().join() }
        assertNull("successful retry clears failure", snapshots.readFailure.value)
        assertEquals(epoch, snapshots.workflows.value.epoch)
        assertEquals(setOf(wf1.id, wf2.id), snapshots.workflows.value.workflows.map { it.id }.toSet())
        assertEquals(1, snapshots.history.value.items.size)

        // history list read failure must also preserve the last valid snapshots.
        h.db.saveTask(
            TaskRecord(
                id = "t_h1201r_two",
                source = TaskSource.APP.wire,
                instruction = "历史保留二",
                status = TaskStatus.SUCCEEDED,
                createdAt = 3L,
                startedAt = 3L,
                finishedAt = 4L,
                resultSummary = "完成",
            )
        )
        runBlocking { snapshots.refresh().join() }
        val historyTwo = snapshots.history.value
        assertEquals(2, historyTwo.items.size)
        val workflowsTwo = snapshots.workflows.value
        h.db.writableDatabase.execSQL("ALTER TABLE tasks RENAME TO tasks_offline_h1201r")
        try {
            runBlocking { snapshots.refresh().join() }
            val failure = snapshots.readFailure.value ?: error("history read failure must be exposed")
            assertTrue(failure.unavailable)
            assertNotNull("history error must be named", failure.historyError)
            assertNull("workflows read succeeded", failure.workflowsError)
            assertEquals("failed refresh must not overwrite history snapshot", historyTwo, snapshots.history.value)
            assertEquals("failed refresh must not overwrite workflows snapshot", workflowsTwo, snapshots.workflows.value)
        } finally {
            h.db.writableDatabase.execSQL("ALTER TABLE tasks_offline_h1201r RENAME TO tasks")
        }
        h.db.saveTask(
            TaskRecord(
                id = "t_h1201r_three",
                source = TaskSource.APP.wire,
                instruction = "历史恢复三",
                status = TaskStatus.SUCCEEDED,
                createdAt = 5L,
                startedAt = 5L,
                finishedAt = 6L,
                resultSummary = "完成",
            )
        )
        runBlocking { snapshots.retry().join() }
        assertNull(snapshots.readFailure.value)
        assertEquals(3, snapshots.history.value.items.size)
        assertEquals(setOf(wf1.id, wf2.id), snapshots.workflows.value.workflows.map { it.id }.toSet())

        // Real empty result after clear still publishes an empty snapshot at the new epoch.
        h.mcpServer.clearAllState()
        val receipt = h.taskEngine.resetAfterDataCleared()
        assertTrue(receipt.cleared)
        val newEpoch = h.taskEngine.currentDataEpoch()
        assertTrue(newEpoch > epoch)
        runBlocking { snapshots.refresh().join() }
        assertNull(snapshots.readFailure.value)
        assertEquals(newEpoch, snapshots.workflows.value.epoch)
        assertTrue(snapshots.workflows.value.workflows.isEmpty())
        assertEquals(newEpoch, snapshots.history.value.epoch)
        assertTrue(snapshots.history.value.items.isEmpty())
    }

    @Test
    fun h1203CancelJournalLoadFailureKeepsStartupRecoveryFailClosedThenCloses() {
        val context = app()
        val db = AppDatabase(context)
        val now = System.currentTimeMillis()
        val internalId = "r_h1203_journal_load"
        val externalId = "t_h1203_journal_load"
        db.saveTask(
            TaskRecord(
                id = internalId,
                source = TaskSource.MCP.wire,
                instruction = "取消日志读取失败恢复任务",
                status = TaskStatus.RUNNING,
                createdAt = now,
                startedAt = now,
            )
        )
        db.saveMcpTaskAlias(externalId, internalId, now)
        val backing = SharedPrefsCancelMarkerJournal(context)
        backing.put(
            DurableCancelMarker(
                taskId = internalId,
                source = "mcp_stop",
                externalId = externalId,
                instruction = "取消日志读取失败恢复任务",
            )
        )
        var failSnapshot = true
        val journal = object : CancelMarkerJournal {
            override fun snapshot(): List<DurableCancelMarker> {
                if (failSnapshot) throw IllegalStateException("journal read failed")
                return backing.snapshot()
            }
            override fun put(marker: DurableCancelMarker) = backing.put(marker)
            override fun remove(taskId: String) = backing.remove(taskId)
            override fun clear() = backing.clear()
        }
        val h = harness(
            ScriptedProvider(listOf({ finishDecision("不应执行") })),
            database = db,
            cancelMarkerJournal = journal,
        )
        try {
            assertNotNull("journal load failure must keep startup recovery unavailable",
                h.taskEngine.startupRecoveryUnavailable())
            assertNull("failed journal load must not expose runnable/terminal status",
                h.taskEngine.statusFor(externalId))
            val row = db.getTask(internalId) ?: error("task row missing")
            assertEquals("startup recovery must stay fail-closed",
                TaskStatus.RUNNING, row.status)
            assertNull("row must not be marked interrupted", row.errorCode)

            failSnapshot = false
            waitUntil(5_000L) { h.taskEngine.statusFor(externalId)?.status == "cancelled" }
            val status = h.taskEngine.statusFor(externalId)
            assertEquals("cancelled", status?.status)
            assertEquals("mcp_stop", status?.cancelReason)
            assertTrue(status?.terminal == true)
            assertFalse(status?.compensationPending == true)
            val recovered = db.getTask(internalId)
            assertEquals(TaskStatus.CANCELLED, recovered?.status)
            assertEquals("mcp_stop", recovered?.cancelReason)
            assertTrue(recovered?.errorCode != "interrupted")
            assertEquals("alias preserved", internalId, db.getMcpTaskInternalId(externalId))
            assertTrue("journal cleared after closure",
                backing.snapshot().none { it.taskId == internalId })
        } finally {
            runCatching { backing.clear() }
            runCatching { db.close() }
        }
    }

    companion object {
        private var securityProviderNames: Set<String> = emptySet()

        @org.junit.BeforeClass
        @JvmStatic
        fun captureSecurityProviders() {
            securityProviderNames = java.security.Security.getProviders().map { it.name }.toSet()
        }

        @org.junit.AfterClass
        @JvmStatic
        fun restoreSecurityProviders() {
            // Robolectric installs Conscrypt/BC providers globally; restore JVM providers so pure
            // JVM TLS tests later in the same worker exercise the production JDK provider path.
            java.security.Security.getProviders()
                .map { it.name }
                .filter { it !in securityProviderNames }
                .forEach { java.security.Security.removeProvider(it) }
        }

        fun defaultSnapshot(
            elements: List<ScreenElement> = emptyList(),
            packageName: String = "com.android.settings",
            pageText: String = "设置",
            fingerprint: String = "fp-1",
            hasSensitiveField: Boolean = false,
        ): UiSnapshot = UiSnapshot(
            id = "s1",
            packageName = packageName,
            windowPackages = listOf(packageName),
            width = 1000,
            height = 1000,
            rotation = 0,
            timestamp = 1L,
            elements = elements,
            pageText = pageText,
            fingerprint = fingerprint,
            busy = false,
            hasSensitiveField = hasSensitiveField,
            secureProbed = true,
            windowIdentity = "id=1|title=Main|class=MainActivity",
            windowVersion = 1L,
            contentVersion = 1L,
        )
    }
}
