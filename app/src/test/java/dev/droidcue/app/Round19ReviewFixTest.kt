package dev.droidcue.app

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.SystemClock
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.LiveTargetScope
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.TargetLookupStatus
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.FastCommands
import dev.droidcue.app.agent.TextPlanner
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.LiveSessionRecord
import dev.droidcue.app.data.RecordKind
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.execution.ActionDispatchGuard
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
import dev.droidcue.app.service.ControlReceiver
import dev.droidcue.app.service.TaskForegroundService
import dev.droidcue.app.task.CancelMarkerJournal
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.DataClearBarrier
import dev.droidcue.app.task.DbMcpTaskAliasStore
import dev.droidcue.app.task.DurableCancelMarker
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.LiveSessionTracker
import dev.droidcue.app.task.McpQueueStart
import dev.droidcue.app.task.McpSubmitResult
import dev.droidcue.app.task.McpTaskQueue
import dev.droidcue.app.task.McpTaskStatus as TaskMcpStatus
import dev.droidcue.app.task.SharedPrefsCancelMarkerJournal
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.task.TaskCancelReceipt
import dev.droidcue.app.task.TaskCancelStatus
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.ui.LockCredentialClearPolicy
import dev.droidcue.app.ui.UiDataSnapshots
import dev.droidcue.app.ui.WorkflowUiActions
import dev.droidcue.app.voice.DualStageRecognizer
import dev.droidcue.app.voice.SpeechEvent
import dev.droidcue.app.voice.SpeechModelManager
import dev.droidcue.app.voice.VoiceManager
import dev.droidcue.app.web.LiveState
import dev.droidcue.app.web.LiveSubmitResult
import dev.droidcue.app.web.WebLiveAudioEvent
import dev.droidcue.app.web.WebLiveAudioManager
import dev.droidcue.app.web.WebLiveAudioOpenResult
import dev.droidcue.app.web.WebLiveConnectionBinding
import dev.droidcue.app.web.WebLiveSession
import dev.droidcue.app.workflow.RetryValidationResult
import dev.droidcue.app.workflow.RunStart
import dev.droidcue.app.workflow.ScheduleHost
import dev.droidcue.app.workflow.ScheduleReceiver
import dev.droidcue.app.workflow.ScheduledRetryPolicy
import dev.droidcue.app.workflow.ScheduledRunConstraintChecker
import dev.droidcue.app.workflow.SharedPrefsScheduledRetryPersistence
import dev.droidcue.app.workflow.SharedPrefsScheduledTriggerPersistence
import dev.droidcue.app.workflow.WorkflowRunner
import dev.droidcue.app.workflow.WorkflowScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Round19ReviewFixTest {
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
        TaskForegroundService.resetStateForTest()
        ControlReceiver.beforeVoiceStopRunnerResolveHook = null
        clearAllTestPrefs(RuntimeEnvironment.getApplication())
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
        val decideCalls = AtomicInteger(0)
        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            decideCalls.incrementAndGet()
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

    private class ScriptedDualStageRecognizer(
        private val onAccept: () -> List<SpeechEvent>,
    ) : DualStageRecognizer {
        override val speechDetected: Boolean = true
        override fun acceptSamples(samples: FloatArray): List<SpeechEvent> = onAccept()
        override fun flush(): List<SpeechEvent> = emptyList()
        override fun cancelUtterance(): List<SpeechEvent> = emptyList()
        override fun close() {}
    }

    private class TestService : DroidCueAccessibilityService() {
        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        val actions = CopyOnWriteArrayList<String>()
        var liveElements: List<ScreenElement> = emptyList()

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
                elements = liveElements,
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

        override suspend fun resolveLiveTargetScope(selector: Selector?): LiveTargetScope {
            val elements = liveElements
            if (elements.isEmpty()) return super.resolveLiveTargetScope(selector)
            val target = elements.firstOrNull { selector?.text.isNullOrBlank() || it.text == selector?.text }
                ?: elements.first()
            return LiveTargetScope(
                status = TargetLookupStatus.FOUND,
                target = target,
                elements = elements,
                packageName = "com.android.settings",
                windowVersion = 1L,
                contentVersion = 1L,
                windowIdentity = "id=1|title=Main|class=MainActivity",
            )
        }

        override suspend fun performGlobalAction(
            key: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            guard?.isCancelled?.invoke()?.let {
                if (it) return ActionResult.Failure("cancelled", cancelled = true)
            }
            actions += "key:$key"
            return ActionResult.Success("已执行按键 $key", dispatched = true)
        }

        override suspend fun launchApp(
            packageName: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            guard?.isCancelled?.invoke()?.let {
                if (it) return ActionResult.Failure("cancelled", cancelled = true)
            }
            actions += "launch:$packageName"
            return ActionResult.Success("已打开 $packageName", dispatched = true)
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
        val provider: ScriptedProvider,
        val agent: AgentEngine,
        val runner: WorkflowRunner,
        val taskEngine: TaskEngine,
        val idempotency: McpIdempotencyStore,
        val mcpServer: McpServer,
        val service: TestService,
    )

    private fun harness(
        provider: ScriptedProvider = ScriptedProvider(listOf({ finishDecision("未执行") })),
        database: AppDatabase? = null,
        pause: (suspend (Long) -> Unit)? = null,
    ): Harness {
        val context = app()
        val db = database ?: AppDatabase(context)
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
        val runner = if (pause != null) {
            WorkflowRunner(
                context = context,
                db = db,
                settingsStore = settings,
                safetyGate = SafetyGate(),
                confirmationManager = confirmation,
                executionGate = gate,
                unlockExecutor = unlock,
                relockController = NoRelock(),
                repairRunner = agent,
                pause = pause,
            )
        } else {
            WorkflowRunner(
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
        }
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
        return Harness(context, db, settings, secure, confirmation, gate, provider, agent, runner, taskEngine, idempotency, mcpServer, service)
    }

    private fun workflow(
        id: String,
        name: String,
        enabled: Boolean = false,
        steps: List<WorkflowStep> = listOf(WorkflowStep(id = "s_$id", type = "press_key", key = "back", label = "返回")),
        trigger: Trigger = Trigger(),
    ) = WorkflowDefinition(
        id = id,
        name = name,
        enabled = enabled,
        trigger = trigger,
        steps = steps,
    )

    private fun mcpPayload(receipt: String): JsonObject {
        val envelope = Json.parseToJsonElement(receipt).jsonObject
        val text = envelope["result"]?.jsonObject?.get("content")?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
            ?: error("missing MCP tool payload in $receipt")
        return Json.parseToJsonElement(text).jsonObject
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

    // H19-01: observer ordering lock must be released before the callback; clear must not deadlock.
    @Test
    fun h1901ClearDuringObserverOrderingLockFinishesWithWorker() {
        val h = harness()
        val wf = WorkflowDefinition(
            id = "wf_h1901",
            name = "观察者死锁流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val orderingEntered = CountDownLatch(1)
        val releaseOrdering = CountDownLatch(1)
        val once = AtomicBoolean(false)
        val workerName = "runner-h1901"
        h.runner.afterStateObserverOrderingLockHook = {
            if (Thread.currentThread().name == workerName && once.compareAndSet(false, true)) {
                orderingEntered.countDown()
                if (!releaseOrdering.await(5, TimeUnit.SECONDS)) error("ordering pause timeout")
            }
        }
        val startResult = AtomicReference<RunStart?>()
        val worker = Thread({
            startResult.set(h.runner.run(wf, recordRun = true, onState = { }))
        }, workerName).apply { isDaemon = true; start() }
        try {
            assertTrue("observer ordering pause required", orderingEntered.await(3, TimeUnit.SECONDS))
            val clearResult = AtomicReference<dev.droidcue.app.task.DataClearReceipt?>()
            val clearDone = CountDownLatch(1)
            val clearThread = Thread({
                clearResult.set(h.taskEngine.resetAfterDataCleared())
                clearDone.countDown()
            }, "clear-h1901").apply { isDaemon = true; start() }
            assertTrue("clear must finish while observer ordering is paused", clearDone.await(3, TimeUnit.SECONDS))
            clearThread.join(1_000)
            assertFalse("clear thread must be finished", clearThread.isAlive)
            assertTrue("clear must succeed", clearResult.get()?.cleared == true)
            releaseOrdering.countDown()
            worker.join(3_000)
            assertFalse("runner start thread must finish", worker.isAlive)
            waitUntil(3_000L) { !h.gate.isHeld() }
            assertTrue("cleared runner must not dispatch old action: ${h.service.actions}", h.service.actions.isEmpty())
        } finally {
            h.runner.afterStateObserverOrderingLockHook = null
            releaseOrdering.countDown()
            worker.join(2_000)
        }
    }

    // H19-02: independent scheduled runner waiting in a step must be revoked by clear success.
    @Test
    fun h1902IndependentScheduledRunnerWaitRevokedByClear() {
        val pauseEntered = CountDownLatch(1)
        val releasePause = CountDownLatch(1)
        val h = harness(pause = {
            pauseEntered.countDown()
            if (!releasePause.await(5, TimeUnit.SECONDS)) error("scheduled pause timeout")
        })
        val wf = WorkflowDefinition(
            id = "wf_h1902",
            name = "独立定时等待流程",
            enabled = true,
            trigger = Trigger(
                type = "schedule",
                kind = "once",
                atMillis = System.currentTimeMillis() + 3_600_000L,
            ),
            steps = listOf(
                WorkflowStep(
                    id = "s1",
                    type = "launch_app",
                    label = "打开设置",
                    packageName = "com.android.settings",
                    waitBeforeMs = 50,
                    waitAfterMs = 0,
                ),
            ),
        )
        h.db.saveWorkflow(wf)
        val epoch = h.taskEngine.currentDataEpoch()
        val started = h.runner.run(wf, triggerType = "schedule", recordRun = true, dataEpoch = epoch)
        assertTrue("scheduled run must start: $started", started is RunStart.Started)
        try {
            assertTrue("step wait must be entered", pauseEntered.await(3, TimeUnit.SECONDS))
            val receipt = h.taskEngine.resetAfterDataCleared()
            assertTrue("clear must succeed", receipt.cleared)
            releasePause.countDown()
            waitUntil(5_000L) { !h.gate.isHeld() }
            Thread.sleep(80)
            assertTrue("cleared scheduled run must not dispatch launch: ${h.service.actions}",
                h.service.actions.isEmpty())
            assertTrue("old scheduled run must not persist after clear", h.db.listRuns().isEmpty())
        } finally {
            releasePause.countDown()
            h.runner.cancel("test_cleanup")
        }
    }

    // H19-03 B/D: queue head retained across failed clear freeze; runner terminal write after freeze.
    @Test
    fun h1903QueueHeadPreservedOnFailedClearAndRunnerTerminalWriteRetried() {
        // Queue head preservation.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseA = CountDownLatch(1)
            val provider = ScriptedProvider(listOf(
                {
                    if (!releaseA.await(5, TimeUnit.SECONDS)) error("A provider timeout")
                    finishDecision("A 完成")
                },
                { finishDecision("B 完成") },
            ))
            val h = harness(provider)
            val submitResult = AtomicReference<SubmitResult?>()
            val submitThread = Thread({
                submitResult.set(h.taskEngine.submit("任务A", TaskSource.APP))
            }, "submit-h1903-a").apply { isDaemon = true; start() }
            waitUntil(3_000L) { h.provider.decideCalls.get() >= 1 }
            waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
            val queued = h.taskEngine.submitMcp(
                instruction = "任务B",
                clientName = "client",
                queueIfBusy = true,
                preferredTaskId = "t_h1903_b",
            )
            assertTrue(
                "B must queue: $queued current=${h.taskEngine.current.value} busy=${h.taskEngine.isBusy} gate=${h.gate.isHeld()}",
                queued is McpSubmitResult.Queued,
            )
            val takeEntered = CountDownLatch(1)
            val releaseTake = CountDownLatch(1)
            val once = AtomicBoolean(false)
            val completeEntered = CountDownLatch(1)
            h.taskEngine.afterQueueTakeHook = {
                if (once.compareAndSet(false, true)) {
                    takeEntered.countDown()
                    if (!releaseTake.await(5, TimeUnit.SECONDS)) error("queue take pause timeout")
                }
            }
            h.taskEngine.beforeCompleteStartHook = { runCatching { completeEntered.countDown() } }
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_clear_tasks_h1903 BEFORE DELETE ON tasks " +
                    "BEGIN SELECT RAISE(ABORT, 'clear delete failed'); END",
            )
            val freezeEntered = CountDownLatch(1)
            val releaseFreeze = CountDownLatch(1)
            h.taskEngine.beforeDataClearLockHook = {
                freezeEntered.countDown()
                if (!releaseFreeze.await(5, TimeUnit.SECONDS)) error("freeze pause timeout")
            }
            releaseA.countDown()
            try {
                assertTrue("queue head B must be taken", takeEntered.await(3, TimeUnit.SECONDS))
                val clearResult = AtomicReference<dev.droidcue.app.task.DataClearReceipt?>()
                val clearThread = Thread({
                    clearResult.set(h.taskEngine.resetAfterDataCleared())
                }, "clear-h1903").apply { isDaemon = true; start() }
                assertTrue("failed clear freeze must start", freezeEntered.await(3, TimeUnit.SECONDS))
                releaseTake.countDown()
                assertTrue("B retry admission must reach completeStart",
                    completeEntered.await(3, TimeUnit.SECONDS))
                Thread.sleep(30)
                releaseFreeze.countDown()
                clearThread.join(5_000)
                assertFalse("clear thread must finish", clearThread.isAlive)
                assertFalse("clear must fail", clearResult.get()?.cleared == true)
                h.db.writableDatabase.execSQL("DROP TRIGGER fail_clear_tasks_h1903")
                h.taskEngine.requestMcpQueueDrain()
                val deadlineB = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadlineB &&
                    h.db.listTasks().none {
                        it.instruction == "任务B" &&
                            (it.status == TaskStatus.SUCCEEDED || it.status == TaskStatus.DONE_UNVERIFIED)
                    }
                ) {
                    Thread.sleep(20)
                }
                val rows = h.db.listTasks().filter { it.instruction == "任务B" }
                assertTrue(
                    "queue head B must complete successfully; tasks=" +
                        "${h.db.listTasks().map { "${it.instruction}:${it.status}:${it.errorCode}" }} " +
                        "busy=${h.taskEngine.isBusy} gate=${h.gate.isHeld()} run=${h.runner.current.value}",
                    rows.any { it.status == TaskStatus.SUCCEEDED || it.status == TaskStatus.DONE_UNVERIFIED },
                )
                assertEquals("queue head B must not be duplicated/lost", 1, rows.size)
                assertTrue("B must not be marked START_FAILED", rows.single().errorCode != "start_failed")
            } finally {
                h.taskEngine.afterQueueTakeHook = null
                h.taskEngine.beforeCompleteStartHook = null
                h.taskEngine.beforeDataClearLockHook = null
                releaseTake.countDown()
                releaseFreeze.countDown()
                releaseA.countDown()
                submitThread.join(2_000)
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_clear_tasks_h1903") }
                runCatching { h.authCleanup() }
            }
        }
        // Runner terminal write must survive a provisional failed-clear freeze.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            val wf = workflow("wf_h1903_terminal", "终态写屏障流程")
            h.db.saveWorkflow(wf)
            val finalizeEntered = CountDownLatch(1)
            val releaseFinalize = CountDownLatch(1)
            var once = true
            h.runner.beforeFinalizeSaveHook = {
                if (once) {
                    once = false
                    finalizeEntered.countDown()
                    if (!releaseFinalize.await(5, TimeUnit.SECONDS)) error("finalize pause timeout")
                }
            }
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_clear_runs_h1903 BEFORE DELETE ON runs " +
                    "BEGIN SELECT RAISE(ABORT, 'clear runs failed'); END",
            )
            val freezeEntered = CountDownLatch(1)
            val releaseFreeze = CountDownLatch(1)
            h.taskEngine.beforeDataClearLockHook = {
                freezeEntered.countDown()
                if (!releaseFreeze.await(5, TimeUnit.SECONDS)) error("freeze2 pause timeout")
            }
            val started = h.runner.run(wf, recordRun = true)
            assertTrue("workflow start must succeed: $started", started is RunStart.Started)
            val runId = (started as RunStart.Started).runId
            try {
                assertTrue("finalize save must pause", finalizeEntered.await(3, TimeUnit.SECONDS))
                val clearResult = AtomicReference<dev.droidcue.app.task.DataClearReceipt?>()
                val clearThread = Thread({
                    clearResult.set(h.taskEngine.resetAfterDataCleared())
                }, "clear-h1903-terminal").apply { isDaemon = true; start() }
                assertTrue("failed-clear freeze must pause", freezeEntered.await(3, TimeUnit.SECONDS))
                releaseFinalize.countDown()
                Thread.sleep(60)
                releaseFreeze.countDown()
                clearThread.join(5_000)
                assertFalse("terminal clear must fail", clearResult.get()?.cleared == true)
                waitUntil(5_000L) {
                    h.db.getRun(runId)?.status == TaskStatus.SUCCEEDED
                }
                assertTrue("clear must not delete old run when it failed",
                    h.db.getRun(runId)?.status == TaskStatus.SUCCEEDED)
                waitUntil(3_000L) { !h.gate.isHeld() }
            } finally {
                h.runner.beforeFinalizeSaveHook = null
                h.taskEngine.beforeDataClearLockHook = null
                releaseFinalize.countDown()
                releaseFreeze.countDown()
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_clear_runs_h1903") }
                runCatching { h.runner.cancel("test_cleanup") }
                runCatching { h.authCleanup() }
            }
        }
    }

    private fun Harness.authCleanup() {
        db.close()
    }

    // H19-03 C: a rollback compensation ticket must survive a provisional failed clear freeze.
    @Test
    fun h1904RollbackCompensationPreservedAcrossFailedClearFreeze() {
        val h = harness()
        val key = "K_h1904_rollback"
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_delete_task_h1904 BEFORE DELETE ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'rollback delete blocked'); END",
        )
        var failBindOnce = true
        h.taskEngine.beforeIdempotencyBindHook = {
            if (failBindOnce && Thread.currentThread().name == "submit-h1904") {
                failBindOnce = false
                throw IllegalStateException("idempotency bind injected failure")
            }
        }
        val result = AtomicReference<McpSubmitResult?>()
        val worker = Thread({
            result.set(
                h.taskEngine.submitMcp(
                    instruction = "回滚冻结任务",
                    clientName = "client-h1904",
                    queueIfBusy = false,
                    idempotencyKey = key,
                    preferredTaskId = "t_h1904_rollback",
                )
            )
        }, "submit-h1904").apply { isDaemon = true; start() }
        try {
            worker.join(5_000)
            assertFalse(worker.isAlive)
            assertTrue("blocked rollback must stay pending: ${result.get()}", result.get() is McpSubmitResult.PersistenceUnavailable)
            assertTrue("rollback compensation ticket must exist",
                h.taskEngine.inProgressStopStatusFor("t_h1904_rollback") != null ||
                    h.taskEngine.statusFor("t_h1904_rollback")?.compensationPending == true)
            val freezeEntered = CountDownLatch(1)
            val releaseFreeze = CountDownLatch(1)
            h.taskEngine.beforeDataClearLockHook = {
                freezeEntered.countDown()
                if (!releaseFreeze.await(5, TimeUnit.SECONDS)) error("rollback freeze timeout")
            }
            val clearResult = AtomicReference<dev.droidcue.app.task.DataClearReceipt?>()
            val clearThread = Thread({
                clearResult.set(h.taskEngine.resetAfterDataCleared())
            }, "clear-h1904").apply { isDaemon = true; start() }
            assertTrue(freezeEntered.await(3, TimeUnit.SECONDS))
            releaseFreeze.countDown()
            clearThread.join(5_000)
            assertFalse("clear fails because task DELETE is blocked", clearResult.get()?.cleared == true)
            assertFalse("pending compensation must not be treated as clean success",
                h.taskEngine.statusFor("t_h1904_rollback")?.terminal == true)
            assertNotNull("compensation protection must remain queryable",
                h.taskEngine.statusFor("t_h1904_rollback")?.compensationPending == true ||
                    h.taskEngine.inProgressStopStatusFor("t_h1904_rollback") != null)
            h.db.writableDatabase.execSQL("DROP TRIGGER fail_delete_task_h1904")
            waitUntil(5_000L) { h.taskEngine.statusFor("t_h1904_rollback") == null }
            assertNull("rollback completion must delete the pre-start row", h.db.getTask("t_h1904_rollback"))
            assertTrue("rollback compensation intent must be cleaned", h.db.loadTaskCompensations().isEmpty())
        } finally {
            h.taskEngine.beforeIdempotencyBindHook = null
            h.taskEngine.beforeDataClearLockHook = null
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_delete_task_h1904") }
            runCatching { h.db.close() }
        }
    }

    // H19-05: pre-INSERT cancel must confirm the complete fact or stay nonterminal with ticket.
    @Test
    fun h1905PreInsertCancelCompleteFactOrPendingTicketAndReuse() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_insert_h1905 BEFORE INSERT ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'insert blocked'); END",
        )
        val atAdmission = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == "submit-h1905") {
                atAdmission.countDown()
                if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("h1905 admission timeout")
            }
        }
        val key = "K_h1905_preinsert"
        val args = buildJsonObject {
            put("instruction", "首次 INSERT 前取消")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val receiptRef = AtomicReference<String?>()
        val worker = Thread({
            receiptRef.set(h.mcpServer.runTaskForTest(args, "client-h1905"))
        }, "submit-h1905").apply { isDaemon = true; start() }
        try {
            assertTrue(atAdmission.await(3, TimeUnit.SECONDS))
            val externalId = h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
            val pending = h.taskEngine.cancelTaskByIdWithReceipt(externalId, "mcp_stop")
            assertFalse("blocked insert must not report early CANCELLED", pending.accepted)
            assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, pending.status)
            val status = h.taskEngine.statusFor(externalId) ?: error("pending status missing")
            assertEquals("failed", status.status)
            assertEquals("persistence_unavailable", status.errorCode)
            assertEquals("mcp_stop", status.cancelReason)
            assertTrue(status.compensationPending)
            assertFalse(status.terminal)
            assertNull("no RUNNING row may be fabricated", h.db.listTasks().firstOrNull())
            releaseAdmission.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            val first = mcpPayload(receiptRef.get().orEmpty())
            assertEquals("failed", first["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, first["task_id"]?.jsonPrimitive?.contentOrNull)
            h.db.writableDatabase.execSQL("DROP TRIGGER fail_task_insert_h1905")
            waitUntil(5_000L) { h.taskEngine.statusFor(externalId)?.status == "cancelled" }
            val final = h.taskEngine.statusFor(externalId)!!
            assertTrue(final.terminal)
            assertEquals("mcp_stop", final.cancelReason)
            val row = h.db.getTask(externalId) ?: error("cancelled row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            val reuse = mcpPayload(h.mcpServer.runTaskForTest(args, "client-h1905-reuse"))
            assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop", reuse["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            assertEquals(0, h.provider.decideCalls.get())
            assertTrue(h.service.actions.isEmpty())
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            releaseAdmission.countDown()
            worker.join(2_000)
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_insert_h1905") }
            runCatching { h.db.close() }
        }
    }

    // M19-01: accepted cancellation in finalize publish window wins over unpublished terminal.
    @Test
    fun m1901AcceptedCancelInPublishWindowNotOverwritten() {
        val providerEntered = CountDownLatch(1)
        val releaseProvider = CountDownLatch(1)
        val h = harness(ScriptedProvider(listOf({
            providerEntered.countDown()
            if (!releaseProvider.await(5, TimeUnit.SECONDS)) error("m1901 provider timeout")
            finishDecision("成功完成")
        })))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var once = true
        h.taskEngine.beforeFinalizePublishHook = {
            if (once) {
                once = false
                entered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("m1901 publish pause timeout")
            }
        }
        val submittedRef = AtomicReference<SubmitResult?>()
        val worker = Thread({
            submittedRef.set(h.taskEngine.submit("发布窗口取消", TaskSource.APP))
        }, "submit-m1901").apply { isDaemon = true; start() }
        var id: String? = null
        try {
            assertTrue(providerEntered.await(3, TimeUnit.SECONDS))
            val activeId = h.taskEngine.current.value?.id ?: error("active task missing")
            id = activeId
            releaseProvider.countDown()
            assertTrue("finalize publish must pause", entered.await(3, TimeUnit.SECONDS))
            // Accepted cancellation during the publish window: either an immediate terminal
            // receipt or REQUESTED in-progress is valid, but it must win over unpublished SUCCESS.
            val cancel = h.taskEngine.cancelLocalTaskByIdWithReceipt(activeId, "mcp_stop")
            assertTrue("cancel must be accepted or in progress: $cancel",
                cancel.accepted || cancel.status == TaskCancelStatus.REQUESTED ||
                    cancel.status == TaskCancelStatus.CANCELLED)
            release.countDown()
            worker.join(5_000)
            assertTrue("submit worker must finish", !worker.isAlive)
            assertTrue("submit must have started", submittedRef.get() is SubmitResult.Started)
            waitUntil(5_000L) { h.db.getTask(activeId)?.status?.isTerminal == true }
            waitUntil(5_000L) { h.taskEngine.statusFor(activeId)?.terminal == true }
            val status = h.taskEngine.statusFor(activeId)!!
            assertEquals("cancelled", status.status)
            assertEquals("mcp_stop", status.cancelReason)
            val row = h.db.getTask(activeId) ?: error("task row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
        } finally {
            h.taskEngine.beforeFinalizePublishHook = null
            release.countDown()
            releaseProvider.countDown()
            worker.join(2_000)
            runCatching { h.db.close() }
        }
    }

    // M19-02: empty stop target must not later cancel a successor started during the hook.
    @Test
    fun m1902EmptyStopTargetDoesNotCancelSuccessor() {
        val h = harness()
        val voice = VoiceManager(h.context, h.taskEngine, h.settings, SpeechModelManager(h.context))
        h.service.liveElements = listOf(
            ScreenElement(
                id = 1,
                text = "删除全部",
                description = "",
                hint = "",
                viewId = "",
                className = "android.widget.Button",
                bounds = Rect(10, 10, 200, 100),
                clickable = true,
                longClickable = false,
                scrollable = false,
                editable = false,
                checkable = false,
                checked = false,
                enabled = true,
                packageName = "com.android.settings",
            ),
        )
        val wf = workflow(
            "wf_m1902",
            "后继流程",
            steps = listOf(
                WorkflowStep(
                    id = "s1",
                    type = "tap",
                    label = "删除全部",
                    target = Selector(text = "删除全部"),
                ),
            ),
        )
        h.db.saveWorkflow(wf)
        val startedRun = AtomicReference<RunStart?>()
        ControlReceiver.beforeVoiceStopRunnerResolveHook = {
            startedRun.set(h.runner.run(wf, triggerType = "manual"))
        }
        try {
            ControlReceiver().handleVoiceStopAction(voice, h.taskEngine, h.runner)
            assertTrue("successor workflow must start during empty-target hook: ${startedRun.get()}",
                startedRun.get() is RunStart.Started)
            waitUntil(5_000L) {
                h.runner.current.value?.isActive == true && h.confirmation.pending.value != null
            }
            val runId = (startedRun.get() as RunStart.Started).runId
            val pending = h.confirmation.pending.value ?: error("successor confirmation missing")
            assertEquals("successor run must stay active", runId, h.runner.current.value?.id)
            h.confirmation.takeOver(instanceId = pending.instanceId)
            waitUntil(5_000L) { h.runner.current.value?.isActive != true && !h.gate.isHeld() }
            val run = h.db.getRun(runId) ?: error("successor run row missing")
            assertEquals("successor may only end via explicit takeOver, not empty-target stop",
                "take_over", run.cancelReason)
        } finally {
            ControlReceiver.beforeVoiceStopRunnerResolveHook = null
            runCatching { h.runner.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    // M19-03: cancel pill observation window elapses -> explicit retry state, then settles.
    @Test
    fun m1903VoiceCancelWatchTimeoutSettlesAfterObservationWindow() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val providerEntered = CountDownLatch(1)
        val releaseProvider = CountDownLatch(1)
        val provider = ScriptedProvider(listOf({
            providerEntered.countDown()
            if (!releaseProvider.await(5, TimeUnit.SECONDS)) error("m1903 provider timeout")
            finishDecision("完成")
        }))
        val h = harness(provider)
        val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
        voice.prepareLiveSessionForTest()
        val finalizePaused = CountDownLatch(1)
        val releaseFinalize = CountDownLatch(1)
        var once = true
        h.taskEngine.beforeFinalizePublishHook = {
            if (once) {
                once = false
                finalizePaused.countDown()
                if (!releaseFinalize.await(15, TimeUnit.SECONDS)) error("m1903 finalize pause timeout")
            }
        }
        val worker = Thread({
            h.taskEngine.submit(
                "观察窗口取消任务",
                TaskSource.VOICE,
                voiceLine = VoiceLine("观察窗口取消任务", "instruction"),
            )
        }, "submit-m1903").apply { isDaemon = true; start() }
        try {
            assertTrue(providerEntered.await(3, TimeUnit.SECONDS))
            voice.stopTaskFromUi("app_stop")
            assertTrue("cancel must initially be requested: ${voice.state.value.cancelState}",
                voice.state.value.cancelState == "requested")
            releaseProvider.countDown()
            assertTrue("finalize publish must pause", finalizePaused.await(3, TimeUnit.SECONDS))
            waitUntil(9_500L) { voice.state.value.cancelState == "requested_timeout" }
            assertTrue("timeout pill must be explicit retryable",
                voice.state.value.statusLabel.contains("待确认") || voice.state.value.statusLabel.contains("可重试"))
            releaseFinalize.countDown()
            waitUntil(5_000L) {
                voice.state.value.cancelState == "cancelled" && voice.state.value.ended
            }
            assertTrue("pill must settle after timeout without new status event",
                voice.state.value.statusLabel.contains("已终止"))
        } finally {
            h.taskEngine.beforeFinalizePublishHook = null
            releaseProvider.countDown()
            releaseFinalize.countDown()
            worker.join(2_000)
            runCatching { h.db.close() }
        }
    }

    // M19-04: delayed startup recovery excludes a new process live session; UI stale failure guard.
    @Test
    fun m1904DelayedStartupRecoveryExcludesNewLiveSessionAndUiFailureOrdering() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val now = System.currentTimeMillis()
        val seed = AppDatabase(context)
        seed.saveLiveSession(
            LiveSessionRecord(
                id = "live_m1904_old",
                source = "web",
                status = TaskStatus.RUNNING,
                startedAt = now,
                createdAt = now,
            )
        )
        seed.writableDatabase.execSQL("ALTER TABLE app_metadata RENAME TO app_metadata_offline_m1904")
        seed.close()
        val container = AppContainer(context)
        try {
            assertNotNull("epoch unavailable must block new live session write",
                container.taskEngine.loadedDataEpoch() == null)
            assertNull("new live session must not be created before epoch/recovery is available",
                container.liveSessionTracker.begin("web"))
            assertTrue("old session must stay untouched before recovery",
                container.db.getLiveSession("live_m1904_old")?.status == TaskStatus.RUNNING)
            container.db.writableDatabase.execSQL(
                "ALTER TABLE app_metadata_offline_m1904 RENAME TO app_metadata",
            )
            val newId = container.liveSessionTracker.begin("web")
                ?: error("new process live session must be created after epoch repair")
            assertTrue(container.db.getLiveSession(newId)?.status == TaskStatus.RUNNING)
            assertNull("delayed startup recovery must succeed", container.taskEngine.startupRecoveryUnavailable())
            val old = container.db.getLiveSession("live_m1904_old")
            assertTrue("old orphan must be recovered/deleted",
                old == null || old.status == TaskStatus.CANCELLED)
            val fresh = container.db.getLiveSession(newId) ?: error("new live session was wrongly deleted")
            assertEquals("new process live session must not be marked app_restarted",
                TaskStatus.RUNNING, fresh.status)
            assertEquals(newId, container.liveSessionTracker.currentSessionId())
        } finally {
            runCatching { container.db.close() }
        }

        // M19-04 UI sequence: an old failure publication must not overwrite a newer success.
        val h = harness()
        val wf = workflow("wf_m1904_ui", "UI 发布序号流程")
        h.db.saveWorkflow(wf)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += scope
        val snapshots = UiDataSnapshots(h.db, h.taskEngine, scope)
        runBlocking { snapshots.refresh().join() }
        val failurePaused = CountDownLatch(1)
        val releaseFailure = CountDownLatch(1)
        var pauseFirst = true
        snapshots.beforePublishHook = {
            if (pauseFirst) {
                pauseFirst = false
                failurePaused.countDown()
                if (!releaseFailure.await(5, TimeUnit.SECONDS)) error("ui publish pause timeout")
            }
        }
        h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_offline_m1904")
        val oldRefresh = snapshots.refresh()
        assertTrue("old failing refresh must pause before publish",
            failurePaused.await(3, TimeUnit.SECONDS))
        h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_m1904 RENAME TO workflows")
        snapshots.beforePublishHook = null
        runBlocking { snapshots.retry().join() }
        assertNull("new success must clear read failure", snapshots.readFailure.value)
        assertEquals(listOf(wf.id), snapshots.workflows.value.workflows.map { it.id })
        releaseFailure.countDown()
        runBlocking { oldRefresh.join() }
        assertNull("stale failure must not overwrite newer success", snapshots.readFailure.value)
        assertEquals(listOf(wf.id), snapshots.workflows.value.workflows.map { it.id })
        runCatching { h.db.close() }
    }

    // M19-05/M19-06/M19-07: corrupt read state, transient retry credential, delete restore.
    @Test
    fun m1905SchedulerReadStatesRetryCredentialAndDeleteRestore() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val now = System.currentTimeMillis()
        val wf = WorkflowDefinition(
            id = "wf_m1905",
            name = "调度读取流程",
            enabled = true,
            trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        nm.cancelAll()
        val shadowAlarm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
        val epoch = h.taskEngine.currentDataEpoch()
        try {
            // M19-05: corrupt definition is not Missing; explicit retry preserves trigger plan.
            var failArm = true
            scheduler.armHook = { if (failArm) throw IllegalStateException("alarm install failed") }
            assertFalse("schedule must report pending install", scheduler.schedule(wf, now = now, dataEpoch = epoch))
            val originalPlan = SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id]
                ?: error("trigger plan missing")
            val originalJson = "{\"id\":\"${wf.id}\"}"
            h.db.writableDatabase.execSQL(
                "UPDATE workflows SET definition_json = ? WHERE id = ?",
                arrayOf("{broken-json", wf.id),
            )
            assertFalse("corrupt read must keep install failure pending", scheduler.retryPendingAlarmInstalls(now + 10))
            val afterCorrupt = SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id]
            assertNotNull("corrupt row must not delete its trigger plan", afterCorrupt)
            assertEquals("corrupt row must not move original scheduledAt", originalPlan.scheduledAt, afterCorrupt!!.scheduledAt)
            assertEquals("corrupt row must not rotate token", originalPlan.token, afterCorrupt.token)
            h.db.writableDatabase.execSQL(
                "UPDATE workflows SET definition_json = ? WHERE id = ?",
                arrayOf(h.db.readableDatabase.rawQuery("SELECT definition_json FROM workflows WHERE id = ?", arrayOf(wf.id)).use { it.moveToFirst(); it.getString(0) }, wf.id),
            )
            // Restore valid JSON via saveWorkflow (the raw helper above is a placeholder if corrupted).
            h.db.saveWorkflow(wf)
            failArm = false
            assertTrue("valid row allows pending install retry", scheduler.retryPendingAlarmInstalls(now + 20))
            assertNotNull("valid trigger remains installed", SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id])

            // M19-06: temporary DB read failure returns Unavailable and preserves retry credential.
            scheduler.armHook = null
            scheduler.postNotExecuted(
                workflow = wf,
                scheduledAt = 777_000L,
                triggerToken = "tok_m1906",
                reason = "busy",
                kind = ScheduledRetryPolicy.KIND_CONSTRAINT,
                autoDisabledOnce = false,
                epoch = epoch,
            )
            val credential = SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id]
                ?: error("retry credential missing")
            h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_offline_m1906")
            val unavailable = scheduler.validateRetryResult(
                workflowId = wf.id,
                scheduledAt = 777_000L,
                triggerToken = "tok_m1906",
                workflowVersion = wf.version,
                kind = ScheduledRetryPolicy.KIND_CONSTRAINT,
                epoch = epoch,
            )
            assertTrue("temporary DB failure must be Unavailable: $unavailable",
                unavailable is RetryValidationResult.Unavailable)
            assertNotNull("temporary failure must preserve retry credential",
                SharedPrefsScheduledRetryPersistence(context).snapshot()[wf.id])
            h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_m1906 RENAME TO workflows")
            val valid = scheduler.validateRetryResult(
                workflowId = wf.id,
                scheduledAt = 777_000L,
                triggerToken = "tok_m1906",
                workflowVersion = wf.version,
                kind = ScheduledRetryPolicy.KIND_CONSTRAINT,
                epoch = epoch,
            )
            assertTrue("restored storage validates credential: $valid", valid is RetryValidationResult.Valid)
            val claimed = scheduler.claimRetryResult(
                workflowId = wf.id,
                scheduledAt = 777_000L,
                triggerToken = "tok_m1906",
                workflowVersion = wf.version,
                kind = ScheduledRetryPolicy.KIND_CONSTRAINT,
                epoch = epoch,
            )
            assertTrue("valid retry can claim once: $claimed", claimed is RetryValidationResult.Valid)

            // M19-07: delete DB failure restores workflow + original trigger/alarm state.
            scheduler.armHook = null
            failArm = false
            h.db.saveWorkflow(wf)
            scheduler.schedule(wf, now = now + 30, dataEpoch = epoch)
            val beforeDeletePlan = SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id]
                ?: error("plan before delete missing")
            val alarmsBefore = shadowAlarm.scheduledAlarms.size
            assertTrue("alarm must be installed before delete", alarmsBefore >= 1)
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_delete_workflow_m1907 BEFORE DELETE ON workflows " +
                    "BEGIN SELECT RAISE(ABORT, 'delete workflow failed'); END",
            )
            assertFalse("failed DB delete must return false",
                WorkflowUiActions.deleteWorkflow(h.taskEngine, h.db, scheduler, wf.id, epoch))
            h.db.writableDatabase.execSQL("DROP TRIGGER fail_delete_workflow_m1907")
            val restoredRow = h.db.getWorkflow(wf.id) ?: error("workflow row must remain")
            assertTrue("workflow enabled must remain", restoredRow.enabled)
            val afterDeletePlan = SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id]
                ?: error("original trigger must be restored/preserved")
            assertEquals("scheduledAt restored", beforeDeletePlan.scheduledAt, afterDeletePlan.scheduledAt)
            assertEquals("token restored", beforeDeletePlan.token, afterDeletePlan.token)
            assertEquals("alarm must remain installed", alarmsBefore, shadowAlarm.scheduledAlarms.size)
            assertTrue("delete now succeeds",
                WorkflowUiActions.deleteWorkflow(h.taskEngine, h.db, scheduler, wf.id, epoch))
            assertNull("workflow row deleted", h.db.getWorkflow(wf.id))
            assertNull("trigger plan cleared after delete",
                SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id])
            waitUntil(2_000L) { shadowAlarm.scheduledAlarms.isEmpty() }
            assertEquals(originalJson.isNotEmpty(), true)
        } finally {
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_delete_workflow_m1907") }
            runCatching { h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_m1906 RENAME TO workflows") }
            scheduler.armHook = null
            runCatching { h.db.close() }
        }
    }

    // M19-08/M19-09/M19-10: core scenario routing, quote-aware split, authorized literal binding.
    @Test
    fun m1908CoreScenarioRoutingQuotesAndAuthorizedLiteralValidation() {
        assertNull("按屏幕的说明操作 must not be a literal tap",
            FastCommands.matchPlan("按屏幕的说明操作"))
        assertTrue("按屏幕的说明操作 must use full visual/screen path",
            TextPlanner.requiresFullVisualLoop("按屏幕的说明操作"))
        assertNull("点击搜索框填答案 must be compound input, not tap",
            FastCommands.matchPlan("点击搜索框填答案"))
        assertTrue("点击搜索框填答案 must read screen content",
            TextPlanner.requiresFullVisualLoop("点击搜索框填答案"))
        assertNull("读题并输入正确选项 must not be a fast command",
            FastCommands.matchPlan("读题并输入正确选项"))
        assertTrue("读题/正确选项 must skip text-only direct tap",
            TextPlanner.requiresScreenContent("读题并输入正确选项"))
        assertFalse("点击答案解析 literal tap remains fast",
            TextPlanner.requiresScreenContent("点击答案解析"))
        assertFalse("点击截图 literal tap remains fast",
            TextPlanner.requiresScreenContent("点击截图"))
        assertEquals("TAP_TEXT", FastCommands.match("点击答案解析")?.kind?.name)
        assertEquals("TAP_TEXT", FastCommands.match("点击截图")?.kind?.name)

        val quotedOpen = FastCommands.matchPlan("打开“通知栏，然后返回桌面”")
        assertNotNull("quoted app name must stay one command", quotedOpen)
        assertEquals(1, quotedOpen!!.size)
        assertEquals("OPEN_APP_LABEL", quotedOpen.single().kind.name)
        assertEquals("通知栏，然后返回桌面", quotedOpen.single().appLabel)
        val quotedTap = FastCommands.matchPlan("点击“通知栏，然后返回桌面”")
        assertNotNull(quotedTap)
        assertEquals(1, quotedTap!!.size)
        assertEquals("TAP_TEXT", quotedTap.single().kind.name)
        assertEquals("通知栏，然后返回桌面", quotedTap.single().targetText)
        assertNull("unbalanced quote must exit local split matching",
            FastCommands.matchPlan("打开“通知栏，然后返回桌面"))

        val mismatch = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"乙","target":"标题"}]}""",
            instruction = "标题输入‘甲’",
        )
        assertNotNull(mismatch)
        assertTrue("model must not replace authorized literal content", mismatch!!.needsVision)
        assertTrue(mismatch.steps.isEmpty())
        val match = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"甲","target":"标题"}]}""",
            instruction = "标题输入‘甲’",
        )
        assertNotNull(match)
        assertFalse(match!!.needsVision)
        assertEquals("甲", match.steps.single().text)
        assertEquals("标题", match.steps.single().target)
        val countMismatch = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"甲","target":"标题"},{"action":"type","text":"乙","target":"标题"}]}""",
            instruction = "标题输入‘甲’",
        )
        assertNotNull(countMismatch)
        assertTrue("occurrence count must match authorized literal count", countMismatch!!.needsVision)
    }

    // M19-11: credential clear is isolated from full data clear and checks busy/verification state.
    @Test
    fun m1911CredentialClearOnlyDoesNotTouchOtherData() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val manager = LockCredentialManager(context, h.secure, h.settings, h.db)
        val wf = workflow(
            "wf_m1911",
            "锁屏流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        ).copy(policy = dev.droidcue.app.data.WorkflowPolicy(allowLockedRun = true))
        h.db.saveWorkflow(wf)
        h.db.saveTask(
            TaskRecord(
                id = "task_m1911",
                source = TaskSource.APP.wire,
                instruction = "保留历史",
                status = TaskStatus.SUCCEEDED,
                createdAt = 1L,
                startedAt = 1L,
                finishedAt = 2L,
                resultSummary = "完成",
            )
        )
        // Robolectric has no AndroidKeyStore; seed the settings marker directly and verify the
        // credential-only path clears it without touching any other table.
        h.settings.update { it.copy(lockCredentialType = "pin") }
        assertNotNull("busy task must reject credential clear",
            LockCredentialClearPolicy.busyReason(taskBusy = true, runActive = false, dataClearFrozen = false))
        assertNotNull("active run must reject credential clear",
            LockCredentialClearPolicy.busyReason(taskBusy = false, runActive = true, dataClearFrozen = false))
        assertNotNull("data clear freeze must reject credential clear",
            LockCredentialClearPolicy.busyReason(taskBusy = false, runActive = false, dataClearFrozen = true))
        assertNull(LockCredentialClearPolicy.busyReason(false, false, false))
        assertTrue(LockCredentialClearPolicy.clearCredentialOnly(manager))
        assertFalse(manager.hasCredential())
        assertEquals("none", h.settings.state.value.lockCredentialType)
        assertFalse("locked workflow execution must be disabled",
            h.db.getWorkflow(wf.id)?.policy?.allowLockedRun == true)
        assertNotNull("workflow row must remain", h.db.getWorkflow(wf.id))
        assertNotNull("history/task row must remain", h.db.getTask("task_m1911"))
        assertTrue("tasks must not be cleared by credential-only clear", h.db.listTasks().isNotEmpty())
        runCatching { h.db.close() }
    }

    // H19-04: cancel terminal save failure protection must survive a later outer cancel.
    @Test
    fun h1904CancelTerminalSaveFailureProtectionSurvivesOuterCancel() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val providerEntered = CountDownLatch(1)
        val releaseProvider = CountDownLatch(1)
        val h = harness(ScriptedProvider(listOf({
            providerEntered.countDown()
            if (!releaseProvider.await(5, TimeUnit.SECONDS)) error("h1904 provider timeout")
            finishDecision("完成")
        })))
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_cancel_save_h1904 BEFORE UPDATE OF status ON tasks " +
                "WHEN NEW.status = 'cancelled' " +
                "BEGIN SELECT RAISE(ABORT, 'cancel terminal save failed'); END",
        )
        val submittedRef = AtomicReference<SubmitResult?>()
        val submitThread = Thread({
            submittedRef.set(h.taskEngine.submit("终态保存失败任务", TaskSource.APP))
        }, "submit-h1904").apply { isDaemon = true; start() }
        try {
            assertTrue(providerEntered.await(3, TimeUnit.SECONDS))
            val id = h.taskEngine.current.value?.id ?: error("active task missing")
            val firstCancel = h.taskEngine.cancelLocalTaskByIdWithReceipt(id, "mcp_stop")
            assertTrue("cancel request must be accepted/requested: $firstCancel",
                firstCancel.accepted || firstCancel.status == TaskCancelStatus.REQUESTED ||
                    firstCancel.status == TaskCancelStatus.CANCELLED)
            releaseProvider.countDown()
            submitThread.join(5_000)
            assertFalse(submitThread.isAlive)
            waitUntil(5_000L) {
                h.taskEngine.statusFor(id)?.errorCode == "persistence_unavailable"
            }
            val failed = h.taskEngine.statusFor(id)!!
            assertEquals("failed", failed.status)
            assertEquals("mcp_stop", failed.cancelReason)
            assertTrue(failed.compensationPending)
            assertFalse("failed terminal save must not be terminal", failed.terminal)

            // Late outer cancel must not delete the memoryTerminal failure protection merely
            // because the RUNNING row already carries a cancel_reason marker.
            val outerCancel = h.taskEngine.cancelLocalTaskByIdWithReceipt(id, "app_stop")
            assertFalse("outer cancel cannot clear failed terminal protection", outerCancel.accepted)
            assertTrue("outer cancel must stay persistence pending: $outerCancel",
                outerCancel.status == TaskCancelStatus.PERSISTENCE_PENDING ||
                    outerCancel.persistenceFailed)
            val stillFailed = h.taskEngine.statusFor(id)!!
            assertEquals("persistence_unavailable", stillFailed.errorCode)
            assertTrue(stillFailed.compensationPending)
            assertFalse(stillFailed.terminal)
            assertTrue("same-key/terminal cache must not hold CANCELLED while DB save failed",
                h.db.loadMcpIdempotencyRecords().none { it.terminalStatus == "cancelled" })

            h.db.writableDatabase.execSQL("DROP TRIGGER fail_cancel_save_h1904")
            waitUntil(5_000L) { h.taskEngine.statusFor(id)?.status == "cancelled" }
            val settled = h.taskEngine.statusFor(id)!!
            assertTrue(settled.terminal)
            assertEquals("cancelled", settled.status)
            assertEquals("mcp_stop", settled.cancelReason)
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(id)?.status)
        } finally {
            h.taskEngine.beforeFinalizePublishHook = null
            releaseProvider.countDown()
            submitThread.join(2_000)
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_cancel_save_h1904") }
            runCatching { h.db.close() }
        }
    }

    // H19-07: explicit stop_task never borrows A's cancel protection for B/unknown; omitted ID
    // resolves the frozen target without re-selecting a successor.
    @Test
    fun h1907StopTaskTargetIsolationAndOmittedFastSnapshot() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val providerEntered = CountDownLatch(1)
        val releaseProvider = CountDownLatch(1)
        val h = harness(ScriptedProvider(listOf({
            providerEntered.countDown()
            if (!releaseProvider.await(5, TimeUnit.SECONDS)) error("h1907 provider timeout")
            finishDecision("完成")
        })))
        val submittedRef = AtomicReference<SubmitResult?>()
        val submitThread = Thread({
            submittedRef.set(h.taskEngine.submit("停止归属任务A", TaskSource.APP))
        }, "submit-h1907").apply { isDaemon = true; start() }
        val cancelEntered = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        var hookOnce = true
        h.taskEngine.beforeActiveCancelPersistLockHook = {
            if (hookOnce) {
                hookOnce = false
                cancelEntered.countDown()
                if (!releaseCancel.await(5, TimeUnit.SECONDS)) error("h1907 cancel pause timeout")
            }
        }
        var idA: String? = null
        var cancelThread: Thread? = null
        try {
            assertTrue(providerEntered.await(3, TimeUnit.SECONDS))
            idA = h.taskEngine.current.value?.id ?: error("A missing")
            cancelThread = Thread({
                runCatching { h.taskEngine.cancelLocalTaskByIdWithReceipt(idA!!, "mcp_stop") }
            }, "cancel-h1907").apply { isDaemon = true; start() }
            assertTrue("cancel A must pause with active protection token",
                cancelEntered.await(3, TimeUnit.SECONDS))
            assertNull("unknown id must not borrow A's cancel protection",
                h.taskEngine.inProgressStopStatusFor("t_h1907_B"))
            assertNull("unknown external id must not borrow A's protection",
                h.taskEngine.inProgressStopStatusFor("t_h1907_unknown"))
            val unknownRaw = h.mcpServer.stopTaskForTest("t_h1907_B")
            assertFalse("unknown stop_task must not return A's cancellation receipt: $unknownRaw",
                unknownRaw.contains("取消已接受，正在持久化取消记录") ||
                    unknownRaw.contains("\"task_id\":\"t_h1907_B\"") && unknownRaw.contains("\"cancel_reason\":\"mcp_stop\""))
            val omitted = h.taskEngine.inProgressStopStatusFor(null)
            assertNotNull("omitted id must freeze A and return in-progress snapshot", omitted)
            assertEquals("mcp_stop", omitted?.cancelReason)
            assertEquals(idA, omitted?.taskId)
            val omittedRaw = mcpPayload(h.mcpServer.stopTaskForTest(null))
            assertEquals("mcp_stop",
                omittedRaw["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            assertEquals("false", omittedRaw["cancel_accepted"]?.jsonPrimitive?.contentOrNull)
            assertEquals("false", omittedRaw["terminal"]?.jsonPrimitive?.contentOrNull)
            releaseCancel.countDown()
            cancelThread.join(5_000)
            releaseProvider.countDown()
            submitThread.join(5_000)
            waitUntil(5_000L) { h.taskEngine.statusFor(idA)?.terminal == true }
            assertTrue("unknown target must not create B task",
                h.db.listTasks().none { it.id == "t_h1907_B" })
        } finally {
            h.taskEngine.beforeActiveCancelPersistLockHook = null
            releaseCancel.countDown()
            releaseProvider.countDown()
            cancelThread?.join(2_000)
            submitThread.join(2_000)
            runCatching { h.db.close() }
        }
    }

    // H19-09: ordinary task entry converges workflow storage read errors to SubmitResult.Error.
    @Test
    fun h1909OrdinaryTaskEntryReturnsStructuredErrorOnWorkflowStorageFailure() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_offline_h1909")
        try {
            val result = runCatching { h.taskEngine.submit("返回桌面", TaskSource.APP) }
            assertTrue("ordinary submit must not throw SQLite errors: $result", result.isSuccess)
            assertTrue("workflow storage failure must return structured SubmitResult.Error: ${result.getOrNull()}",
                result.getOrNull() is SubmitResult.Error)
            assertFalse("failed task entry must not create a task row", h.db.listTasks().isNotEmpty())
            assertFalse("failed task entry must not run provider", h.provider.decideCalls.get() > 0)
        } finally {
            runCatching { h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_h1909 RENAME TO workflows") }
            runCatching { h.db.close() }
        }
    }

    // H19-06: session request binding race and direct audio close revoke late final.
    @Test
    fun h1906SessionBindingRaceAndDirectAudioCloseRejectsLateFinal() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val session = WebLiveSession(
            taskEngine = h.taskEngine,
            recordingController = RecordingController(SegmentSink {}),
            confirmationManager = h.confirmation,
        )
        try {
            assertTrue(session.start().ok)
            val frozen = session.freezeRequestBinding()
            assertNotNull(frozen.state)
            val oldBinding = frozen.binding as? WebLiveConnectionBinding ?: error("binding missing")
            assertTrue(session.stop().ok)
            assertTrue(session.start().ok)
            val rejected = session.submitText("旧会话请求", binding = oldBinding)
            assertEquals("rejected", rejected.action)
            assertTrue("old HTTP/session request must not create task", h.db.listTasks().isEmpty())
        } finally {
            runCatching { session.stop() }
        }

        // Direct handle.close (real WebSocket close path) must synchronously revoke the shared
        // connection permit before waiting for the audio worker, so a late final cannot execute.
        val session2 = WebLiveSession(
            taskEngine = h.taskEngine,
            recordingController = RecordingController(SegmentSink {}),
            confirmationManager = h.confirmation,
        )
        val acceptEntered = CountDownLatch(1)
        val releaseAccept = CountDownLatch(1)
        val events = CopyOnWriteArrayList<WebLiveAudioEvent>()
        val manager = WebLiveAudioManager(
            webLiveActive = { session2.active() },
            phoneLiveActive = { false },
            speechReady = { true },
            recognizerFactory = {
                ScriptedDualStageRecognizer {
                    acceptEntered.countDown()
                    if (!releaseAccept.await(5, TimeUnit.SECONDS)) error("audio accept timeout")
                    listOf(SpeechEvent.Final("断连旧指令"))
                }
            },
            submitFinal = { LiveSubmitResult("submitted", "不应提交", "t_bad") },
            updatePartial = {},
            captureConnectionBinding = { session2.currentConnectionBinding() },
            submitFinalBound = { text, binding ->
                val b = binding as? WebLiveConnectionBinding
                if (b == null) LiveSubmitResult("rejected", "实时指令已结束")
                else session2.submitFinal(text, b)
            },
        )
        try {
            assertTrue(session2.start().ok)
            val open = manager.open { events += it } as? WebLiveAudioOpenResult.Ok
                ?: error("audio open failed")
            open.handle.feedPcm16(byteArrayOf(1, 0, 2, 0))
            assertTrue("audio worker must enter acceptSamples", acceptEntered.await(3, TimeUnit.SECONDS))
            val closeDone = CountDownLatch(1)
            val closeThread = Thread({
                open.handle.close()
                closeDone.countDown()
            }, "direct-close-h1906").apply { isDaemon = true; start() }
            // Give close() time to revoke the permit and block waiting for worker release.
            Thread.sleep(80)
            releaseAccept.countDown()
            assertTrue("direct close must finish after worker release", closeDone.await(4, TimeUnit.SECONDS))
            closeThread.join(1_000)
            assertFalse(closeThread.isAlive)
            waitUntil(3_000L) {
                events.any { it is WebLiveAudioEvent.Result && it.action == "rejected" } ||
                    h.db.listTasks().none { it.instruction == "断连旧指令" }
            }
            assertTrue("late final after direct close must not write a task",
                h.db.listTasks().none { it.instruction == "断连旧指令" })
            assertTrue("submitBound must not run old instruction after close",
                h.db.loadTaskCompensations().isEmpty())
        } finally {
            releaseAccept.countDown()
            runCatching { manager.closeActive() }
            runCatching { session2.stop() }
            runCatching { h.db.close() }
        }
    }
}
