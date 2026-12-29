package dev.droidcue.app

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.LiveTargetScope
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.TargetLookupStatus
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.LockedRunsDisableResult
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowReadResult
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.LockCredentialClearOutcome
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.execution.RelockController
import dev.droidcue.app.execution.UnlockExecutor
import dev.droidcue.app.mcp.DbMcpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.mcp.McpServer
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.record.SegmentSink
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.DbMcpTaskAliasStore
import dev.droidcue.app.task.EpochWriteOutcome
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.LiveInstructionClassifier
import dev.droidcue.app.task.LiveSessionTracker
import dev.droidcue.app.task.SharedPrefsCancelMarkerJournal
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.ui.LockCredentialClearPolicy
import dev.droidcue.app.ui.WorkflowUiActions
import dev.droidcue.app.voice.DualStageRecognizer
import dev.droidcue.app.voice.SpeechEvent
import dev.droidcue.app.web.LiveSubmitResult
import dev.droidcue.app.web.WebLiveAudioEvent
import dev.droidcue.app.web.WebLiveAudioManager
import dev.droidcue.app.web.WebLiveAudioOpenResult
import dev.droidcue.app.web.WebLiveConnectionBinding
import dev.droidcue.app.web.WebLiveSession
import dev.droidcue.app.workflow.RetryValidationResult
import dev.droidcue.app.workflow.RunStart
import dev.droidcue.app.workflow.ScheduledPlanSnapshot
import dev.droidcue.app.workflow.ScheduledRetryPolicy
import dev.droidcue.app.workflow.ScheduledTriggerInstance
import dev.droidcue.app.workflow.ScheduledTriggerPersistence
import dev.droidcue.app.workflow.ScheduledTriggerReadResult
import dev.droidcue.app.workflow.SharedPrefsScheduledRetryPersistence
import dev.droidcue.app.workflow.SharedPrefsScheduledTriggerPersistence
import dev.droidcue.app.workflow.WorkflowMissedRunPolicy
import dev.droidcue.app.workflow.WorkflowRunner
import dev.droidcue.app.workflow.WorkflowScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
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
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Round20ReviewFixTest {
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
    }

    private val createdScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
        createdScopes.forEach { runCatching { it.cancel() } }
        dev.droidcue.app.service.TaskForegroundService.resetStateForTest()
        clearAllTestPrefs(app())
    }

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private fun clearAllTestPrefs(context: Context) {
        listOf(
            SharedPrefsCancelMarkerJournal.PREFS_NAME,
            SharedPrefsScheduledTriggerPersistence.PREFS_NAME,
            SharedPrefsScheduledRetryPersistence.PREFS_NAME,
        ).forEach { name ->
            runCatching { context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit() }
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) error("condition timeout after ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }

    private fun finishDecision(summary: String = "完成"): ModelDecision =
        ModelDecision(null, listOf(ModelToolCall("finish_1", "finish", buildJsonObject { put("summary", summary) })))

    private class ScriptedProvider(
        private val script: List<() -> ModelDecision>,
    ) : ModelProvider {
        override val displayName: String = "scripted"
        private val index = AtomicInteger(0)
        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            val i = index.getAndIncrement()
            val next = script.getOrNull(i) ?: script.last()
            return next()
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = error("complete not configured")
    }

    private class TestService : DroidCueAccessibilityService() {
        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult = CaptureResult.Ok(
            UiSnapshot(
                id = "s1",
                packageName = "com.android.settings",
                windowPackages = listOf("com.android.settings"),
                width = 1000,
                height = 1000,
                rotation = 0,
                timestamp = 1L,
                elements = emptyList(),
                pageText = "设置",
                fingerprint = "fp-1",
                busy = false,
                hasSensitiveField = false,
                secureProbed = true,
                windowIdentity = "id=1|title=Main|class=MainActivity",
                windowVersion = 1L,
                contentVersion = 1L,
            )
        )

        override suspend fun resolveLiveTargetScope(selector: Selector?): LiveTargetScope =
            LiveTargetScope(
                status = TargetLookupStatus.NOT_FOUND,
                target = null,
                elements = emptyList(),
                packageName = "com.android.settings",
                windowVersion = 1L,
                contentVersion = 1L,
                windowIdentity = "id=1|title=Main|class=MainActivity",
            )

        override suspend fun performGlobalAction(
            key: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            guard?.isCancelled?.invoke()?.let {
                if (it) return ActionResult.Failure("cancelled", cancelled = true)
            }
            return ActionResult.Success("已执行按键 $key", dispatched = true)
        }
    }

    private class NoRelock : RelockController {
        override fun isAdminActive(): Boolean = false
        override fun lockNow(): Boolean = false
    }

    private data class Harness(
        val context: Application,
        val db: AppDatabase,
        val settings: SettingsStore,
        val secure: SecureStore,
        val confirmation: ConfirmationManager,
        val gate: ExecutionGate,
        val provider: ModelProvider,
        val agent: AgentEngine,
        val runner: WorkflowRunner,
        val taskEngine: TaskEngine,
        val service: TestService,
    )

    private fun harness(
        provider: ModelProvider = ScriptedProvider(listOf({ finishDecision("未执行") })),
    ): Harness {
        val context = app()
        val db = AppDatabase(context)
        val settings = SettingsStore(context)
        val secure = SecureStore(context)
        val confirmation = ConfirmationManager(clock = { SystemClock.elapsedRealtime() })
        val gate = ExecutionGate()
        val lockManager = LockCredentialManager(context, secure, settings, db)
        val unlock = UnlockExecutor(context, lockManager)
        val service = Robolectric.buildService(TestService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val agent = AgentEngine(settings, secure, SafetyGate(), factory, null)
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
        )
        val aliasStore = DbMcpTaskAliasStore(db)
        val idempotency = McpIdempotencyStore(persistence = DbMcpIdempotencyPersistence(db))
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
            cancelMarkerJournal = SharedPrefsCancelMarkerJournal(context),
        )
        runner.onRunFinalized = { taskEngine.requestMcpQueueDrain() }
        runner.onDismissed = { taskEngine.requestMcpQueueDrain() }
        gate.onReleased = { taskEngine.requestMcpQueueDrain() }
        val mcpServer = McpServer(db, taskEngine, settings, secure, idempotency)
        return Harness(context, db, settings, secure, confirmation, gate, provider, agent, runner, taskEngine, service)
    }

    private fun workflow(
        id: String,
        name: String,
        enabled: Boolean = false,
        steps: List<WorkflowStep> = listOf(WorkflowStep(id = "s_$id", type = "press_key", key = "back", label = "返回")),
        trigger: Trigger = Trigger(),
        policy: WorkflowPolicy = WorkflowPolicy(),
    ): WorkflowDefinition = WorkflowDefinition(
        id = id,
        name = name,
        enabled = enabled,
        trigger = trigger,
        steps = steps,
        policy = policy,
    )

    // N-01: while submit holds dataWriteLock, stop releases the Web lock and start acquires it
    // and waits on LiveSessionTracker.begin -> dataWriteLock. Both threads must finish.
    @Test
    fun n01LiveGuardIsLockFreeInsideDataWriteLockAndStartHoldingWebLockFinishes() {
        val h = harness()
        val tracker = LiveSessionTracker(h.db)
        tracker.attachDataClearBarrier(h.taskEngine)
        val session = WebLiveSession(
            taskEngine = h.taskEngine,
            recordingController = RecordingController(SegmentSink {}),
            confirmationManager = h.confirmation,
            liveSessionTracker = tracker,
        )
        val inWriteLock = CountDownLatch(1)
        val releaseSubmit = CountDownLatch(1)
        val stopInHook = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        var submitThread: Thread? = null
        var stopThread: Thread? = null
        var startThread: Thread? = null
        try {
            assertTrue(session.start().ok)
            h.taskEngine.beforeAdmissionExtraGuardHook = {
                if (Thread.currentThread().name == "submit-n01") {
                    inWriteLock.countDown()
                    if (!releaseSubmit.await(5, TimeUnit.SECONDS)) error("submit pause timeout")
                }
            }
            val submitResult = AtomicReference<LiveSubmitResult?>()
            submitThread = Thread({
                submitResult.set(session.submitText("N01 并发指令"))
            }, "submit-n01").apply { isDaemon = true; start() }
            assertTrue("submit thread must hold dataWriteLock in extra guard",
                inWriteLock.await(3, TimeUnit.SECONDS))

            session.afterStopOwnershipReleaseHook = {
                if (Thread.currentThread().name == "stop-n01") {
                    stopInHook.countDown()
                    if (!releaseStop.await(5, TimeUnit.SECONDS)) error("stop pause timeout")
                }
            }
            val stopResult = AtomicReference<dev.droidcue.app.web.LiveStopResult?>()
            stopThread = Thread({
                stopResult.set(session.stop())
            }, "stop-n01").apply { isDaemon = true; start() }
            assertTrue("stop must release the Web lock", stopInHook.await(3, TimeUnit.SECONDS))
            assertFalse(session.active())

            val startResult = AtomicReference<dev.droidcue.app.web.LiveStartResult?>()
            startThread = Thread({
                startResult.set(session.start())
            }, "start-n01").apply { isDaemon = true; start() }
            // Let start acquire the Web lock and block inside liveSessionTracker.begin on dataWriteLock.
            Thread.sleep(100)
            assertTrue("start thread should be waiting on dataWriteLock", startThread.isAlive)

            releaseSubmit.countDown()
            submitThread.join(5_000)
            startThread.join(5_000)
            assertFalse("submit thread must finish (no Web lock inside dataWriteLock)", submitThread.isAlive)
            assertFalse("start thread holding Web lock must finish", startThread.isAlive)
            assertEquals("rejected", submitResult.get()?.action)
            assertNotNull("start result missing", startResult.get())

            releaseStop.countDown()
            stopThread.join(5_000)
            assertFalse("stop thread must finish", stopThread.isAlive)
            assertTrue("stop result missing", stopResult.get()?.ok == true)
            assertNull("rejected old instruction must not create a task",
                h.db.listTasks().firstOrNull { it.instruction == "N01 并发指令" })
        } finally {
            releaseSubmit.countDown()
            releaseStop.countDown()
            h.taskEngine.beforeAdmissionExtraGuardHook = null
            session.afterStopOwnershipReleaseHook = null
            submitThread?.join(2_000)
            stopThread?.join(2_000)
            startThread?.join(2_000)
            runCatching { session.stop() }
            runCatching { h.db.close() }
        }
    }

    // N-02: audio close clears partial/utterance via the dedicated path (permit already revoked)
    // and a reconnected stream captures the new pending confirmation instance.
    @Test
    fun n02AudioCloseClearsPartialUtteranceAndReconnectCapturesNewConfirmation() = runBlocking {
        val h = harness()
        val session = WebLiveSession(
            taskEngine = h.taskEngine,
            recordingController = RecordingController(SegmentSink {}),
            confirmationManager = h.confirmation,
        )
        val events = CopyOnWriteArrayList<WebLiveAudioEvent>()
        val connectionCount = AtomicInteger(0)
        val manager = WebLiveAudioManager(
            webLiveActive = { session.active() },
            phoneLiveActive = { false },
            speechReady = { true },
            recognizerFactory = {
                val index = connectionCount.getAndIncrement()
                object : DualStageRecognizer {
                    private val calls = AtomicInteger(0)
                    override val speechDetected: Boolean = true
                    override fun acceptSamples(samples: FloatArray): List<SpeechEvent> {
                        val call = calls.getAndIncrement()
                        if (call != 0) return emptyList()
                        return if (index == 0) {
                            listOf(SpeechEvent.SpeechStarted, SpeechEvent.Partial("打开设置"))
                        } else {
                            listOf(SpeechEvent.SpeechStarted, SpeechEvent.Final("允许"))
                        }
                    }
                    override fun flush(): List<SpeechEvent> = emptyList()
                    override fun cancelUtterance(): List<SpeechEvent> = emptyList()
                    override fun close() {}
                }
            },
            submitFinal = { LiveSubmitResult("rejected", "fallback") },
            updatePartial = {},
            captureConnectionBinding = { session.currentConnectionBinding() },
            submitFinalBound = { text, binding ->
                val b = binding as? WebLiveConnectionBinding
                if (b == null) LiveSubmitResult("rejected", "实时指令已结束")
                else session.submitFinal(text, b)
            },
            updatePartialBound = { text, binding ->
                (binding as? WebLiveConnectionBinding)?.let { session.updatePartial(text, it) }
            },
            onSpeechStartBound = { binding ->
                (binding as? WebLiveConnectionBinding)?.let { session.beginUtterance(it) }
            },
            onUtteranceAbandonedBound = { binding ->
                (binding as? WebLiveConnectionBinding)?.let { session.abandonUtterance(it) }
            },
            onConnectionClosedBound = { binding ->
                (binding as? WebLiveConnectionBinding)?.let { session.onAudioConnectionClosed(it) }
            },
        )
        fun requestConfirmation(): ConfirmationRequest = ConfirmationRequest(
            title = "要执行吗？",
            targetApp = "设置",
            action = "点击按钮",
            objectText = "按钮",
            riskLabel = "点击",
            riskNote = "必须确认",
            timeoutMs = 60_000L,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        createdScopes += scope
        try {
            assertTrue(session.start().ok)
            val choiceA = AtomicReference<ConfirmationChoice?>()
            scope.launch {
                choiceA.set(h.confirmation.request(requestConfirmation()))
            }
            waitUntil(3_000L) { h.confirmation.pending.value != null }
            val pendingA = h.confirmation.pending.value ?: error("confirmation A missing")

            val openA = manager.open { events += it } as? WebLiveAudioOpenResult.Ok
                ?: error("audio open A failed")
            openA.handle.feedPcm16(byteArrayOf(1, 0, 2, 0))
            waitUntil(3_000L) { session.state.value.partial == "打开设置" }

            // Direct socket close: permit is revoked before cleanup; partial/utterance must still clear.
            openA.handle.close()
            waitUntil(3_000L) { session.state.value.partial.isEmpty() }
            assertTrue("partial must be cleared after audio close", session.state.value.partial.isEmpty())

            // Replace pending confirmation A with B after closing the audio connection.
            assertTrue(h.confirmation.cancelInstance(pendingA.instanceId))
            waitUntil(3_000L) { h.confirmation.pending.value == null }
            val choiceB = AtomicReference<ConfirmationChoice?>()
            scope.launch {
                choiceB.set(h.confirmation.request(requestConfirmation()))
            }
            waitUntil(3_000L) { h.confirmation.pending.value != null }
            val pendingB = h.confirmation.pending.value ?: error("confirmation B missing")
            assertTrue(pendingA.instanceId != pendingB.instanceId)

            val openB = manager.open { events += it } as? WebLiveAudioOpenResult.Ok
                ?: error("audio reopen failed")
            openB.handle.feedPcm16(byteArrayOf(1, 0, 2, 0))
            waitUntil(4_000L) {
                events.any { it is WebLiveAudioEvent.Result && it.action == "confirmed" }
            }
            assertTrue("new confirmation B must be approved by the new utterance",
                events.any { it is WebLiveAudioEvent.Result && it.action == "confirmed" })
            waitUntil(3_000L) { h.confirmation.pending.value == null && choiceB.get() != null }
            assertEquals("confirmation B must be approved", ConfirmationChoice.APPROVED, choiceB.get())
            assertNull("confirmation B must be resolved", h.confirmation.pending.value)
        } finally {
            runCatching { manager.closeActive() }
            runCatching { session.stop() }
            runCatching { h.db.close() }
        }
    }

    // N-04: corrupt trigger payload + pending install keeps retry state; only Missing clears;
    // expired once corrupt plan still posts missed notification/retry credential.
    @Test
    fun n04CorruptTriggerPayloadKeepsPendingInstallAndExpiredOnceStillNotifies() {
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            val now = System.currentTimeMillis()
            val wf = WorkflowDefinition(
                id = "wf_n04_pending",
                name = "损坏触发计划流程",
                enabled = true,
                trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
                steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
            )
            h.db.saveWorkflow(wf)
            val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            val epoch = h.taskEngine.currentDataEpoch()
            try {
                var failArm = true
                scheduler.armHook = { if (failArm) throw IllegalStateException("alarm install failed") }
                assertFalse("schedule must report pending install",
                    scheduler.schedule(wf, now = now, dataEpoch = epoch))
                assertTrue(scheduler.alarmInstallPending(wf.id))

                val prefs = context.getSharedPreferences(
                    SharedPrefsScheduledTriggerPersistence.PREFS_NAME, Context.MODE_PRIVATE,
                )
                val corruptRaw = "{\"workflowId\":\"${wf.id}\",\"scheduledAt\":"
                assertTrue(prefs.edit().putString("scheduled_instance:${wf.id}", corruptRaw).commit())
                val persistence = SharedPrefsScheduledTriggerPersistence(context)
                assertTrue("truncated payload must read Corrupt",
                    persistence.read(wf.id) is ScheduledTriggerReadResult.Corrupt)

                failArm = false
                scheduler.armHook = null
                assertFalse("corrupt payload must keep pending install",
                    scheduler.retryPendingAlarmInstalls(now + 10))
                assertTrue("pending install must be preserved on Corrupt",
                    scheduler.alarmInstallPending(wf.id))
                assertTrue("retryable error must be exposed",
                    scheduler.alarmInstallError().orEmpty().isNotBlank())
                assertTrue("corrupt payload must not be deleted as Missing",
                    persistence.read(wf.id) is ScheduledTriggerReadResult.Corrupt)

                // Only a confirmed Missing clears the pending registration.
                assertTrue(prefs.edit().remove("scheduled_instance:${wf.id}").commit())
                assertTrue("confirmed Missing clears pending install",
                    scheduler.retryPendingAlarmInstalls(now + 20))
                assertFalse(scheduler.alarmInstallPending(wf.id))
            } finally {
                scheduler.armHook = null
                runCatching { h.db.close() }
            }
        }
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            val now = System.currentTimeMillis()
            val at = now - WorkflowMissedRunPolicy.GRACE_MS - 60_000L
            val wf = WorkflowDefinition(
                id = "wf_n04_once",
                name = "损坏一次性计划",
                enabled = true,
                trigger = Trigger(type = "schedule", kind = "once", atMillis = at),
                steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
            )
            h.db.saveWorkflow(wf)
            context.getSharedPreferences(
                SharedPrefsScheduledTriggerPersistence.PREFS_NAME, Context.MODE_PRIVATE,
            ).edit().putString("scheduled_instance:${wf.id}", "{broken-json").commit()
            context.getSystemService(NotificationManager::class.java).cancelAll()
            val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            try {
                scheduler.checkMissedRuns(now)
                val read = h.db.readWorkflow(wf.id)
                assertTrue("workflow must still exist", read is WorkflowReadResult.Found)
                assertFalse("once missed must auto-disable",
                    (read as WorkflowReadResult.Found).workflow.enabled)
                assertTrue("corrupt payload must be isolated/repaired",
                    SharedPrefsScheduledTriggerPersistence(context).read(wf.id) is ScheduledTriggerReadResult.Missing)
                val credential = SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id]
                assertNotNull("expired once corrupt plan must keep missed retry credential", credential)
                assertEquals(at, credential!!.scheduledAt)
                assertEquals(ScheduledRetryPolicy.KIND_MISSED, credential.kind)
                assertTrue("missed retry credential must remain claimable",
                    scheduler.validateRetryResult(
                        workflowId = wf.id,
                        scheduledAt = at,
                        triggerToken = credential.triggerToken,
                        workflowVersion = wf.version,
                        kind = ScheduledRetryPolicy.KIND_MISSED,
                        epoch = h.taskEngine.currentDataEpoch(),
                    ) is RetryValidationResult.Valid)
                val nm = context.getSystemService(NotificationManager::class.java)
                val notification = Shadows.shadowOf(nm).getNotification(
                    WorkflowMissedRunPolicy.notificationTag(wf.id),
                    WorkflowMissedRunPolicy.notificationId(wf.id),
                )
                assertNotNull("expired once corrupt plan must post not-executed notification", notification)
                val text = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                assertTrue("notification must include workflow name: $text", text.contains(wf.name))
            } finally {
                runCatching { h.db.close() }
            }
        }
    }

    // N-05: strict disable read/update and retryable credential clear.
    @Test
    fun n05DisableLockedRunsStrictReadCorruptionAndUpdateFailureRetry() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val manager = LockCredentialManager(context, h.secure, h.settings, h.db)
        val wf1 = workflow("wf_n05_1", "锁屏流程1", policy = WorkflowPolicy(allowLockedRun = true))
        val wf2 = workflow("wf_n05_2", "锁屏流程2", policy = WorkflowPolicy(allowLockedRun = true))
        h.db.saveWorkflow(wf1)
        h.db.saveWorkflow(wf2)
        try {
            // Storage read failure must not silently claim all locked runs disabled.
            h.settings.update { it.copy(lockCredentialType = "pin") }
            h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_offline_n05")
            val readFailure = runCatching { manager.clear() }
            assertTrue("clear must not throw on read failure: $readFailure", readFailure.isSuccess)
            val readOutcome = readFailure.getOrNull()
            assertTrue("read failure must return Failed: $readOutcome",
                readOutcome is LockCredentialClearOutcome.Failed)
            readOutcome as LockCredentialClearOutcome.Failed
            assertEquals("locked_runs_disable_unavailable", readOutcome.code)
            assertTrue(readOutcome.retryable)
            assertFalse(readOutcome.credentialCleared)
            assertFalse(readOutcome.lockedRunsDisabled)
            assertEquals("credential must stay on disable failure",
                "pin", h.settings.state.value.lockCredentialType)
            h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_n05 RENAME TO workflows")

            // Single corrupt row: readable rows are disabled, but clear is rejected/retryable.
            h.db.writableDatabase.execSQL(
                "UPDATE workflows SET definition_json = ? WHERE id = ?",
                arrayOf("{broken-json", wf2.id),
            )
            val corruptOutcome = runCatching { manager.clear() }.getOrNull()
            assertTrue("corrupt row must return Failed: $corruptOutcome",
                corruptOutcome is LockCredentialClearOutcome.Failed)
            corruptOutcome as LockCredentialClearOutcome.Failed
            assertEquals("locked_runs_corrupt", corruptOutcome.code)
            assertTrue(corruptOutcome.retryable)
            assertFalse(corruptOutcome.credentialCleared)
            assertEquals("credential must stay on corrupt workflow",
                "pin", h.settings.state.value.lockCredentialType)
            assertFalse("readable workflow should be disabled",
                h.db.getWorkflow(wf1.id)?.policy?.allowLockedRun == true)
            assertTrue("corrupt row must remain visible as Corrupt",
                h.db.readWorkflow(wf2.id) is WorkflowReadResult.Corrupt)

            // Repair corrupt row, then inject DB update failure: still no silent success/exception.
            h.db.saveWorkflow(wf2)
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_update_workflows_n05 BEFORE UPDATE ON workflows " +
                    "BEGIN SELECT RAISE(ABORT, 'update workflows failed'); END",
            )
            val updateOutcome = LockCredentialClearPolicy.clearCredentialOnlyDetailed(manager)
            assertTrue("update exception must be retryable Failed: $updateOutcome",
                updateOutcome is LockCredentialClearOutcome.Failed)
            updateOutcome as LockCredentialClearOutcome.Failed
            assertEquals("locked_runs_disable_unavailable", updateOutcome.code)
            assertTrue(updateOutcome.retryable)
            assertFalse(updateOutcome.credentialCleared)
            assertEquals("pin", h.settings.state.value.lockCredentialType)
            assertTrue("workflow state unchanged on update failure",
                h.db.getWorkflow(wf2.id)?.policy?.allowLockedRun == true)
            h.db.writableDatabase.execSQL("DROP TRIGGER fail_update_workflows_n05")

            assertTrue("retry after repairing DB must succeed",
                LockCredentialClearPolicy.clearCredentialOnly(manager))
            assertEquals("none", h.settings.state.value.lockCredentialType)
            assertFalse(h.db.getWorkflow(wf1.id)?.policy?.allowLockedRun == true)
            assertFalse(h.db.getWorkflow(wf2.id)?.policy?.allowLockedRun == true)
            assertTrue("direct disable result is ok", h.db.disableAllLockedRuns().ok)
        } finally {
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_update_workflows_n05") }
            runCatching { h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_n05 RENAME TO workflows") }
            runCatching { h.db.close() }
        }
    }

    // L-01: independent runner terminal save UNAVAILABLE keeps a pending retry; after a failed
    // clear (epoch unchanged) the DB terminal status matches the memory terminal state.
    @Test
    fun l01IndependentRunnerTerminalSaveRetriesAfterUnavailableAndClearFailure() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val wf = workflow(
            "wf_l01",
            "独立终态补偿流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val failTerminal = AtomicBoolean(false)
        h.runner.attachDataWriteBarrier(
            currentEpoch = { h.taskEngine.currentDataEpoch() },
            write = { epoch, block ->
                if (failTerminal.get()) {
                    EpochWriteOutcome.UNAVAILABLE
                } else {
                    h.taskEngine.writeWorkflowEpoch(epoch, block)
                }
            },
            awaitSettle = { h.taskEngine.awaitDataClearSettled() },
            isFrozen = { h.taskEngine.isDataClearFrozen() },
        )
        h.runner.beforeFinalizeSaveHook = { failTerminal.set(true) }
        val epochBefore = h.taskEngine.currentDataEpoch()
        var runId: String? = null
        try {
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_clear_runs_l01 BEFORE DELETE ON runs " +
                    "BEGIN SELECT RAISE(ABORT, 'clear runs failed'); END",
            )
            val started = h.runner.run(wf, recordRun = true)
            assertTrue("run must start: $started", started is RunStart.Started)
            runId = (started as RunStart.Started).runId
            waitUntil(5_000L) { !h.gate.isHeld() }
            waitUntil(3_000L) { h.runner.current.value?.status == TaskStatus.SUCCEEDED }
            // Terminal save is still UNAVAILABLE -> DB row remains RUNNING while pending retry waits.
            assertEquals(TaskStatus.RUNNING, h.db.getRun(runId)?.status)

            // Clear fails (delete trigger): epoch is unchanged, old generation stays valid.
            var clearReceipt: dev.droidcue.app.task.DataClearReceipt? = null
            val clearDone = CountDownLatch(1)
            val clearThread = Thread({
                clearReceipt = h.taskEngine.resetAfterDataCleared()
                clearDone.countDown()
            }, "clear-l01").apply { isDaemon = true; start() }
            assertTrue("failed clear must finish", clearDone.await(5, TimeUnit.SECONDS))
            clearThread.join(2_000)
            assertFalse("clear must fail via trigger", clearReceipt?.cleared == true)
            assertEquals("failed clear must not advance epoch", epochBefore, h.taskEngine.currentDataEpoch())
            assertEquals("DB row stays RUNNING until retry persists",
                TaskStatus.RUNNING, h.db.getRun(runId)?.status)

            // Barrier becomes available again -> pending terminal save retries to the SAME terminal.
            h.db.writableDatabase.execSQL("DROP TRIGGER fail_clear_runs_l01")
            failTerminal.set(false)
            waitUntil(5_000L) { h.db.getRun(runId)?.status == TaskStatus.SUCCEEDED }
            assertEquals(TaskStatus.SUCCEEDED, h.db.getRun(runId)?.status)
            assertEquals(TaskStatus.SUCCEEDED, h.runner.current.value?.status)
        } finally {
            h.runner.beforeFinalizeSaveHook = null
            failTerminal.set(false)
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_clear_runs_l01") }
            runCatching { h.runner.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    // M-2: corrupt recurring trigger payload applies the Found missed/grace decision for daily,
    // workdays and interval; daily grace keeps original time, daily missed posts notification +
    // credential, workdays missed advances to next workday, interval schedules fresh.
    @Test
    fun m2CorruptRecurringTriggerGraceRepairAndMissedNotification() {
        fun localTime(year: Int, month0: Int, day: Int, hour: Int, minute: Int = 0): Long =
            java.util.Calendar.getInstance().apply {
                clear()
                set(year, month0, day, hour, minute, 0)
            }.timeInMillis
        fun freshHarness(): Harness {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            return harness()
        }
        fun corruptPayload(context: Context, workflowId: String) {
            val prefs = context.getSharedPreferences(
                SharedPrefsScheduledTriggerPersistence.PREFS_NAME, Context.MODE_PRIVATE,
            )
            assertTrue(
                "corrupt payload must persist",
                prefs.edit().putString("scheduled_instance:$workflowId", "{broken-json").commit(),
            )
        }
        fun workflowAt(
            id: String,
            name: String,
            trigger: Trigger,
            updatedAt: Long,
        ): WorkflowDefinition = WorkflowDefinition(
            id = id,
            name = name,
            enabled = true,
            trigger = trigger,
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
            updatedAt = updatedAt,
        )

        // Daily within grace: repair with the ORIGINAL scheduled time (not tomorrow), no notification.
        run {
            val h = freshHarness()
            val context = app()
            val scheduledAt = localTime(2026, 0, 15, 8)
            val now = scheduledAt + 2 * 60_000L
            val wf = workflowAt(
                "wf_m2_daily_grace", "每日宽限修复",
                Trigger(type = "schedule", kind = "daily", time = "08:00"),
                updatedAt = scheduledAt - 60_000L,
            )
            try {
                h.db.saveWorkflow(wf)
                corruptPayload(context, wf.id)
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.cancelAll()
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                scheduler.checkMissedRuns(now)
                val stored = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertNotNull("daily grace corrupt plan must be repaired/persisted", stored)
                assertEquals("daily grace must keep original scheduled time", scheduledAt, stored!!.scheduledAt)
                assertTrue("repaired plan must bind current workflow", stored.matchesWorkflow(wf))
                val alarm = context.getSystemService(android.app.AlarmManager::class.java) as android.app.AlarmManager
                assertTrue("repaired grace plan must arm alarm",
                    Shadows.shadowOf(alarm).scheduledAlarms.isNotEmpty())
                assertNull("daily grace repair must not post missed notification",
                    Shadows.shadowOf(nm).getNotification(
                        WorkflowMissedRunPolicy.notificationTag(wf.id),
                        WorkflowMissedRunPolicy.notificationId(wf.id),
                    ))
                assertNull("daily grace repair must not create missed credential",
                    SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
                scheduler.checkMissedRuns(now + 30_000L)
                val again = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertEquals("second patrol inside grace keeps repaired token", stored.token, again?.token)
                assertEquals(scheduledAt, again?.scheduledAt)
            } finally {
                runCatching { h.db.close() }
            }
        }

        // Daily beyond grace: synthetic missed consumption posts notification + retry credential and
        // advances to tomorrow, same as a normal Found missed run.
        run {
            val h = freshHarness()
            val context = app()
            val scheduledAt = localTime(2026, 0, 15, 8)
            val now = scheduledAt + WorkflowMissedRunPolicy.GRACE_MS + 60_000L
            val wf = workflowAt(
                "wf_m2_daily_missed", "每日损坏漏跑",
                Trigger(type = "schedule", kind = "daily", time = "08:00"),
                updatedAt = scheduledAt - 60_000L,
            )
            try {
                h.db.saveWorkflow(wf)
                corruptPayload(context, wf.id)
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.cancelAll()
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                scheduler.checkMissedRuns(now)
                val stored = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertNotNull("daily missed must persist next instance", stored)
                assertEquals(localTime(2026, 0, 16, 8), stored!!.scheduledAt)
                assertTrue(stored.matchesWorkflow(wf))
                val credential = SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id]
                assertNotNull("daily missed corrupt plan must register retry credential", credential)
                assertEquals(scheduledAt, credential!!.scheduledAt)
                assertEquals(ScheduledRetryPolicy.KIND_MISSED, credential.kind)
                val notification = Shadows.shadowOf(nm).getNotification(
                    WorkflowMissedRunPolicy.notificationTag(wf.id),
                    WorkflowMissedRunPolicy.notificationId(wf.id),
                )
                assertNotNull("daily missed corrupt plan must post not-executed notification", notification)
                val text = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                assertTrue("notification must include workflow name: $text", text.contains(wf.name))
                val latest = h.db.readWorkflow(wf.id)
                assertTrue("recurring workflow must stay enabled",
                    latest is WorkflowReadResult.Found && latest.workflow.enabled)
                scheduler.checkMissedRuns(now + 10_000L)
                val after = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertEquals("repeated patrol must not rotate/claim again", stored.token, after?.token)
                assertEquals(localTime(2026, 0, 16, 8), after?.scheduledAt)
            } finally {
                runCatching { h.db.close() }
            }
        }

        // Workdays corrupt missed: Thursday 08:06 claims Thursday 08:00 and advances to Friday 08:00.
        run {
            val h = freshHarness()
            val context = app()
            val scheduledAt = localTime(2026, 0, 15, 8)
            val day = java.util.Calendar.getInstance().apply { timeInMillis = scheduledAt }.get(java.util.Calendar.DAY_OF_WEEK)
            assertEquals(java.util.Calendar.THURSDAY, day)
            val now = scheduledAt + WorkflowMissedRunPolicy.GRACE_MS + 60_000L
            val wf = workflowAt(
                "wf_m2_workdays_missed", "工作日损坏漏跑",
                Trigger(type = "schedule", kind = "workdays", time = "08:00"),
                updatedAt = scheduledAt - 60_000L,
            )
            try {
                h.db.saveWorkflow(wf)
                corruptPayload(context, wf.id)
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.cancelAll()
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                scheduler.checkMissedRuns(now)
                val stored = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertNotNull("workdays missed must persist next instance", stored)
                assertEquals(localTime(2026, 0, 16, 8), stored!!.scheduledAt)
                val credential = SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id]
                assertNotNull("workdays missed corrupt plan must register retry credential", credential)
                assertEquals(scheduledAt, credential!!.scheduledAt)
                assertEquals(ScheduledRetryPolicy.KIND_MISSED, credential.kind)
                assertNotNull(
                    "workdays missed corrupt plan must post notification",
                    Shadows.shadowOf(nm).getNotification(
                        WorkflowMissedRunPolicy.notificationTag(wf.id),
                        WorkflowMissedRunPolicy.notificationId(wf.id),
                    ),
                )
            } finally {
                runCatching { h.db.close() }
            }
        }

        // M-2 residual (v0.15.25): workflow saved/enabled exactly at today's HH:mm slot
        // (updatedAt == at) is treated like saved-after-slot: schedule fresh, never repair or miss.
        run {
            val h = freshHarness()
            val context = app()
            val scheduledAt = localTime(2026, 0, 15, 8)
            val wf = workflowAt(
                "wf_m2_daily_at_slot_grace", "今日槽位时刻保存宽限",
                Trigger(type = "schedule", kind = "daily", time = "08:00"),
                updatedAt = scheduledAt,
            )
            try {
                h.db.saveWorkflow(wf)
                corruptPayload(context, wf.id)
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.cancelAll()
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                scheduler.checkMissedRuns(scheduledAt + 2 * 60_000L)
                val stored = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertNotNull("at-slot corrupt plan must persist fresh plan", stored)
                assertEquals("at-slot within grace must schedule tomorrow",
                    localTime(2026, 0, 16, 8), stored!!.scheduledAt)
                assertTrue(stored.matchesWorkflow(wf))
                assertNull("at-slot within grace must not post missed notification",
                    Shadows.shadowOf(nm).getNotification(
                        WorkflowMissedRunPolicy.notificationTag(wf.id),
                        WorkflowMissedRunPolicy.notificationId(wf.id),
                    ))
                assertNull("at-slot within grace must not create missed credential",
                    SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
            } finally {
                runCatching { h.db.close() }
            }
        }
        run {
            val h = freshHarness()
            val context = app()
            val scheduledAt = localTime(2026, 0, 15, 8)
            val beyondGrace = scheduledAt + 6 * 60_000L
            val wf = workflowAt(
                "wf_m2_workdays_at_slot_missed", "工作日槽位时刻保存超宽限",
                Trigger(type = "schedule", kind = "workdays", time = "08:00"),
                updatedAt = scheduledAt,
            )
            try {
                h.db.saveWorkflow(wf)
                corruptPayload(context, wf.id)
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.cancelAll()
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                scheduler.checkMissedRuns(beyondGrace)
                val stored = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertNotNull("workdays at-slot beyond grace must persist fresh plan", stored)
                assertEquals("workdays at-slot beyond grace must schedule next day",
                    localTime(2026, 0, 16, 8), stored!!.scheduledAt)
                assertTrue(stored.matchesWorkflow(wf))
                assertNull("workdays at-slot beyond grace must not post missed notification",
                    Shadows.shadowOf(nm).getNotification(
                        WorkflowMissedRunPolicy.notificationTag(wf.id),
                        WorkflowMissedRunPolicy.notificationId(wf.id),
                    ))
                assertNull("workdays at-slot beyond grace must not create missed credential",
                    SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
            } finally {
                runCatching { h.db.close() }
            }
        }

        // M-2 residual: daily workflow saved/enabled after today's slot (updatedAt > today's
        // HH:mm) must schedule fresh, not repair today's past slot or fabricate a missed run.
        run {
            val h = freshHarness()
            val context = app()
            val scheduledAt = localTime(2026, 0, 15, 8)
            val savedAt = scheduledAt + 60_000L
            val now = savedAt + 60_000L // inside the 08:00 grace window
            val wf = workflowAt(
                "wf_m2_daily_saved_after_slot_grace", "今日槽位后保存宽限",
                Trigger(type = "schedule", kind = "daily", time = "08:00"),
                updatedAt = savedAt,
            )
            try {
                h.db.saveWorkflow(wf)
                corruptPayload(context, wf.id)
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.cancelAll()
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                scheduler.checkMissedRuns(now)
                val stored = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertNotNull("saved-after-slot must persist fresh plan", stored)
                assertEquals("saved-after-slot within grace must schedule tomorrow",
                    localTime(2026, 0, 16, 8), stored!!.scheduledAt)
                assertTrue(stored.matchesWorkflow(wf))
                assertNull("saved-after-slot must not post missed notification",
                    Shadows.shadowOf(nm).getNotification(
                        WorkflowMissedRunPolicy.notificationTag(wf.id),
                        WorkflowMissedRunPolicy.notificationId(wf.id),
                    ))
                assertNull("saved-after-slot must not create missed credential",
                    SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
            } finally {
                runCatching { h.db.close() }
            }
        }

        run {
            val h = freshHarness()
            val context = app()
            val scheduledAt = localTime(2026, 0, 15, 8)
            val savedAt = localTime(2026, 0, 15, 10, 0)
            val now = localTime(2026, 0, 15, 10, 5) // beyond the 08:05 grace boundary
            val wf = workflowAt(
                "wf_m2_daily_saved_after_slot_missed", "今日槽位后保存超宽限",
                Trigger(type = "schedule", kind = "daily", time = "08:00"),
                updatedAt = savedAt,
            )
            try {
                h.db.saveWorkflow(wf)
                corruptPayload(context, wf.id)
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.cancelAll()
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                scheduler.checkMissedRuns(now)
                val stored = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertNotNull("saved-after-slot beyond grace must persist fresh plan", stored)
                assertEquals("saved-after-slot beyond grace must schedule tomorrow",
                    localTime(2026, 0, 16, 8), stored!!.scheduledAt)
                assertTrue(stored.matchesWorkflow(wf))
                assertNull("saved-after-slot beyond grace must not post false missed notification",
                    Shadows.shadowOf(nm).getNotification(
                        WorkflowMissedRunPolicy.notificationTag(wf.id),
                        WorkflowMissedRunPolicy.notificationId(wf.id),
                    ))
                assertNull("saved-after-slot beyond grace must not create missed credential",
                    SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
            } finally {
                runCatching { h.db.close() }
            }
        }

        // M-2 residual workdays cross-weekend: saved Sunday after Friday's workday slot; corrupt
        // on Sunday/Monday-before-slot must not report Friday as missed.
        run {
            val h = freshHarness()
            val context = app()
            val sundaySaved = localTime(2026, 0, 18, 10, 0)
            val mondaySlot = localTime(2026, 0, 19, 8, 0)
            val wf = workflowAt(
                "wf_m2_workdays_weekend", "工作日跨周末损坏",
                Trigger(type = "schedule", kind = "workdays", time = "08:00"),
                updatedAt = sundaySaved,
            )
            try {
                h.db.saveWorkflow(wf)
                corruptPayload(context, wf.id)
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.cancelAll()
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                scheduler.checkMissedRuns(sundaySaved + 2 * 60_000L)
                val stored = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertNotNull("weekend corrupt workdays must persist fresh plan", stored)
                assertEquals("weekend corrupt workdays must schedule Monday",
                    mondaySlot, stored!!.scheduledAt)
                assertTrue(stored.matchesWorkflow(wf))
                assertNull("weekend corrupt workdays must not fabricate missed notification",
                    Shadows.shadowOf(nm).getNotification(
                        WorkflowMissedRunPolicy.notificationTag(wf.id),
                        WorkflowMissedRunPolicy.notificationId(wf.id),
                    ))
                assertNull("weekend corrupt workdays must not create missed credential",
                    SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
            } finally {
                runCatching { h.db.close() }
            }
        }

        // Interval corrupt: no wall-clock anchor -> fresh interval from now, no false missed.
        run {
            val h = freshHarness()
            val context = app()
            val now = localTime(2026, 0, 15, 10, 2)
            val wf = workflowAt(
                "wf_m2_interval", "间隔损坏计划",
                Trigger(type = "schedule", kind = "interval", intervalMinutes = 60),
                updatedAt = now - 60_000L,
            )
            try {
                h.db.saveWorkflow(wf)
                corruptPayload(context, wf.id)
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.cancelAll()
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                scheduler.checkMissedRuns(now)
                val stored = (SharedPrefsScheduledTriggerPersistence(context).read(wf.id)
                    as? ScheduledTriggerReadResult.Found)?.instance
                assertNotNull("interval corrupt plan must schedule fresh", stored)
                assertEquals(now + 60 * 60_000L, stored!!.scheduledAt)
                assertNull("interval corrupt plan must not post false missed notification",
                    Shadows.shadowOf(nm).getNotification(
                        WorkflowMissedRunPolicy.notificationTag(wf.id),
                        WorkflowMissedRunPolicy.notificationId(wf.id),
                    ))
                assertNull("interval corrupt plan must not create missed credential",
                    SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
            } finally {
                runCatching { h.db.close() }
            }
        }
    }

    // L-1: a new pending terminal record registered while the old retry job is exiting must not
    // be orphaned; its DB run row must reach the terminal state.
    @Test
    fun l01TerminalRetryExitWindowDoesNotOrphanNewPendingSave() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val wf = workflow(
            "wf_l01_exit",
            "终态重试退出窗口",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val failTerminal = AtomicBoolean(false)
        h.runner.attachDataWriteBarrier(
            currentEpoch = { h.taskEngine.currentDataEpoch() },
            write = { epoch, block ->
                if (failTerminal.get()) {
                    EpochWriteOutcome.UNAVAILABLE
                } else {
                    h.taskEngine.writeWorkflowEpoch(epoch, block)
                }
            },
            awaitSettle = { h.taskEngine.awaitDataClearSettled() },
            isFrozen = { h.taskEngine.isDataClearFrozen() },
        )
        h.runner.beforeFinalizeSaveHook = { failTerminal.set(true) }
        val exitReached = CountDownLatch(1)
        val releaseExit = CountDownLatch(1)
        val hookOnce = AtomicBoolean(false)
        h.runner.afterTerminalRetryExitHook = {
            if (hookOnce.compareAndSet(false, true)) {
                exitReached.countDown()
                if (!releaseExit.await(5, TimeUnit.SECONDS)) error("terminal exit hook timeout")
            }
        }
        var run1: String? = null
        var run2: String? = null
        try {
            val started1 = h.runner.run(wf, recordRun = true)
            assertTrue("run1 must start: $started1", started1 is RunStart.Started)
            run1 = (started1 as RunStart.Started).runId
            waitUntil(5_000L) { !h.gate.isHeld() }
            waitUntil(3_000L) { h.runner.current.value?.status == TaskStatus.SUCCEEDED }
            // Allow the retry job to persist run1 and pause right after it clears its own reference.
            failTerminal.set(false)
            assertTrue("retry job must reach exit window", exitReached.await(5, TimeUnit.SECONDS))
            waitUntil(3_000L) { h.db.getRun(run1)?.status == TaskStatus.SUCCEEDED }

            // Start run2 while the old retry job is still paused before returning.
            val started2 = h.runner.run(wf, recordRun = true)
            assertTrue("run2 must start: $started2", started2 is RunStart.Started)
            run2 = (started2 as RunStart.Started).runId
            waitUntil(5_000L) { !h.gate.isHeld() }
            waitUntil(3_000L) { h.runner.current.value?.status == TaskStatus.SUCCEEDED }
            assertEquals("run2 terminal save must be pending retry", TaskStatus.RUNNING, h.db.getRun(run2)?.status)
            releaseExit.countDown()
            Thread.sleep(150)
            assertEquals("old job exit must not orphan run2 pending save",
                TaskStatus.RUNNING, h.db.getRun(run2)?.status)
            failTerminal.set(false)
            waitUntil(5_000L) { h.db.getRun(run2)?.status == TaskStatus.SUCCEEDED }
            assertEquals(TaskStatus.SUCCEEDED, h.db.getRun(run1)?.status)
            assertEquals(TaskStatus.SUCCEEDED, h.db.getRun(run2)?.status)
        } finally {
            releaseExit.countDown()
            h.runner.afterTerminalRetryExitHook = null
            h.runner.beforeFinalizeSaveHook = null
            failTerminal.set(false)
            runCatching { h.runner.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    // Low #3 residual (v0.15.25): failed delete rollback with Missing snapshot and unreadable
    // workflow row (originalWorkflow == null) must still revoke a residual PendingIntent/alarm.
    @Test
    fun l03DeleteRollbackMissingWithoutWorkflowCancelsResidualAlarm() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val now = System.currentTimeMillis()
        val prefs = context.getSharedPreferences(
            SharedPrefsScheduledTriggerPersistence.PREFS_NAME, Context.MODE_PRIVATE,
        )
        val alarmManager = context.getSystemService(android.app.AlarmManager::class.java) as android.app.AlarmManager
        val shadowAlarm = Shadows.shadowOf(alarmManager)
        val epoch = h.taskEngine.currentDataEpoch()
        try {
            val id = "wf_l03_delete_missing"
            val wf = WorkflowDefinition(
                id = id,
                name = "缺失快照回滚 $id",
                enabled = true,
                trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
                steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
            )
            h.db.saveWorkflow(wf)
            val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            assertTrue("schedule must install plan for $id", scheduler.schedule(wf, now = now, dataEpoch = epoch))
            assertTrue("alarm installed before crash-residual fixture", shadowAlarm.scheduledAlarms.isNotEmpty())
            // Simulate a crash window: trigger payload gone (Missing) while alarm/PendingIntent remains.
            assertTrue(prefs.edit().remove("scheduled_instance:$id").commit())
            assertTrue(
                "snapshot must expose Missing with workflow id",
                scheduler.scheduledPlanSnapshot(id) == ScheduledPlanSnapshot.Missing(id),
            )
            // Corrupt the workflow row so both readWorkflow calls fail to return Found -> null.
            h.db.writableDatabase.execSQL(
                "UPDATE workflows SET definition_json = ? WHERE id = ?",
                arrayOf("{broken-workflow-json", id),
            )
            assertTrue(h.db.readWorkflow(id) is WorkflowReadResult.Corrupt)
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_delete_workflow_l03 BEFORE DELETE ON workflows " +
                    "BEGIN SELECT RAISE(ABORT, 'delete workflow failed'); END",
            )
            try {
                assertFalse(
                    "failed DB delete must return false",
                    WorkflowUiActions.deleteWorkflow(h.taskEngine, h.db, scheduler, id, epoch),
                )
                assertTrue(
                    "Missing rollback with null workflow must cancel residual alarm",
                    shadowAlarm.scheduledAlarms.isEmpty(),
                )
                assertTrue(
                    "Missing snapshot must stay absent",
                    SharedPrefsScheduledTriggerPersistence(context).read(id) is ScheduledTriggerReadResult.Missing,
                )
            } finally {
                h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_delete_workflow_l03")
            }
        } finally {
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_delete_workflow_l03") }
            runCatching { h.db.close() }
        }
    }

    // L-2: corrupt trigger payload is never folded into Missing/null for stale revalidate or delete
    // snapshots: stale Corrupt clears + cancels old alarm, Unavailable preserves it, and delete
    // rollback leaves corrupt payload isolated for patrol instead of restoring a fabricated plan.
    @Test
    fun l02CorruptTriggerReadIsNotFoldedForStaleRevalidateAndDeleteRollback() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val now = System.currentTimeMillis()
        val prefs = context.getSharedPreferences(
            SharedPrefsScheduledTriggerPersistence.PREFS_NAME, Context.MODE_PRIVATE,
        )
        val realPersistence = SharedPrefsScheduledTriggerPersistence(context)
        val alarmManager = context.getSystemService(android.app.AlarmManager::class.java) as android.app.AlarmManager
        val shadowAlarm = Shadows.shadowOf(alarmManager)
        val epoch = h.taskEngine.currentDataEpoch()
        try {
            fun installPlan(id: String): Pair<WorkflowDefinition, ScheduledTriggerInstance> {
                val wf = WorkflowDefinition(
                    id = id,
                    name = "损坏调度 $id",
                    enabled = true,
                    trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
                    steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
                )
                h.db.saveWorkflow(wf)
                val base = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                assertTrue("schedule must install plan for $id", base.schedule(wf, now = now, dataEpoch = epoch))
                val instance = realPersistence.snapshot()[id] ?: error("original plan missing for $id")
                return wf to instance
            }
            fun staleWrapper(
                wf: WorkflowDefinition,
                original: ScheduledTriggerInstance,
                secondRead: () -> ScheduledTriggerReadResult,
            ): ScheduledTriggerPersistence {
                val reads = AtomicInteger(0)
                return object : ScheduledTriggerPersistence {
                    override fun read(workflowId: String): ScheduledTriggerReadResult {
                        if (reads.incrementAndGet() == 1) {
                            // Simulate a concurrent UI save/disable between patrol's first read
                            // and the in-barrier revalidate read.
                            h.db.saveWorkflow(wf.copy(enabled = false, version = 2, updatedAt = wf.updatedAt + 1))
                            return ScheduledTriggerReadResult.Found(original)
                        }
                        return secondRead()
                    }
                    override fun write(instance: ScheduledTriggerInstance) = realPersistence.write(instance)
                    override fun remove(workflowId: String) = realPersistence.remove(workflowId)
                    override fun snapshot(): Map<String, ScheduledTriggerInstance> = realPersistence.snapshot()
                    override fun snapshotIds(): Set<String> = realPersistence.snapshotIds()
                }
            }

            // Stale revalidate + Corrupt: clear corrupt payload and cancel stale alarm.
            val (wfCorrupt, instanceCorrupt) = installPlan("wf_l02_stale_corrupt")
            assertTrue(prefs.edit().putString("scheduled_instance:${wfCorrupt.id}", "{broken-json").commit())
            assertTrue("alarm installed before stale patrol", shadowAlarm.scheduledAlarms.isNotEmpty())
            val corruptScheduler = WorkflowScheduler(
                context, h.db,
                triggerPersistence = staleWrapper(wfCorrupt, instanceCorrupt) {
                    ScheduledTriggerReadResult.Corrupt
                },
                dataBarrier = h.taskEngine,
            )
            corruptScheduler.checkMissedRuns(now)
            assertTrue("stale corrupt trigger must be cleared",
                realPersistence.read(wfCorrupt.id) is ScheduledTriggerReadResult.Missing)
            assertTrue("stale corrupt trigger must cancel old alarm", shadowAlarm.scheduledAlarms.isEmpty())

            // Stale revalidate + Missing: confirmed missing payload must still revoke a residual
            // alarm/PendingIntent left behind by a crash window.
            val (wfMissing, instanceMissing) = installPlan("wf_l02_stale_missing")
            assertTrue("alarm installed before missing patrol", shadowAlarm.scheduledAlarms.isNotEmpty())
            val missingScheduler = WorkflowScheduler(
                context, h.db,
                triggerPersistence = staleWrapper(wfMissing, instanceMissing) {
                    realPersistence.remove(wfMissing.id)
                    ScheduledTriggerReadResult.Missing
                },
                dataBarrier = h.taskEngine,
            )
            missingScheduler.checkMissedRuns(now)
            assertTrue("stale missing trigger must cancel residual alarm",
                shadowAlarm.scheduledAlarms.isEmpty())
            assertTrue("stale missing trigger must stay absent",
                realPersistence.read(wfMissing.id) is ScheduledTriggerReadResult.Missing)

            // Stale revalidate + Unavailable: preserve corrupt payload and alarm for later retry.
            val (wfUnavailable, instanceUnavailable) = installPlan("wf_l02_stale_unavailable")
            assertTrue(prefs.edit().putString("scheduled_instance:${wfUnavailable.id}", "{broken-json").commit())
            assertTrue("alarm installed before unavailable patrol", shadowAlarm.scheduledAlarms.size == 1)
            val unavailableScheduler = WorkflowScheduler(
                context, h.db,
                triggerPersistence = staleWrapper(wfUnavailable, instanceUnavailable) {
                    ScheduledTriggerReadResult.Unavailable(java.io.IOException("trigger read failed"))
                },
                dataBarrier = h.taskEngine,
            )
            unavailableScheduler.checkMissedRuns(now)
            assertTrue("unavailable read must not clear corrupt payload",
                realPersistence.read(wfUnavailable.id) is ScheduledTriggerReadResult.Corrupt)
            assertEquals("unavailable read must keep alarm", 1, shadowAlarm.scheduledAlarms.size)
            assertTrue("snapshot must keep Corrupt id",
                WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                    .scheduledPlanSnapshot(wfUnavailable.id) is ScheduledPlanSnapshot.Corrupt)
            assertTrue("cleanup unavailable fixture",
                WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine).cancel(wfUnavailable.id, epoch))
            waitUntil(2_000L) { shadowAlarm.scheduledAlarms.isEmpty() }

            // Delete rollback with corrupt snapshot: DB delete failure must leave corrupt payload
            // untouched (never restored/fabricated as a valid instance) and revoke residual alarm.
            val (wfDelete, _) = installPlan("wf_l02_delete_corrupt")
            assertTrue(prefs.edit().putString("scheduled_instance:${wfDelete.id}", "{broken-json").commit())
            assertTrue("alarm installed before corrupt delete rollback",
                shadowAlarm.scheduledAlarms.isNotEmpty())
            val deleteScheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            assertTrue("snapshot must expose Corrupt with workflow id",
                deleteScheduler.scheduledPlanSnapshot(wfDelete.id) == ScheduledPlanSnapshot.Corrupt(wfDelete.id))
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_delete_workflow_l02 BEFORE DELETE ON workflows " +
                    "BEGIN SELECT RAISE(ABORT, 'delete workflow failed'); END",
            )
            try {
                assertFalse(
                    "failed DB delete must return false",
                    WorkflowUiActions.deleteWorkflow(h.taskEngine, h.db, deleteScheduler, wfDelete.id, epoch),
                )
                assertNotNull("workflow row must remain after failed delete", h.db.getWorkflow(wfDelete.id))
                assertTrue("rollback must not restore/fabricate a valid plan",
                    realPersistence.read(wfDelete.id) is ScheduledTriggerReadResult.Corrupt)
                assertEquals(
                    "corrupt raw payload must stay isolated for patrol repair",
                    "{broken-json",
                    prefs.getString("scheduled_instance:${wfDelete.id}", null),
                )
                assertTrue(
                    "corrupt delete rollback must cancel residual alarm",
                    shadowAlarm.scheduledAlarms.isEmpty(),
                )
            } finally {
                h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_delete_workflow_l02")
            }
            assertTrue(
                "delete succeeds once DB failure is cleared",
                WorkflowUiActions.deleteWorkflow(h.taskEngine, h.db, deleteScheduler, wfDelete.id, epoch),
            )
            assertNull("workflow row deleted", h.db.getWorkflow(wfDelete.id))
            assertTrue("successful delete cleanup removes corrupt plan",
                realPersistence.read(wfDelete.id) is ScheduledTriggerReadResult.Missing)
            waitUntil(2_000L) { shadowAlarm.scheduledAlarms.isEmpty() }
        } finally {
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_delete_workflow_l02") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun webLiveLinesBindSubmittedReplacedAndAppendedTaskIds() {
        var released = false
        val provider = object : ModelProvider {
            override val displayName: String = "blocking-classifier"
            override suspend fun decide(
                systemPrompt: String,
                turn: ModelTurn,
                tools: List<ToolSpec>,
                maxOutputTokens: Int?,
                onDelta: ((String) -> Unit)?,
            ): ModelDecision {
                while (!released) {
                    kotlinx.coroutines.delay(10)
                }
                return finishDecision("完成")
            }

            override suspend fun complete(
                systemPrompt: String,
                userPrompt: String,
                screenshotBase64: String?,
                maxOutputTokens: Int?,
                onDelta: ((String) -> Unit)?,
            ): String = "new"
        }
        val h = harness(provider)
        val factory = object : ProviderFactory(h.secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val session = WebLiveSession(
            taskEngine = h.taskEngine,
            recordingController = RecordingController(SegmentSink {}),
            confirmationManager = h.confirmation,
            classifier = LiveInstructionClassifier(factory, h.settings),
        )
        try {
            assertTrue(session.start().ok)
            val first = session.submitText("打开设置")
            assertEquals("submitted", first.action)
            val firstTaskId = first.taskId ?: error("submitted line missing task id")
            waitUntil(3_000L) { h.taskEngine.current.value?.id == firstTaskId }
            assertEquals("instruction", session.state.value.lines.last().kind)
            assertEquals(firstTaskId, session.state.value.lines.last().taskId)

            val replaced = session.submitText("搜索天气")
            assertEquals("replaced", replaced.action)
            val secondTaskId = replaced.taskId ?: error("replaced line missing task id")
            assertTrue("replacement must start a new task", secondTaskId != firstTaskId)
            assertEquals("instruction", session.state.value.lines.last().kind)
            assertEquals(secondTaskId, session.state.value.lines.last().taskId)
            waitUntil(3_000L) { h.taskEngine.current.value?.id == secondTaskId }

            val appended = session.submitText("继续")
            assertEquals("appended", appended.action)
            assertEquals("append", session.state.value.lines.last().kind)
            assertEquals(secondTaskId, session.state.value.lines.last().taskId)
        } finally {
            released = true
            runCatching { session.stop() }
            runCatching { h.taskEngine.cancelLocalTaskByIdWithReceipt(h.taskEngine.current.value?.id ?: "", "test_cleanup") }
            runCatching { h.db.close() }
        }
    }
}
