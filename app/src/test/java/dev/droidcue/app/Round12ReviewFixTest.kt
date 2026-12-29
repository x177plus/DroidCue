package dev.droidcue.app

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.SystemClock
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.LiveTargetScope
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.TargetLookupStatus
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.LiveSessionRecord
import dev.droidcue.app.data.RecordKind
import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.execution.RelockController
import dev.droidcue.app.execution.UnlockExecutor
import dev.droidcue.app.mcp.DbMcpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyRecord
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.mcp.McpServer
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.record.RecordedStepEvent
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.record.SegmentSink
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.service.TaskForegroundService
import dev.droidcue.app.task.CancelMarkerJournal
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.DataClearBarrier
import dev.droidcue.app.task.DbMcpTaskAliasStore
import dev.droidcue.app.task.DurableCancelMarker
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.LiveInstructionClassifier
import dev.droidcue.app.task.LiveInstructionRouter
import dev.droidcue.app.task.LiveRouteResult
import dev.droidcue.app.task.LiveSessionTracker
import dev.droidcue.app.task.McpSubmitResult
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.SharedPrefsCancelMarkerJournal
import dev.droidcue.app.task.SimulatedProcessCrash
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.task.TaskCancelReceipt
import dev.droidcue.app.task.TaskCancelStatus
import dev.droidcue.app.task.DataClearReceipt
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.ui.AutomationScreenState
import dev.droidcue.app.ui.HistoryScreenState
import dev.droidcue.app.ui.UiDataSnapshots
import dev.droidcue.app.ui.UiListAvailability
import dev.droidcue.app.ui.WorkflowEditorOverlayState
import dev.droidcue.app.ui.WorkflowUiActions
import dev.droidcue.app.ui.historyListAvailability
import dev.droidcue.app.ui.workflowListAvailability
import dev.droidcue.app.voice.SpeechModelManager
import dev.droidcue.app.voice.VoiceManager
import dev.droidcue.app.web.LiveStopResult
import dev.droidcue.app.web.LiveSubmitResult
import dev.droidcue.app.web.WebLiveAudioEvent
import dev.droidcue.app.web.WebLiveAudioManager
import dev.droidcue.app.web.WebLiveAudioOpenResult
import dev.droidcue.app.web.WebLiveConnectionBinding
import dev.droidcue.app.web.WebLiveSession
import dev.droidcue.app.voice.DualStageRecognizer
import dev.droidcue.app.voice.SpeechEvent
import dev.droidcue.app.workflow.RunStart
import dev.droidcue.app.workflow.ScheduleReceiver
import dev.droidcue.app.workflow.ScheduledFireResult
import dev.droidcue.app.workflow.ScheduledRetryCredential
import dev.droidcue.app.workflow.ScheduledRetryPersistence
import dev.droidcue.app.workflow.ScheduledRetryPolicy
import dev.droidcue.app.workflow.ScheduledTriggerInstance
import dev.droidcue.app.workflow.ScheduledTriggerPersistence
import dev.droidcue.app.workflow.SharedPrefsClearCleanupWorkOrderPersistence
import dev.droidcue.app.workflow.SharedPrefsScheduledRetryPersistence
import dev.droidcue.app.workflow.SharedPrefsScheduledTriggerPersistence
import dev.droidcue.app.workflow.WorkflowMissedRunPolicy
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
class Round12ReviewFixTest {
    private val createdScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
        createdScopes.forEach { runCatching { it.cancel() } }
        TaskForegroundService.resetStateForTest()
        clearAllTestPrefs(RuntimeEnvironment.getApplication())
    }

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private fun clearAllTestPrefs(context: Context) {
        listOf(
            SharedPrefsCancelMarkerJournal.PREFS_NAME,
            SharedPrefsScheduledTriggerPersistence.PREFS_NAME,
            SharedPrefsScheduledRetryPersistence.PREFS_NAME,
            SharedPrefsClearCleanupWorkOrderPersistence.PREFS_NAME,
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

    private fun submitInBackground(name: String, block: () -> Unit): Thread =
        Thread({ runCatching { block() } }, name).apply {
            isDaemon = true
            start()
        }

    private fun mcpPayload(receipt: String): JsonObject {
        val envelope = Json.parseToJsonElement(receipt).jsonObject
        val text = envelope["result"]?.jsonObject?.get("content")?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
            ?: error("missing MCP tool payload in $receipt")
        return Json.parseToJsonElement(text).jsonObject
    }

    private fun finishDecision(summary: String = "完成"): ModelDecision =
        ModelDecision(null, listOf(ModelToolCall("finish_1", "finish", buildJsonObject { put("summary", summary) })))

    private class ScriptedProvider(
        private val script: List<() -> ModelDecision> = listOf({ ModelDecision(null, emptyList()) }),
    ) : ModelProvider {
        override val displayName: String = "scripted"
        private var index = 0
        val decideCalls = AtomicInteger(0)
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

    private class NewIntentProvider : ModelProvider {
        override val displayName: String = "new-intent"
        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision = error("new-intent provider only classifies")

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = "new"
    }

    private class TestService : DroidCueAccessibilityService() {
        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        val actions = CopyOnWriteArrayList<String>()
        @Volatile var liveElements: List<ScreenElement> = emptyList()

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
    )

    private fun harness(
        provider: ScriptedProvider = ScriptedProvider(listOf({ finishDecision("不应执行") })),
        database: AppDatabase? = null,
        cancelMarkerJournal: CancelMarkerJournal? = null,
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
            cancelMarkerJournal = cancelMarkerJournal ?: SharedPrefsCancelMarkerJournal(context),
        )
        runner.onRunFinalized = { taskEngine.requestMcpQueueDrain() }
        runner.onDismissed = { taskEngine.requestMcpQueueDrain() }
        gate.onReleased = { taskEngine.requestMcpQueueDrain() }
        val mcpServer = McpServer(db, taskEngine, settings, secure, idempotency)
        return Harness(context, db, settings, secure, confirmation, gate, provider, agent, runner, taskEngine, idempotency, mcpServer)
    }

    private fun workflow(id: String, name: String, enabled: Boolean = false, atMillis: Long? = null) =
        WorkflowDefinition(
            id = id,
            name = name,
            enabled = enabled,
            trigger = if (atMillis != null) {
                Trigger(type = "schedule", kind = "once", atMillis = atMillis)
            } else {
                Trigger()
            },
            steps = listOf(WorkflowStep(id = "s_$id", type = "press_key", key = "back", label = "返回")),
        )

    private fun stepEvent(instruction: String = "打开设置") = RecordedStepEvent(
        taskId = "task_rec",
        source = TaskSource.VOICE,
        instruction = instruction,
        tool = "tap",
        argsJson = "{}",
        summary = "点击 WLAN",
        targetSummary = "com.android.settings",
        packageName = "com.android.settings",
        workflowStep = WorkflowStep(
            id = "s_rec",
            type = "tap",
            label = "点击 WLAN",
            packageName = "com.android.settings",
            target = Selector(text = "WLAN"),
        ),
        at = 1_000L,
    )

    private class FailingSharedPreferences(private val delegate: SharedPreferences) : SharedPreferences {
        @Volatile var failCommit: Boolean = false

        override fun getAll(): MutableMap<String, *> = delegate.all
        override fun getString(key: String?, defValue: String?): String? = delegate.getString(key, defValue)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            delegate.getStringSet(key, defValues)
        override fun getInt(key: String?, defValue: Int): Int = delegate.getInt(key, defValue)
        override fun getLong(key: String?, defValue: Long): Long = delegate.getLong(key, defValue)
        override fun getFloat(key: String?, defValue: Float): Float = delegate.getFloat(key, defValue)
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = delegate.getBoolean(key, defValue)
        override fun contains(key: String?): Boolean = delegate.contains(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val inner = delegate.edit()
            private fun self(): SharedPreferences.Editor = this
            override fun putString(key: String?, value: String?): SharedPreferences.Editor { inner.putString(key, value); return self() }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor { inner.putStringSet(key, values); return self() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor { inner.putInt(key, value); return self() }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor { inner.putLong(key, value); return self() }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { inner.putFloat(key, value); return self() }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { inner.putBoolean(key, value); return self() }
            override fun remove(key: String?): SharedPreferences.Editor { inner.remove(key); return self() }
            override fun clear(): SharedPreferences.Editor { inner.clear(); return self() }
            override fun commit(): Boolean = if (failCommit) false else inner.commit()
            override fun apply() { if (!failCommit) inner.apply() }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            delegate.registerOnSharedPreferenceChangeListener(listener)
        }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            delegate.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    private fun failingJournal(
        backing: CancelMarkerJournal,
        failPut: AtomicBoolean,
        failRemove: AtomicBoolean,
    ): CancelMarkerJournal = object : CancelMarkerJournal {
        override fun snapshot(): List<DurableCancelMarker> = backing.snapshot()
        override fun put(marker: DurableCancelMarker) {
            if (failPut.get()) throw IllegalStateException("journal put failed")
            backing.put(marker)
        }
        override fun remove(taskId: String) {
            if (failRemove.get()) throw IllegalStateException("journal remove failed")
            backing.remove(taskId)
        }
        override fun clear() {
            if (failRemove.get()) throw IllegalStateException("journal clear failed")
            backing.clear()
        }
    }

    // ------------------------------------------------------------------
    // H14-01: STARTING cancellation persistence across crash windows
    // ------------------------------------------------------------------

    private fun runAutomationCrashWindow(
        pauseHook: String,
        crashPoint: String,
    ) {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val wf = workflow("wf_crash_$pauseHook", "崩溃窗口流程_$pauseHook")
        val db = AppDatabase(context)
        db.saveWorkflow(wf)
        val key = "K_crash_${pauseHook}_${crashPoint}"
        val externalId = "t_crash_${pauseHook}_${crashPoint}"
        val now = System.currentTimeMillis()
        db.saveMcpIdempotencyRecord(
            McpIdempotencyRecord(
                key = key,
                taskId = externalId,
                createdAt = now,
                expiresAt = now + 24 * 3600_000L,
            )
        )
        val h = harness(database = db)
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val threadName = "submit-crash-$pauseHook-$crashPoint"
        val pauseAction = {
            paused.countDown()
            if (!release.await(5, TimeUnit.SECONDS)) error("crash window pause timeout")
        }
        when (pauseHook) {
            "before_admission" -> h.taskEngine.beforeAdmissionPersistHook = {
                if (Thread.currentThread().name == threadName) pauseAction()
            }
            "before_bind" -> h.taskEngine.beforeIdempotencyBindHook = {
                if (Thread.currentThread().name == threadName) pauseAction()
            }
            "before_commit" -> h.taskEngine.beforeStartCommitHook = {
                if (Thread.currentThread().name == threadName) pauseAction()
            }
        }
        val crash = AtomicReference<Throwable?>()
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", key)
            put("on_busy", "reject")
        }
        val worker = Thread({
            try {
                h.taskEngine.submitMcp(
                    instruction = "执行 ${wf.name}",
                    clientName = "client-crash",
                    queueIfBusy = false,
                    idempotencyKey = key,
                    preferredTaskId = externalId,
                )
            } catch (t: Throwable) {
                crash.set(t)
            }
        }, threadName).apply { isDaemon = true; start() }
        try {
            assertTrue("worker must pause at $pauseHook", paused.await(3, TimeUnit.SECONDS))
            assertTrue("cancel accepted while paused", h.taskEngine.cancelTaskById(externalId, "mcp_stop"))
            h.taskEngine.crashAtPointHook = { point ->
                if (point == crashPoint) throw SimulatedProcessCrash(point)
            }
            release.countDown()
            worker.join(5_000)
            assertFalse("worker must finish after simulated crash", worker.isAlive)
            assertTrue(
                "expected simulated crash at $crashPoint, got=${crash.get()}",
                crash.get() is SimulatedProcessCrash,
            )
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            h.taskEngine.beforeIdempotencyBindHook = null
            h.taskEngine.beforeStartCommitHook = null
            h.taskEngine.crashAtPointHook = null
            release.countDown()
            worker.join(2_000)
        }
        db.close()
        val db2 = AppDatabase(context)
        val h2 = harness(database = db2)
        try {
            val get = mcpPayload(h2.mcpServer.getTaskForTest(externalId, 0))
            assertEquals("cancelled", get["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(
                "mcp_stop",
                get["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
            )
            val internalId = db2.getMcpTaskInternalId(externalId)
                ?: error("alias missing after restart")
            val row = db2.getTask(internalId) ?: error("task row missing after restart")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertFalse("must not be interrupted FAILED", row.errorCode == "interrupted")
            val stop = mcpPayload(h2.mcpServer.stopTaskForTest(externalId))
            assertEquals("cancelled", stop["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop", stop["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            val reuse = mcpPayload(
                h2.mcpServer.runTaskForTest(
                    buildJsonObject {
                        put("instruction", "执行 ${wf.name}")
                        put("idempotency_key", key)
                        put("on_busy", "reject")
                    },
                    "client-crash-reuse",
                )
            )
            assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, reuse["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop", reuse["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            assertEquals(0, h2.provider.decideCalls.get())
            assertFalse(h2.gate.isHeld())
        } finally {
            db2.close()
        }
    }

    @Test
    fun h1401StartupCancelCrashWindowsRecoverToCancelled() {
        // Cancel while STARTING and crash at every persistence/commit window (real SQLite close/reopen).
        runAutomationCrashWindow("before_admission", "before_admission_save")
        // H14-01 scenario B: cancel accepted before the first INSERT; admission then persists
        // the row and crashes before exit settlement; restart must still close CANCELLED.
        runAutomationCrashWindow("before_admission", "before_exit_compensation")
        runAutomationCrashWindow("before_bind", "before_idempotency_bind")
        runAutomationCrashWindow("before_commit", "before_start_commit")
        runAutomationCrashWindow("before_commit", "before_exit_compensation")
    }

    @Test
    fun h1401QueueHeadStartingCancelPersistsEvenWhenAlreadyInserted() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val aEntered = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val provider = ScriptedProvider(
            listOf({
                aEntered.countDown()
                if (!releaseA.await(5, TimeUnit.SECONDS)) error("A decide release timeout")
                finishDecision("A完成")
            })
        )
        val h = harness(provider)
        val wf = workflow("wf_queue_head", "队列头取消流程")
        h.db.saveWorkflow(wf)
        val keyB = "K_queue_head_b"
        val taskA = Thread({ h.taskEngine.submit("任务A", TaskSource.APP) }, "task-a-m1401").apply {
            isDaemon = true; start()
        }
        val headEntered = CountDownLatch(1)
        val releaseHead = CountDownLatch(1)
        val drainFinished = CountDownLatch(1)
        // Task A already passed admission; only the queued head reaches this hook.
        h.taskEngine.beforeIdempotencyBindHook = {
            headEntered.countDown()
            if (!releaseHead.await(5, TimeUnit.SECONDS)) error("queue head pause timeout")
        }
        h.taskEngine.afterDrainFinishedHook = { drainFinished.countDown() }
        lateinit var externalId: String
        try {
            assertTrue("task A must be running", aEntered.await(3, TimeUnit.SECONDS))
            val queuedPayload = mcpPayload(
                h.mcpServer.runTaskForTest(
                    buildJsonObject {
                        put("instruction", "执行 ${wf.name}")
                        put("idempotency_key", keyB)
                        put("on_busy", "queue")
                        put("wait_seconds", 0)
                    },
                    "client-queue-head",
                )
            )
            externalId = queuedPayload["task_id"]?.jsonPrimitive?.contentOrNull
                ?: error("queued task id missing: $queuedPayload")
            assertEquals("queued", queuedPayload["status"]?.jsonPrimitive?.contentOrNull)
            releaseA.countDown()
            taskA.join(5_000)
            assertTrue("queue head must pause after admission saved RUNNING before commit",
                headEntered.await(5, TimeUnit.SECONDS))
            // Scenario A: admit() persisted RUNNING row, queue head not committed yet.
            val aliasBefore = h.db.getMcpTaskInternalId(externalId)
            assertNotNull("admission must persist alias before task row", aliasBefore)
            val rowBefore = h.db.getTask(aliasBefore!!) ?: error("admission task row missing")
            assertEquals(TaskStatus.RUNNING, rowBefore.status)
            assertTrue("stop_task cancelQueued path must accept",
                h.taskEngine.cancelTaskById(externalId, "mcp_stop"))
            h.taskEngine.crashAtPointHook = { point ->
                if (point == "before_idempotency_bind") throw SimulatedProcessCrash(point)
            }
            releaseHead.countDown()
            assertTrue("drainer must finish after simulated crash",
                drainFinished.await(5, TimeUnit.SECONDS))
        } finally {
            h.taskEngine.beforeIdempotencyBindHook = null
            h.taskEngine.afterDrainFinishedHook = null
            h.taskEngine.crashAtPointHook = null
            releaseA.countDown()
            releaseHead.countDown()
            taskA.join(2_000)
        }
        h.db.close()
        val db2 = AppDatabase(context)
        val h2 = harness(database = db2)
        try {
            val get = mcpPayload(h2.mcpServer.getTaskForTest(externalId, 0))
            assertEquals("cancelled", get["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("mcp_stop", get["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
            val internalId = db2.getMcpTaskInternalId(externalId)
                ?: error("alias must be preserved")
            val row = db2.getTask(internalId) ?: error("cancelled row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertFalse("must not become FAILED(interrupted)", row.errorCode == "interrupted")
            val stop = mcpPayload(h2.mcpServer.stopTaskForTest(externalId))
            assertEquals("cancelled", stop["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("true", stop["terminal"]?.jsonPrimitive?.contentOrNull)
            val reuse = mcpPayload(h2.mcpServer.runTaskForTest(
                buildJsonObject {
                    put("instruction", "执行 ${wf.name}")
                    put("idempotency_key", keyB)
                    put("on_busy", "reject")
                },
                "client-queue-head-reuse",
            ))
            assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, reuse["task_id"]?.jsonPrimitive?.contentOrNull)
        } finally {
            db2.close()
        }
    }

    // ------------------------------------------------------------------
    // H14-02: realtime segment recorder + live session tracker clear barrier
    // ------------------------------------------------------------------

    @Test
    fun h1402RecordingAndLiveSessionFinishNeverWriteOldGenerationAfterClear() {
        val context = app()
        clearAllTestPrefs(context)
        val h = harness()
        val recorder = RecordingController(
            sink = SegmentSink { segment -> h.db.saveSegment(segment) },
            dataBarrier = h.taskEngine,
        )
        val finished = CopyOnWriteArrayList<LiveSessionRecord>()
        val tracker = LiveSessionTracker(
            db = h.db,
            onFinished = { session, _ -> finished += session },
        )
        tracker.attachDataClearBarrier(h.taskEngine)
        h.taskEngine.addDataClearPreHook {
            recorder.invalidateForDataClear()
            tracker.invalidateForDataClear()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += scope
        val snapshots = UiDataSnapshots(h.db, h.taskEngine, scope)

        // Live session + active recording paused right before the DB save.
        val sessionId = tracker.begin(LiveSessionTracker.SOURCE_PHONE) ?: error("session begin failed")
        assertTrue(recorder.start("phone"))
        recorder.onStepEvent(stepEvent("旧代次指令"))
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        recorder.beforeSaveSegmentHook = {
            if (Thread.currentThread().name == "stop-old-recording") {
                paused.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("recording stop hook timeout")
            }
        }
        val stopResult = AtomicReference<RecordedSegment?>()
        val stopThread = Thread({ stopResult.set(recorder.stop()) }, "stop-old-recording").apply {
            isDaemon = true; start()
        }
        try {
            assertTrue("recorder must pause before DB save", paused.await(3, TimeUnit.SECONDS))
            val receipt = h.taskEngine.resetAfterDataCleared()
            assertTrue("clear must succeed: ${receipt.error}", receipt.cleared)
            recorder.beforeSaveSegmentHook = null
            release.countDown()
            stopThread.join(5_000)
            assertFalse(stopThread.isAlive)
            assertNull("old-generation stop must not return/save a segment", stopResult.get())
            assertTrue("DB must not receive old segment", h.db.listSegments().isEmpty())
            assertFalse(recorder.state.value.active)
            assertNull(tracker.currentSessionId())
            runBlocking { snapshots.refresh().join() }
            assertTrue(snapshots.history.value.items.isEmpty())
        } finally {
            recorder.beforeSaveSegmentHook = null
            release.countDown()
            stopThread.join(2_000)
        }

        // Live session finish paused before write: clear wins and old finish never writes.
        val session2 = tracker.begin(LiveSessionTracker.SOURCE_WEB) ?: error("second session begin failed")
        h.db.saveTask(
            TaskRecord(
                id = "task_live_s2",
                source = TaskSource.WEB.wire,
                instruction = "旧会话任务",
                status = TaskStatus.SUCCEEDED,
                createdAt = 1L,
                startedAt = 1L,
                finishedAt = 2L,
                sessionId = session2,
            )
        )
        val finishPaused = CountDownLatch(1)
        val finishRelease = CountDownLatch(1)
        tracker.beforeFinishSaveHook = {
            if (Thread.currentThread().name == "finish-old-live") {
                finishPaused.countDown()
                if (!finishRelease.await(5, TimeUnit.SECONDS)) error("finish hook timeout")
            }
        }
        val finishResult = AtomicReference<LiveSessionRecord?>()
        val finishThread = Thread({ finishResult.set(tracker.finish()) }, "finish-old-live").apply {
            isDaemon = true; start()
        }
        try {
            assertTrue("finish must pause before write", finishPaused.await(3, TimeUnit.SECONDS))
            assertTrue(h.taskEngine.resetAfterDataCleared().cleared)
            tracker.beforeFinishSaveHook = null
            finishRelease.countDown()
            finishThread.join(5_000)
            assertFalse(finishThread.isAlive)
            assertNull("old finish must not publish or save", finishResult.get())
            assertNull(h.db.getLiveSession(session2))
            assertTrue("onFinished must not fire for stale generation", finished.isEmpty())
            assertTrue(h.db.listTasks().isEmpty())
        } finally {
            tracker.beforeFinishSaveHook = null
            finishRelease.countDown()
            finishThread.join(2_000)
        }

        // Clear first, then stop/discard must never write old recording; normal flow works after clear.
        assertTrue(recorder.start("phone"))
        recorder.onStepEvent(stepEvent("清除前指令"))
        assertTrue(h.taskEngine.resetAfterDataCleared().cleared)
        recorder.stop()
        recorder.cancel()
        assertTrue("stop after clear must not save", h.db.listSegments().isEmpty())
        assertNull(tracker.currentSessionId())
        val freshSession = tracker.begin(LiveSessionTracker.SOURCE_PHONE)
        assertNotNull(freshSession)
        h.db.saveTask(
            TaskRecord(
                id = "task_live_fresh",
                source = TaskSource.APP.wire,
                instruction = "新代次任务",
                status = TaskStatus.SUCCEEDED,
                createdAt = 5L,
                startedAt = 5L,
                finishedAt = 6L,
                sessionId = freshSession,
            )
        )
        val savedSession = tracker.finish()
        assertNotNull("normal finish must save new generation session", savedSession)
        assertTrue(finished.isNotEmpty())
        assertTrue(recorder.start("phone"))
        recorder.onStepEvent(stepEvent("新代次指令"))
        val savedSegment = recorder.stop()
        assertNotNull("normal recording must save segment", savedSegment)
        assertEquals(1, h.db.listSegments().size)
        assertEquals(savedSegment, h.db.listSegments().single())
    }

    // ------------------------------------------------------------------
    // H14-03 + M14-06: UI snapshot epoch safety and readFailure states
    // ------------------------------------------------------------------

    @Test
    fun h1403UiSnapshotsDropOldGenerationAndRejectStaleOperations() {
        val context = app()
        clearAllTestPrefs(context)
        val h = harness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += scope
        val snapshots = UiDataSnapshots(h.db, h.taskEngine, scope)
        val wfOld = workflow("wf_ui_old", "旧快照流程")
        h.db.saveWorkflow(wfOld)
        h.db.saveTask(
            TaskRecord(
                id = "task_ui_old",
                source = TaskSource.APP.wire,
                instruction = "旧记录",
                status = TaskStatus.SUCCEEDED,
                createdAt = 1L,
                startedAt = 1L,
                finishedAt = 2L,
                resultSummary = "完成",
            )
        )
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }

        // First-load failure: no old snapshot exists, availability is UNAVAILABLE (not empty state).
        h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_ui_offline")
        try {
            runBlocking { snapshots.refresh().join() }
            val failure = snapshots.readFailure.value ?: error("first load failure must be exposed")
            assertNotNull(failure.workflowsError)
            assertFalse("empty initial snapshot must not be marked cached", failure.workflowsCached)
            assertEquals(UiListAvailability.UNAVAILABLE, workflowListAvailability(snapshots.workflows.value, failure))
            assertTrue(snapshots.workflows.value.workflows.isEmpty())
        } finally {
            h.db.writableDatabase.execSQL("ALTER TABLE workflows_ui_offline RENAME TO workflows")
        }
        runBlocking { snapshots.retry().join() }
        assertNull(snapshots.readFailure.value)
        val oldEpoch = snapshots.workflows.value.epoch
        assertEquals(listOf(wfOld.id), snapshots.workflows.value.workflows.map { it.id })
        val oldSnapshot = snapshots.workflows.value
        val oldHistory = snapshots.history.value
        assertTrue(oldHistory.items.isNotEmpty())

        // Same-epoch read failure keeps the same-epoch snapshot as stale cache.
        h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_ui_offline2")
        try {
            runBlocking { snapshots.refresh().join() }
            val failure = snapshots.readFailure.value ?: error("same-epoch failure must be exposed")
            assertTrue("same-epoch cache flag", failure.workflowsCached)
            assertEquals(UiListAvailability.STALE_CACHE, workflowListAvailability(snapshots.workflows.value, failure))
            assertEquals(listOf(wfOld.id), snapshots.workflows.value.workflows.map { it.id })
        } finally {
            h.db.writableDatabase.execSQL("ALTER TABLE workflows_ui_offline2 RENAME TO workflows")
        }
        runBlocking { snapshots.retry().join() }
        assertNull(snapshots.readFailure.value)

        // Clear: old content disappears immediately at the new epoch, even before refresh fails.
        assertTrue(h.taskEngine.resetAfterDataCleared().cleared)
        val newEpoch = h.taskEngine.currentDataEpoch()
        assertTrue(newEpoch > oldEpoch)
        assertEquals("old workflows dropped immediately", newEpoch, snapshots.workflows.value.epoch)
        assertTrue(snapshots.workflows.value.workflows.isEmpty())
        assertEquals(newEpoch, snapshots.history.value.epoch)
        assertTrue(snapshots.history.value.items.isEmpty())

        // New-generation read failure: unavailable, never old-generation content.
        h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_ui_offline3")
        h.db.writableDatabase.execSQL("ALTER TABLE tasks RENAME TO tasks_ui_offline3")
        try {
            runBlocking { snapshots.refresh().join() }
            val failure = snapshots.readFailure.value ?: error("new-generation failure must be exposed")
            assertEquals(newEpoch, failure.epoch)
            assertFalse(failure.workflowsCached)
            assertFalse(failure.historyCached)
            assertEquals(UiListAvailability.UNAVAILABLE, workflowListAvailability(snapshots.workflows.value, failure))
            assertEquals(UiListAvailability.UNAVAILABLE, historyListAvailability(snapshots.history.value, failure))
            assertTrue(snapshots.workflows.value.workflows.isEmpty())
            assertTrue(snapshots.history.value.items.isEmpty())

            // Every old-generation UI operation must be rejected without DB/scheduler writes.
            val saveOld = WorkflowUiActions.saveWorkflow(
                h.taskEngine, h.db, scheduler, oldSnapshot.workflows.single().copy(enabled = true),
                oldEpoch, schedule = true,
            )
            assertFalse("old workflow save must be rejected", saveOld.saved)
            assertFalse("old workflow delete must be rejected",
                WorkflowUiActions.deleteWorkflow(h.taskEngine, h.db, scheduler, wfOld.id, oldEpoch))
            assertFalse("old history delete must be rejected",
                WorkflowUiActions.deleteHistoryRecord(
                    h.taskEngine, h.db, dev.droidcue.app.data.RecordKind.TASK, "task_ui_old", oldEpoch,
                ))
            assertFalse("old snapshot schedule must be rejected", scheduler.schedule(oldSnapshot.workflows.single(), dataEpoch = oldEpoch))
            val oldRun = h.runner.run(oldSnapshot.workflows.single(), dataEpoch = oldEpoch)
            assertTrue("old snapshot run must be rejected: $oldRun", oldRun is RunStart.Error && oldRun.code == "data_cleared")
        } finally {
            h.db.writableDatabase.execSQL("ALTER TABLE workflows_ui_offline3 RENAME TO workflows")
            h.db.writableDatabase.execSQL("ALTER TABLE tasks_ui_offline3 RENAME TO tasks")
        }
        assertNull(h.db.getWorkflow(wfOld.id))
        assertNull(h.db.getTask("task_ui_old"))
        runBlocking { snapshots.retry().join() }
        assertNull(snapshots.readFailure.value)
        assertEquals(newEpoch, snapshots.workflows.value.epoch)

        // New-generation operations work after a successful refresh.
        val wfNew = workflow("wf_ui_new", "新快照流程")
        val saveNew = WorkflowUiActions.saveWorkflow(
            h.taskEngine, h.db, scheduler, wfNew, newEpoch, schedule = false,
        )
        assertTrue("new generation save must succeed", saveNew.saved)
        h.db.saveTask(
            TaskRecord(
                id = "task_ui_new",
                source = TaskSource.APP.wire,
                instruction = "新记录",
                status = TaskStatus.SUCCEEDED,
                createdAt = 5L,
                startedAt = 5L,
                finishedAt = 6L,
                resultSummary = "完成",
            )
        )
        runBlocking { snapshots.retry().join() }
        assertEquals(listOf(wfNew.id), snapshots.workflows.value.workflows.map { it.id })
        assertTrue(WorkflowUiActions.deleteHistoryRecord(
            h.taskEngine, h.db, dev.droidcue.app.data.RecordKind.TASK, "task_ui_new", newEpoch,
        ))
        assertNull(h.db.getTask("task_ui_new"))
        assertEquals(UiListAvailability.OK, workflowListAvailability(snapshots.workflows.value, snapshots.readFailure.value))
    }

    // ------------------------------------------------------------------
    // H14-04: damaged journal entries, commit failures, no plaintext
    // ------------------------------------------------------------------

    @Test
    fun h1404DamagedJournalEntriesStayProtectedAndRecoverSources() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val now = System.currentTimeMillis()
        val db = AppDatabase(context)
        db.saveTask(
            TaskRecord(
                id = "r_badtype",
                source = TaskSource.MCP.wire,
                instruction = "损坏类型任务",
                status = TaskStatus.RUNNING,
                createdAt = now,
                startedAt = now,
            )
        )
        db.saveTask(
            TaskRecord(
                id = "r_badjson",
                source = TaskSource.MCP.wire,
                instruction = "损坏JSON任务",
                status = TaskStatus.RUNNING,
                createdAt = now,
                startedAt = now,
            )
        )
        db.saveMcpTaskAlias("t_badtype", "r_badtype", now)
        db.saveMcpTaskAlias("t_badjson", "r_badjson", now)
        val prefs = context.getSharedPreferences(SharedPrefsCancelMarkerJournal.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt("cancel_marker:r_badtype", 7) // non-String value
            .putString("cancel_marker:r_badjson", "{\"taskId\":\"r_badjson\",\"source\":\"web_stop\"") // damaged JSON
            .commit()

        val rawJournal = SharedPrefsCancelMarkerJournal(context)
        val snapshots = rawJournal.snapshot()
        val badType = snapshots.single { it.taskId == "r_badtype" }
        val badJson = snapshots.single { it.taskId == "r_badjson" }
        assertTrue("non-String entry must not be skipped", badType.payloadDamaged)
        assertTrue(badType.sourceDamaged)
        assertTrue("damaged JSON must not be skipped", badJson.payloadDamaged)

        val h = harness(database = db)
        try {
            assertNull("damaged entries must stay recoverable", h.taskEngine.startupRecoveryUnavailable())
            val rowType = db.getTask("r_badtype") ?: error("row missing")
            assertEquals(TaskStatus.CANCELLED, rowType.status)
            assertFalse("must not be FAILED(interrupted)", rowType.errorCode == "interrupted")
            val typeStatus = h.taskEngine.statusFor("t_badtype") ?: error("badtype status missing")
            assertEquals("cancelled", typeStatus.status)
            assertEquals("cancelled_before_start", rowType.cancelReason)
            val rowJson = db.getTask("r_badjson") ?: error("row missing")
            assertEquals(TaskStatus.CANCELLED, rowJson.status)
            assertEquals("web_stop", rowJson.cancelReason)
            assertTrue("damaged markers cleaned after closure", rawJournal.snapshot().isEmpty())
        } finally {
            runCatching { db.close() }
        }
    }

    @Test
    fun h1404JournalCommitFailuresAreNotSwallowedAndPlaintextStripped() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val delegate = context.getSharedPreferences("journal_test_prefs", Context.MODE_PRIVATE)
        delegate.edit().clear().commit()
        val prefs = FailingSharedPreferences(delegate)
        val journal = SharedPrefsCancelMarkerJournal(context, prefs)
        journal.put(
            DurableCancelMarker(
                taskId = "r_secret",
                source = "mcp_stop",
                externalId = "t_secret",
                instruction = "绝密验证码123456",
            )
        )
        val stored = delegate.all.values.filterIsInstance<String>().joinToString("|")
        assertFalse("raw instruction must not be persisted in journal", stored.contains("绝密验证码123456"))
        assertTrue(journal.snapshot().none { it.instruction.contains("绝密") })
        assertEquals("mcp_stop", journal.snapshot().single().source)

        prefs.failCommit = true
        assertTrue("remove failure must throw", runCatching { journal.remove("r_secret") }.isFailure)
        assertTrue("clear failure must throw", runCatching { journal.clear() }.isFailure)
        assertFalse("checked remove reports failure", journal.removeChecked("r_secret"))
        assertFalse("checked clear reports failure", journal.clearChecked())
        assertEquals("marker must remain while commit fails", listOf("r_secret"), journal.snapshot().map { it.taskId })
        prefs.failCommit = false
        assertTrue(journal.removeChecked("r_secret"))
        assertTrue(journal.snapshot().isEmpty())

        // Clear-all-data succeeds in DB while journal clear fails -> receipt incomplete; retry cleans.
        val db = AppDatabase(context)
        val now = System.currentTimeMillis()
        val h = harness(database = db, cancelMarkerJournal = journal)
        try {
            db.saveTask(
                TaskRecord(
                    id = "r_clear_journal",
                    source = TaskSource.MCP.wire,
                    instruction = "清除日志失败任务",
                    status = TaskStatus.RUNNING,
                    createdAt = now,
                    startedAt = now,
                )
            )
            journal.put(DurableCancelMarker("r_clear_journal", "mcp_stop"))
            prefs.failCommit = true
            val receipt = h.taskEngine.resetAfterDataCleared()
            assertTrue("DB clear must still report cleared=true", receipt.cleared)
            assertTrue("journal clear failure must mark cleanup pending", receipt.cleanupPending)
            assertTrue(
                "receipt error must name journal failure: ${receipt.error}",
                receipt.error.orEmpty().contains("取消保护日志"),
            )
            assertNotNull("journal cleanup fault must be queryable", h.taskEngine.cancelJournalCleanupUnavailable())
            assertNotNull("overall clear cleanup must be queryable", h.taskEngine.dataClearCleanupUnavailable())
            assertTrue("journal marker must remain until commit succeeds", journal.snapshot().isNotEmpty())
            prefs.failCommit = false
            assertTrue("journal cleanup retry must succeed", h.taskEngine.retryCancelJournalCleanup())
            assertTrue("journal data must finally be deleted", journal.snapshot().isEmpty())
            assertNull(h.taskEngine.cancelJournalCleanupUnavailable())
            assertNull(
                "journal cleanup retry must clear the queryable clear-cleanup fault",
                h.taskEngine.dataClearCleanupUnavailable(),
            )
        } finally {
            runCatching { db.close() }
        }
    }

    // ------------------------------------------------------------------
    // M14-01: Settings clear preflight (stopWeb failure aborts clear)
    // ------------------------------------------------------------------

    @Test
    fun m1401StopWebFailureAbortsClearKeepsSettingsAndReleasesRecording() {
        val context = app()
        clearAllTestPrefs(context)
        val container = AppContainer(context)
        try {
            val wf = workflow("wf_clear_web_fail", "清除前流程")
            container.db.saveWorkflow(wf)
            container.settingsStore.update { it.copy(webEnabled = true, mcpEnabled = false) }
            val epochBefore = container.taskEngine.currentDataEpoch()
            assertTrue(container.recordingController.start("phone"))
            container.recordingController.onStepEvent(stepEvent("清除前录制"))
            val liveStart = container.webLiveSession.start()
            assertTrue("web live must start: ${liveStart.message}", liveStart.ok)
            container.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_segment_insert_m1401 BEFORE INSERT ON record_segments " +
                    "BEGIN SELECT RAISE(ABORT, 'segment write failed'); END",
            )
            try {
                val error = container.stopRemoteServicesForDataClear()
                assertNotNull("stopWeb failure must abort clear preflight", error)
                assertTrue(error.orEmpty().contains("停止网页控制台/实时指令失败"))
                assertTrue("failing service switch must keep original value",
                    container.settingsStore.state.value.webEnabled)
                assertEquals("clear preflight failure must not advance epoch",
                    epochBefore, container.taskEngine.currentDataEpoch())
                assertNotNull("DB data must remain intact on aborted clear", container.db.getWorkflow(wf.id))
                assertFalse("recording must be released", container.recordingController.state.value.active)
                assertNull("live session must be released", container.liveSessionTracker.currentSessionId())
                assertFalse("web live state must be closed", container.webLiveSession.active())
            } finally {
                container.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_segment_insert_m1401")
            }
            // Fix storage: stopping succeeds and the clear completes normally afterwards.
            assertNull(container.stopRemoteServicesForDataClear())
            assertFalse(container.settingsStore.state.value.webEnabled)
            val receipt = container.taskEngine.resetAfterDataCleared()
            assertTrue("clear after preflight succeeds: ${receipt.error}", receipt.cleared)
            assertNull(container.db.getWorkflow(wf.id))
            assertTrue(container.taskEngine.currentDataEpoch() > epochBefore)
        } finally {
            runCatching { container.db.close() }
        }
    }

    // ------------------------------------------------------------------
    // M14-02: startup recovery failure + cancel protection retry via MCP only
    // ------------------------------------------------------------------

    private fun verifyMpcOnlyRecovery(useStopTask: Boolean) {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val now = System.currentTimeMillis()
        val internalId = "r_m1402_recover"
        val externalId = "t_m1402_recover"
        val key = "K_m1402_recover_$useStopTask"
        val db = AppDatabase(context)
        db.saveTask(
            TaskRecord(
                id = internalId,
                source = TaskSource.MCP.wire,
                instruction = "启动恢复故障取消任务",
                status = TaskStatus.RUNNING,
                createdAt = now,
                startedAt = now,
            )
        )
        db.saveMcpIdempotencyRecord(
            McpIdempotencyRecord(
                key = key,
                taskId = externalId,
                internalId = internalId,
                createdAt = now,
                expiresAt = now + 24 * 3600_000L,
            )
        )
        db.saveMcpTaskAlias(externalId, internalId, now)
        val backing = SharedPrefsCancelMarkerJournal(context)
        backing.put(DurableCancelMarker(internalId, "mcp_stop", externalId = externalId))
        val failPut = AtomicBoolean(true)
        val failRemove = AtomicBoolean(true)
        val journal = failingJournal(backing, failPut, failRemove)
        db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_comp_insert_m1402 BEFORE INSERT ON task_compensations " +
                "BEGIN SELECT RAISE(ABORT, 'intent write failed'); END",
        )
        db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_cancel_marker_m1402 BEFORE UPDATE OF cancel_reason ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'cancel marker write failed'); END",
        )
        val h = harness(database = db, cancelMarkerJournal = journal)
        try {
            assertNotNull("startup recovery must stay unavailable", h.taskEngine.startupRecoveryUnavailable())
            val recoveryReceipt = mcpPayload(h.mcpServer.getTaskForTest(externalId, 0))
            assertEquals("startup_recovery_unavailable",
                recoveryReceipt["result"]?.jsonObject?.get("error_code")?.jsonPrimitive?.contentOrNull)
            assertFalse("local cancel must fail while persistence is blocked",
                h.taskEngine.cancelLocalTaskById(externalId, "mcp_stop"))
            val rowBefore = db.getTask(internalId) ?: error("row missing")
            assertEquals(TaskStatus.RUNNING, rowBefore.status)
            assertNull(rowBefore.cancelReason)

            // Storage recovers: only MCP query or stop triggers the protection retry + closure.
            db.writableDatabase.execSQL("DROP TRIGGER fail_comp_insert_m1402")
            db.writableDatabase.execSQL("DROP TRIGGER fail_cancel_marker_m1402")
            failPut.set(false)
            failRemove.set(false)
            val payload = if (useStopTask) {
                mcpPayload(h.mcpServer.stopTaskForTest(externalId))
            } else {
                mcpPayload(h.mcpServer.getTaskForTest(externalId, 0))
            }
            // Even if stop_task reports cancel_accepted=false because the task is already
            // terminal after retry, the observed status must be the real CANCELLED terminal.
            waitUntil(5_000L) { h.taskEngine.statusFor(externalId)?.status == "cancelled" }
            val status = h.taskEngine.statusFor(externalId)
            assertEquals("cancelled", status?.status)
            assertEquals("mcp_stop", status?.cancelReason)
            assertTrue(status?.terminal == true)
            val row = db.getTask(internalId) ?: error("row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertTrue(db.loadTaskCompensations().isEmpty())
            assertEquals(internalId, db.getMcpTaskInternalId(externalId))
            assertTrue(backing.snapshot().isEmpty())
            if (useStopTask) {
                assertEquals(
                    "mcp_stop",
                    payload["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
                )
            }
        } finally {
            runCatching { db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_insert_m1402") }
            runCatching { db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_cancel_marker_m1402") }
            runCatching { db.close() }
        }
    }

    @Test
    fun m1402MpcQueryAndStopBothTriggerRecoveryClosure() {
        verifyMpcOnlyRecovery(useStopTask = false)
        verifyMpcOnlyRecovery(useStopTask = true)
    }

    // ------------------------------------------------------------------
    // M14-03: scheduler commit failure + corrupt entries cleanup
    // ------------------------------------------------------------------

    @Test
    fun m1403ScheduleCommitFailureAndCorruptEntriesAreCleaned() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val triggerDelegate = context.getSharedPreferences("trigger_fail_m1403", Context.MODE_PRIVATE)
        triggerDelegate.edit().clear().commit()
        val triggerPrefs = FailingSharedPreferences(triggerDelegate)
        val retryPrefs = SharedPrefsScheduledRetryPersistence(context)
        val triggerPersistence = SharedPrefsScheduledTriggerPersistence(context, triggerPrefs)
        val h = harness()
        val scheduler = WorkflowScheduler(
            context,
            h.db,
            triggerPersistence = triggerPersistence,
            retryPersistence = retryPrefs,
            dataBarrier = h.taskEngine,
        )
        h.taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }
        val now = System.currentTimeMillis()
        val wfOld = workflow("wf_m1403_old", "旧提交失败流程", enabled = true, atMillis = now + 3_600_000L)
        h.db.saveWorkflow(wfOld)
        assertTrue("old schedule must commit", scheduler.schedule(wfOld, now = now))
        scheduler.postNotExecuted(
            workflow = wfOld,
            scheduledAt = now + 3_600_000L,
            triggerToken = "tok_m1403",
            reason = WorkflowMissedRunPolicy.REASON_MISSED,
            kind = ScheduledRetryPolicy.KIND_MISSED,
            autoDisabledOnce = false,
        )
        // Corrupt entries (non-String + bad JSON) must be enumerated for alarm/notification revoke.
        triggerDelegate.edit()
            .putInt("scheduled_instance:wf_corrupt_int", 3)
            .putString("scheduled_instance:wf_corrupt_json", "{broken")
            .commit()
        retryDelegate(context).edit()
            .putString("retry_credential:wf_corrupt_retry", "{broken")
            .commit()
        val cancelledNotifications = CopyOnWriteArrayList<String>()
        val cancelledAlarms = CopyOnWriteArrayList<String>()
        scheduler.cancelNotificationHook = { id -> cancelledNotifications += id }
        scheduler.cancelAlarmHook = { id -> cancelledAlarms += id }
        triggerPrefs.failCommit = true
        val receipt = h.taskEngine.resetAfterDataCleared()
        assertTrue("DB clear must still succeed: ${receipt.error}", receipt.cleared)
        assertTrue("trigger commit failure must keep cleanup pending", receipt.cleanupPending)
        assertTrue(scheduler.dataClearCleanupPending())
        assertTrue(
            "cleanup error must name trigger removal: ${scheduler.dataClearCleanupError()}",
            scheduler.dataClearCleanupError().orEmpty().contains("删除触发器计划"),
        )
        assertTrue("old trigger entry must remain while commit fails",
            triggerPrefs.getString("scheduled_instance:${wfOld.id}", null) != null)
        assertTrue("corrupt non-String entry must be targeted",
            "wf_corrupt_int" in cancelledAlarms && "wf_corrupt_int" in cancelledNotifications)
        assertTrue("corrupt JSON entry must be targeted",
            "wf_corrupt_json" in cancelledAlarms && "wf_corrupt_json" in cancelledNotifications)
        assertFalse("new generation must fail closed while cleanup pending",
            scheduler.schedule(workflow("wf_m1403_new_blocked", "阻塞流程", enabled = true, atMillis = now + 7_200_000L), now = now + 10))

        triggerPrefs.failCommit = false
        scheduler.cancelNotificationHook = null
        scheduler.cancelAlarmHook = null
        assertTrue("retry must finish cleanup", scheduler.retryDataClearCleanup())
        assertFalse(scheduler.dataClearCleanupPending())
        assertTrue("all trigger entries including corrupt must be deleted",
            triggerPersistence.snapshotIds().isEmpty())
        assertTrue("all retry entries including corrupt must be deleted",
            retryPrefs.snapshotIds().isEmpty())
        assertNull(SharedPrefsClearCleanupWorkOrderPersistence(context).load())
        triggerDelegate.edit().clear().commit()
    }

    private fun retryDelegate(context: Context): SharedPreferences =
        context.getSharedPreferences(SharedPrefsScheduledRetryPersistence.PREFS_NAME, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------
    // M14-04: interrupted cleanup wait fail-closed + inspection waits for cleanup
    // ------------------------------------------------------------------

    @Test
    fun m1404InterruptedWaitFailsClosedAndInspectionCannotDropOldIds() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        val now = System.currentTimeMillis()
        val wfOld = workflow("wf_m1404_old", "冻结窗口旧流程", enabled = true, atMillis = now + 3_600_000L)
        h.db.saveWorkflow(wfOld)
        assertTrue(scheduler.schedule(wfOld, now = now))
        val shadowAlarm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
        assertEquals(1, shadowAlarm.scheduledAlarms.size)
        scheduler.postNotExecuted(
            workflow = wfOld,
            scheduledAt = now + 3_600_000L,
            triggerToken = "tok_m1404",
            reason = WorkflowMissedRunPolicy.REASON_MISSED,
            kind = ScheduledRetryPolicy.KIND_MISSED,
            autoDisabledOnce = false,
        )
        val cleanupEntered = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        h.taskEngine.addDataClearCleanupListener {
            cleanupEntered.countDown()
            if (!releaseCleanup.await(5, TimeUnit.SECONDS)) error("blocking cleanup timeout")
            true
        }
        h.taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }
        val clearReceipt = AtomicReference<dev.droidcue.app.task.DataClearReceipt?>()
        val clearThread = Thread({ clearReceipt.set(h.taskEngine.resetAfterDataCleared()) }, "clear-m1404").apply {
            isDaemon = true; start()
        }
        try {
            assertTrue("clear cleanup listener must hold post-barrier cleanup",
                cleanupEntered.await(3, TimeUnit.SECONDS))
            val inspectionDone = CountDownLatch(1)
            val inspection = Thread({
                scheduler.checkMissedRuns(now + 10)
                inspectionDone.countDown()
            }, "inspect-m1404").apply { isDaemon = true; start() }
            // Inspection must wait for pending cleanup and must not delete old trigger ids early.
            Thread.sleep(120)
            assertFalse("inspection must not pass cleanup freeze", inspectionDone.await(10, TimeUnit.MILLISECONDS))
            assertNotNull("old trigger must still be recoverable before listener cleanup",
                SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfOld.id])
            // Interrupted wait must return failure and restore the interrupt flag.
            val awaitResult = AtomicBoolean(true)
            val interruptedFlag = AtomicBoolean(false)
            val waiter = Thread({
                awaitResult.set(h.taskEngine.awaitDataClearCleanup())
                interruptedFlag.set(Thread.currentThread().isInterrupted)
            }, "wait-m1404").apply { isDaemon = true; start() }
            waitUntil(1_000L) { waiter.state == Thread.State.WAITING || waiter.state == Thread.State.TIMED_WAITING }
            waiter.interrupt()
            waiter.join(3_000)
            assertFalse(waiter.isAlive)
            assertFalse("interrupted wait must fail closed", awaitResult.get())
            assertTrue("interrupt flag must be restored", interruptedFlag.get())
            // Interrupted schedule attempt while cleanup pending must fail closed and restore flag.
            val scheduleResult = AtomicBoolean(true)
            val scheduleInterrupted = AtomicBoolean(false)
            val wfBlocked = workflow("wf_m1404_blocked", "中断排程流程", enabled = true, atMillis = now + 7_200_000L)
            val schedulerWaiter = Thread({
                scheduleResult.set(scheduler.schedule(wfBlocked, now = now + 15))
                scheduleInterrupted.set(Thread.currentThread().isInterrupted)
            }, "sched-m1404").apply { isDaemon = true; start() }
            waitUntil(2_000L) {
                schedulerWaiter.state == Thread.State.WAITING || schedulerWaiter.state == Thread.State.TIMED_WAITING
            }
            schedulerWaiter.interrupt()
            schedulerWaiter.join(3_000)
            assertFalse(schedulerWaiter.isAlive)
            assertFalse("interrupted scheduler wait must fail closed", scheduleResult.get())
            assertTrue("scheduler interrupt flag must be restored", scheduleInterrupted.get())
            assertNull("interrupted schedule must not persist a plan",
                SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfBlocked.id])

            releaseCleanup.countDown()
            assertTrue("inspection must finish after cleanup released", inspectionDone.await(3, TimeUnit.SECONDS))
            inspection.join(2_000)
            assertTrue("clear must complete", clearReceipt.get()?.cleared == true)
            assertEquals("old trigger must be cleaned", null,
                SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfOld.id])
            assertNull("old notification must be revoked",
                Shadows.shadowOf(context.getSystemService(NotificationManager::class.java))
                    .getNotification(
                        WorkflowMissedRunPolicy.notificationTag(wfOld.id),
                        WorkflowMissedRunPolicy.notificationId(wfOld.id),
                    ))
            assertTrue("old alarm must be revoked", shadowAlarm.scheduledAlarms.isEmpty())
            // New generation can schedule normally after cleanup completed.
            val wfNew = workflow("wf_m1404_new", "新代次流程", enabled = true, atMillis = now + 7_200_000L)
            h.db.saveWorkflow(wfNew)
            assertTrue(scheduler.schedule(wfNew, now = now + 20, dataEpoch = h.taskEngine.currentDataEpoch()))
            assertTrue("old id must not be resurrected",
                SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfOld.id] == null)
        } finally {
            releaseCleanup.countDown()
            clearThread.join(3_000)
        }
    }

    // ------------------------------------------------------------------
    // M14-05: cleanup work order persists across scheduler restart
    // ------------------------------------------------------------------

    @Test
    fun m1405CleanupWorkOrderPersistsAcrossSchedulerRestart() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val scheduler1 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearCleanupListener { scheduler1.resetAfterDataCleared() }
        val now = System.currentTimeMillis()
        val wfOld = workflow("wf_m1405_old", "重启清理旧流程", enabled = true, atMillis = now + 3_600_000L)
        h.db.saveWorkflow(wfOld)
        assertTrue(scheduler1.schedule(wfOld, now = now))
        scheduler1.postNotExecuted(
            workflow = wfOld,
            scheduledAt = now + 3_600_000L,
            triggerToken = "tok_m1405",
            reason = WorkflowMissedRunPolicy.REASON_MISSED,
            kind = ScheduledRetryPolicy.KIND_MISSED,
            autoDisabledOnce = false,
        )
        val nm = context.getSystemService(NotificationManager::class.java)
        assertNotNull(Shadows.shadowOf(nm).getNotification(
            WorkflowMissedRunPolicy.notificationTag(wfOld.id),
            WorkflowMissedRunPolicy.notificationId(wfOld.id),
        ))
        scheduler1.cancelAlarmHook = { id -> if (id == wfOld.id) throw IllegalStateException("alarm cancel failed") }
        val receipt = h.taskEngine.resetAfterDataCleared()
        assertTrue("DB clear must succeed: ${receipt.error}", receipt.cleared)
        assertTrue("alarm failure must keep cleanup pending", receipt.cleanupPending)
        val persisted = SharedPrefsClearCleanupWorkOrderPersistence(context).load()
            ?: error("cleanup work order must be persisted before revocation")
        assertTrue("persisted work order must keep alarm id", wfOld.id in persisted.alarmIds)
        val shadowAlarm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
        assertEquals("old alarm still present before retry", 1, shadowAlarm.scheduledAlarms.size)

        // New scheduler process/instance recovers the persisted work order and retries on startup path.
        val scheduler2 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        assertTrue("new scheduler must load pending cleanup work order", scheduler2.dataClearCleanupPending())
        assertTrue("retry after restart must complete cleanup", scheduler2.retryDataClearCleanup())
        assertFalse(scheduler2.dataClearCleanupPending())
        assertNull("work order must be deleted after completion",
            SharedPrefsClearCleanupWorkOrderPersistence(context).load())
        assertNull("old notification must be revoked",
            Shadows.shadowOf(nm).getNotification(
                WorkflowMissedRunPolicy.notificationTag(wfOld.id),
                WorkflowMissedRunPolicy.notificationId(wfOld.id),
            ))
        assertTrue("old alarm must finally be revoked", shadowAlarm.scheduledAlarms.isEmpty())
        assertTrue("old trigger plan must be gone",
            SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfOld.id] == null)
        assertTrue("old retry credential must be gone",
            SharedPrefsScheduledRetryPersistence(context).snapshot()[wfOld.id] == null)

        // New generation schedule is unaffected.
        val wfNew = workflow("wf_m1405_new", "新代次流程", enabled = true, atMillis = now + 7_200_000L)
        h.db.saveWorkflow(wfNew)
        assertTrue(scheduler2.schedule(wfNew, now = now + 30, dataEpoch = h.taskEngine.currentDataEpoch()))
        assertEquals(1, shadowAlarm.scheduledAlarms.size)
        assertNotNull(SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfNew.id])
    }

    // ------------------------------------------------------------------
    // H14-01/H14-04 residual: cancel persistence failure receipts + orphan/blank markers
    // ------------------------------------------------------------------

    @Test
    fun h1401CancelPersistenceFailureReturnsUnavailableThenRecovers() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val backing = SharedPrefsCancelMarkerJournal(context)
        val failPut = AtomicBoolean(true)
        val failRemove = AtomicBoolean(false)
        val journal = failingJournal(backing, failPut, failRemove)
        val db = AppDatabase(context)
        db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_insert_h1401 BEFORE INSERT ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'task insert failed'); END",
        )
        val h = harness(database = db, cancelMarkerJournal = journal)
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val threadName = "submit-h1401-fail"
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == threadName) {
                paused.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("h1401 pause timeout")
            }
        }
        val submitResult = AtomicReference<McpSubmitResult?>()
        val worker = Thread({
            submitResult.set(
                h.taskEngine.submitMcp(
                    instruction = "取消失败任务",
                    clientName = "client-h1401-fail",
                    queueIfBusy = false,
                    preferredTaskId = "t_h1401_fail",
                )
            )
        }, threadName).apply { isDaemon = true; start() }
        try {
            assertTrue("task must pause before first INSERT", paused.await(3, TimeUnit.SECONDS))
            assertTrue("must truly have no task row before insert", h.db.listTasks().isEmpty())
            assertNull("must truly have no alias", h.db.getMcpTaskInternalId("t_h1401_fail"))
            assertTrue("must truly have no idempotency record", h.db.loadMcpIdempotencyRecords().isEmpty())

            assertFalse(
                "journal + DB protection failure must not report cancel success",
                h.taskEngine.cancelTaskById("t_h1401_fail", "mcp_stop"),
            )
            val status = h.taskEngine.statusFor("t_h1401_fail") ?: error("fail-closed status missing")
            assertEquals("failed", status.status)
            assertEquals("persistence_unavailable", status.errorCode)
            assertEquals("mcp_stop", status.cancelReason)
            assertTrue(status.compensationPending)
            assertFalse(status.terminal)
            val stopBody = mcpPayload(h.mcpServer.stopTaskForTest("t_h1401_fail"))
            assertEquals("false", stopBody["cancel_accepted"]?.jsonPrimitive?.contentOrNull)
            assertEquals("false", stopBody["terminal"]?.jsonPrimitive?.contentOrNull)
            assertEquals("failed", stopBody["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(
                "persistence_unavailable",
                stopBody["result"]?.jsonObject?.get("error_code")?.jsonPrimitive?.contentOrNull,
            )
            assertEquals(
                "mcp_stop",
                stopBody["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
            )
            assertTrue("journal write failed so no marker may be treated as persisted", backing.snapshot().isEmpty())

            // Storage/journal recover: retrying closes CANCELLED placeholder/alias and clears protection.
            db.writableDatabase.execSQL("DROP TRIGGER fail_task_insert_h1401")
            failPut.set(false)
            val recovered = mcpPayload(h.mcpServer.stopTaskForTest("t_h1401_fail"))
            assertEquals("cancelled", recovered["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("true", recovered["terminal"]?.jsonPrimitive?.contentOrNull)
            assertEquals(
                "mcp_stop",
                recovered["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
            )
            // MCP direct task identity equals the external id; placeholder keeps that id.
            val row = db.getTask("t_h1401_fail") ?: error("placeholder row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertFalse(row.errorCode == "interrupted")
            assertNull(
                "fail-closed overlay must clear after recovery",
                h.taskEngine.statusFor("t_h1401_fail")?.errorCode,
            )
            assertTrue(backing.snapshot().isEmpty())
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            runCatching { db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_insert_h1401") }
            release.countDown()
            worker.join(3_000)
            assertFalse("worker must finish", worker.isAlive)
            runCatching { db.close() }
        }
    }

    @Test
    fun h1401TrueOrphanMarkerRebuildsCancelledAcrossRestart() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val backing = SharedPrefsCancelMarkerJournal(context)

        // H19-05: a true orphan marker (durable crash-recovery journal entry with NO task row,
        // alias or idempotency identity) still rebuilds the complete CANCELLED fact on restart.
        // Pre-INSERT cancels with working storage now close the fact immediately, so construct the
        // crash-recovery journal basis directly instead of relying on old early-journal success.
        fun runOrphanBeforeInsertCrash(externalId: String) {
            val db = AppDatabase(context)
            try {
                assertTrue(db.listTasks().isEmpty())
                assertNull(db.getMcpTaskInternalId(externalId))
                assertTrue(db.loadMcpIdempotencyRecords().isEmpty())
                backing.put(DurableCancelMarker(taskId = externalId, source = "mcp_stop", dataEpoch = 0L))
            } finally {
                db.close()
            }
        }

        // Phase A: restart closes the orphan marker into a queryable CANCELLED placeholder/alias
        // and does not let ordinary recovery turn it into FAILED(interrupted).
        runOrphanBeforeInsertCrash("t_h1401_orphan_ok")
        val dbA = AppDatabase(context)
        dbA.saveTask(
            TaskRecord(
                id = "r_unrelated_running",
                source = TaskSource.APP.wire,
                instruction = "普通恢复任务",
                status = TaskStatus.RUNNING,
                createdAt = 1L,
                startedAt = 1L,
            )
        )
        val hA = harness(database = dbA)
        try {
            assertNull("orphan marker must not block startup recovery", hA.taskEngine.startupRecoveryUnavailable())
            val status = hA.taskEngine.statusFor("t_h1401_orphan_ok") ?: error("orphan status missing")
            assertEquals("cancelled", status.status)
            assertEquals("mcp_stop", status.cancelReason)
            assertTrue(status.terminal)
            val row = dbA.getTask("t_h1401_orphan_ok") ?: error("orphan placeholder missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertFalse("orphan marker must not become interrupted FAILED", row.errorCode == "interrupted")
            assertTrue("marker cleaned only after closure", backing.snapshot().isEmpty())
            val unrelated = dbA.getTask("r_unrelated_running") ?: error("unrelated row missing")
            assertEquals("ordinary recovery still runs for unrelated rows", TaskStatus.FAILED, unrelated.status)
            assertEquals("interrupted", unrelated.errorCode)
        } finally {
            dbA.close()
        }

        // Phase B: DB blocked on restart keeps the marker protected/fail-closed; retry closes it.
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        runOrphanBeforeInsertCrash("t_h1401_orphan_blocked")
        val dbB = AppDatabase(context)
        dbB.writableDatabase.execSQL(
            "CREATE TRIGGER fail_comp_h1401_orphan BEFORE INSERT ON task_compensations " +
                "BEGIN SELECT RAISE(ABORT, 'intent blocked'); END",
        )
        dbB.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_h1401_orphan BEFORE INSERT ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'placeholder blocked'); END",
        )
        val hB = harness(database = dbB)
        try {
            assertNull("orphan marker must not block ordinary recovery", hB.taskEngine.startupRecoveryUnavailable())
            val pending = hB.taskEngine.statusFor("t_h1401_orphan_blocked")
                ?: error("orphan protection must remain queryable")
            assertEquals("failed", pending.status)
            assertEquals("persistence_unavailable", pending.errorCode)
            assertEquals("mcp_stop", pending.cancelReason)
            assertTrue(pending.compensationPending)
            assertTrue("marker must not be deleted while closure is blocked", backing.snapshot().isNotEmpty())

            dbB.writableDatabase.execSQL("DROP TRIGGER fail_comp_h1401_orphan")
            dbB.writableDatabase.execSQL("DROP TRIGGER fail_task_h1401_orphan")
            val closed = hB.taskEngine.statusFor("t_h1401_orphan_blocked") ?: error("closed status missing")
            assertEquals("cancelled", closed.status)
            assertEquals("mcp_stop", closed.cancelReason)
            assertTrue(closed.terminal)
            assertTrue("orphan marker cleaned after closure", backing.snapshot().isEmpty())
            val row = dbB.getTask("t_h1401_orphan_blocked")
                ?: error("orphan placeholder missing after retry")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertFalse(row.errorCode == "interrupted")
        } finally {
            runCatching { dbB.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_h1401_orphan") }
            runCatching { dbB.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_h1401_orphan") }
            dbB.close()
        }
    }

    @Test
    fun h1401BlankTaskKeyAndDamagedMarkersStayProtectedAndCleanable() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val now = System.currentTimeMillis()
        val db = AppDatabase(context)
        db.saveTask(
            TaskRecord(
                id = "r_blank_damaged_marker",
                source = TaskSource.MCP.wire,
                instruction = "坏值标记任务",
                status = TaskStatus.RUNNING,
                createdAt = now,
                startedAt = now,
            )
        )
        db.saveMcpTaskAlias("t_blank_damaged_marker", "r_blank_damaged_marker", now)
        val prefs = context.getSharedPreferences(SharedPrefsCancelMarkerJournal.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt("cancel_marker:", 7)
            .putString("cancel_marker:   ", "{broken")
            .putString("cancel_marker:r_blank_damaged_marker", "{broken")
            .commit()
        val rawJournal = SharedPrefsCancelMarkerJournal(context)
        val snapshots = rawJournal.snapshot()
        assertTrue(
            "empty/blank task keys must not be skipped",
            snapshots.count { it.taskId.isBlank() && it.payloadDamaged } == 2,
        )
        val damaged = snapshots.single { it.taskId == "r_blank_damaged_marker" }
        assertTrue(damaged.payloadDamaged)
        assertTrue(damaged.sourceDamaged)

        val h = harness(database = db)
        try {
            assertNull("blank keys must not deadlock startup recovery", h.taskEngine.startupRecoveryUnavailable())
            val row = db.getTask("r_blank_damaged_marker") ?: error("damaged row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("cancelled_before_start", row.cancelReason)
            assertFalse(row.errorCode == "interrupted")
            val afterRecovery = rawJournal.snapshot()
            assertEquals("blank-key markers stay protected until explicit cleanup",
                2, afterRecovery.count { it.taskId.isBlank() })
            val issues = h.taskEngine.cancelJournalRecoveryIssues()
            assertEquals(2, issues.size)
            assertTrue(issues.all { it.contains("空 task key") && it.contains("已保留") })
            assertTrue("blank-key markers cleaned when explicitly acknowledged",
                h.taskEngine.clearUnassociatedCancelMarkers())
            assertTrue(rawJournal.snapshot().isEmpty())
            assertTrue(h.taskEngine.cancelJournalRecoveryIssues().isEmpty())
            val allKeys = context.getSharedPreferences(SharedPrefsCancelMarkerJournal.PREFS_NAME, Context.MODE_PRIVATE)
                .all.keys
            assertTrue(allKeys.none { it.startsWith("cancel_marker:") })
        } finally {
            runCatching { db.close() }
        }
    }

    // ------------------------------------------------------------------
    // H14-03 residual: Compose/UI local state resets on clear generation change
    // ------------------------------------------------------------------

    @Test
    fun h1403UiLocalStateResetsOnClearAndNeverFallsBackToOldGeneration() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += scope
        val snapshots = UiDataSnapshots(h.db, h.taskEngine, scope)
        val wfOld = workflow("wf_ui_state_old", "旧代次编辑器流程")
        h.db.saveWorkflow(wfOld)
        h.db.saveTask(
            TaskRecord(
                id = "task_ui_state_old",
                source = TaskSource.APP.wire,
                instruction = "旧代次历史记录",
                status = TaskStatus.SUCCEEDED,
                createdAt = 1L,
                startedAt = 1L,
                finishedAt = 2L,
                resultSummary = "完成",
            )
        )
        runBlocking { snapshots.refresh().join() }
        val oldEpoch = snapshots.dataEpoch.value
        assertEquals(oldEpoch, snapshots.workflows.value.epoch)
        assertEquals(oldEpoch, snapshots.history.value.epoch)
        val oldHistoryItems = snapshots.history.value.items
        val oldTask = oldHistoryItems.single { it.id == "task_ui_state_old" }

        val editor = WorkflowEditorOverlayState().open(wfOld, oldEpoch)
        assertNotNull("editor visible in its own generation", editor.visibleWorkflow(oldEpoch))
        val automation = AutomationScreenState(oldEpoch).apply {
            selectedWorkflowId = wfOld.id
            showNewSheet = true
            showStatementSheet = true
            statement = "执行旧代次流程"
            generating = true
            genError = "旧代次错误"
            manualWorkflow = wfOld
            manualWorkflowEpoch = oldEpoch
            manualSourceNote = "旧代次来源"
            manualDefaultMode = "until"
            showLockSheet = true
            pendingLockEnableFor = wfOld.id
            pendingLockEnableEpoch = oldEpoch
            triggerEditingFor = wfOld.id
            confirmDeleteFor = wfOld.id
        }
        val history = HistoryScreenState(oldEpoch).apply {
            filterIndex = 2
            selectedId = oldTask.id
            manualWorkflow = wfOld
            manualWorkflowEpoch = oldEpoch
            manualSourceNote = "旧代次记录来源"
        }

        // Same-generation calls preserve the current edit/detail state (no normal-operation flicker).
        assertFalse(automation.resetForEpoch(oldEpoch))
        assertTrue(automation.showStatementSheet)
        assertEquals("执行旧代次流程", automation.statement)
        assertEquals(wfOld, automation.visibleManualWorkflow(oldEpoch))
        assertFalse(history.resetForEpoch(oldEpoch))
        assertEquals(oldTask.id, history.selectedItem(oldHistoryItems, oldEpoch)?.id)
        assertNotNull(editor.resetForEpoch(oldEpoch).visibleWorkflow(oldEpoch))

        // Clear advances generation immediately; old content is hidden even before any reset call.
        assertTrue(h.taskEngine.resetAfterDataCleared().cleared)
        val newEpoch = h.taskEngine.currentDataEpoch()
        assertTrue(newEpoch > oldEpoch)
        assertEquals(newEpoch, snapshots.dataEpoch.value)
        assertEquals(newEpoch, snapshots.workflows.value.epoch)
        assertTrue(snapshots.workflows.value.workflows.isEmpty())
        assertEquals(newEpoch, snapshots.history.value.epoch)
        assertTrue(snapshots.history.value.items.isEmpty())
        assertNull("old editor must not be visible in the new generation", editor.visibleWorkflow(newEpoch))
        assertNull(editor.resetForEpoch(newEpoch).workflow)

        // New-generation first read fails: unavailable error, never old content.
        h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_state_offline")
        h.db.writableDatabase.execSQL("ALTER TABLE tasks RENAME TO tasks_state_offline")
        try {
            runBlocking { snapshots.refresh().join() }
            val failure = snapshots.readFailure.value ?: error("new-generation failure must be exposed")
            assertEquals(newEpoch, failure.epoch)
            assertEquals(UiListAvailability.UNAVAILABLE,
                workflowListAvailability(snapshots.workflows.value, failure))
            assertEquals(UiListAvailability.UNAVAILABLE,
                historyListAvailability(snapshots.history.value, failure))
            assertTrue(snapshots.workflows.value.workflows.isEmpty())
            assertTrue(snapshots.history.value.items.isEmpty())
            assertTrue("automation state resets on new epoch", automation.resetForEpoch(newEpoch))
            assertNull(automation.selectedWorkflowId)
            assertFalse(automation.showNewSheet)
            assertFalse(automation.showStatementSheet)
            assertEquals("", automation.statement)
            assertFalse(automation.generating)
            assertNull(automation.genError)
            assertNull(automation.manualWorkflow)
            assertNull(automation.visibleManualWorkflow(newEpoch))
            assertNull(automation.selectedWorkflow(listOf(wfOld), newEpoch))
            assertFalse(automation.showLockSheet)
            assertNull(automation.pendingLockEnableFor)
            assertNull(automation.triggerEditingFor)
            assertNull(automation.confirmDeleteFor)
            assertTrue("history state resets on new epoch", history.resetForEpoch(newEpoch))
            assertEquals(0, history.filterIndex)
            assertNull(history.selectedId)
            assertNull(history.manualWorkflow)
            assertEquals("", history.manualSourceNote)
            assertNull(history.visibleManualWorkflow(newEpoch))
            assertNull(history.selectedItem(oldHistoryItems, newEpoch))
        } finally {
            h.db.writableDatabase.execSQL("ALTER TABLE workflows_state_offline RENAME TO workflows")
            h.db.writableDatabase.execSQL("ALTER TABLE tasks_state_offline RENAME TO tasks")
        }

        // Recovery shows new-generation data; same-generation state keeps working normally.
        val wfNew = workflow("wf_ui_state_new", "新代次编辑器流程")
        h.db.saveWorkflow(wfNew)
        h.db.saveTask(
            TaskRecord(
                id = "task_ui_state_new",
                source = TaskSource.APP.wire,
                instruction = "新代次历史记录",
                status = TaskStatus.SUCCEEDED,
                createdAt = 5L,
                startedAt = 5L,
                finishedAt = 6L,
                resultSummary = "完成",
            )
        )
        runBlocking { snapshots.retry().join() }
        assertNull(snapshots.readFailure.value)
        assertEquals(listOf(wfNew.id), snapshots.workflows.value.workflows.map { it.id })
        assertEquals(newEpoch, snapshots.dataEpoch.value)
        val freshAutomation = AutomationScreenState(newEpoch).apply {
            selectedWorkflowId = wfNew.id
            showStatementSheet = true
            statement = "执行新代次流程"
        }
        assertFalse(freshAutomation.resetForEpoch(newEpoch))
        assertTrue(freshAutomation.showStatementSheet)
        assertEquals("执行新代次流程", freshAutomation.statement)
        assertEquals(wfNew, freshAutomation.selectedWorkflow(listOf(wfNew), newEpoch))
        val freshHistory = HistoryScreenState(newEpoch).apply {
            selectedId = "task_ui_state_new"
            filterIndex = 1
        }
        assertFalse(freshHistory.resetForEpoch(newEpoch))
        assertEquals(1, freshHistory.filterIndex)
        assertEquals(
            "task_ui_state_new",
            freshHistory.selectedItem(snapshots.history.value.items, newEpoch)?.id,
        )
        assertNotNull(
            WorkflowEditorOverlayState().open(wfNew, newEpoch).visibleWorkflow(newEpoch),
        )
    }

    // ------------------------------------------------------------------
    // M14-03/04/05 residual: corrupt work orders + empty workflowId keys
    // ------------------------------------------------------------------

    @Test
    fun m1403CorruptCleanupWorkOrderSelfHealsAcrossRestart() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val scheduler1 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearCleanupListener { scheduler1.resetAfterDataCleared() }
        val now = System.currentTimeMillis()
        val wfOld = workflow("wf_m1403_corrupt_old", "损坏工单旧流程", enabled = true, atMillis = now + 3_600_000L)
        val wfSalvaged = workflow("wf_m1403_corrupt_salvaged", "仅工单可撤销流程", enabled = true, atMillis = now + 3_600_000L)
        h.db.saveWorkflow(wfOld)
        h.db.saveWorkflow(wfSalvaged)
        assertTrue(scheduler1.schedule(wfOld, now = now))
        assertTrue(scheduler1.schedule(wfSalvaged, now = now))
        scheduler1.postNotExecuted(
            workflow = wfOld,
            scheduledAt = now + 3_600_000L,
            triggerToken = "tok_m1403_corrupt",
            reason = WorkflowMissedRunPolicy.REASON_MISSED,
            kind = ScheduledRetryPolicy.KIND_MISSED,
            autoDisabledOnce = false,
        )
        // Remove the trigger key so only the work order salvage carries this alarm/notification id.
        context.getSharedPreferences(SharedPrefsScheduledTriggerPersistence.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove("scheduled_instance:${wfSalvaged.id}")
            .putInt("scheduled_instance:", 5)
            .commit()
        context.getSharedPreferences(SharedPrefsScheduledRetryPersistence.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("retry_credential:", "{broken")
            .commit()
        val rawCorrupt = "{\"version\":999,\"needTriggerSnapshot\":false,\"needRetrySnapshot\":false," +
            "\"triggerIds\":[],\"retryIds\":[],\"notificationIds\":[\"${wfSalvaged.id}\"]," +
            "\"alarmIds\":[\"${wfSalvaged.id}\"]}"
        val cleanupPrefs = context.getSharedPreferences(
            SharedPrefsClearCleanupWorkOrderPersistence.PREFS_NAME, Context.MODE_PRIVATE,
        )
        cleanupPrefs.edit().putString("pending_clear_cleanup", rawCorrupt).commit()

        val scheduler2 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        val cancelledAlarms = CopyOnWriteArrayList<String>()
        val cancelledNotifications = CopyOnWriteArrayList<String>()
        scheduler2.cancelAlarmHook = { id -> cancelledAlarms += id }
        scheduler2.cancelNotificationHook = { id -> cancelledNotifications += id }
        assertTrue("corrupt work order must become a recoverable pending cleanup",
            scheduler2.dataClearCleanupPending())
        assertTrue(
            "corrupt work order notice must be queryable: ${scheduler2.dataClearCleanupError()}",
            scheduler2.dataClearCleanupError().orEmpty().contains("清理工单"),
        )
        assertEquals("corrupt record must be quarantined", rawCorrupt,
            cleanupPrefs.getString(SharedPrefsClearCleanupWorkOrderPersistence.QUARANTINE_KEY, null))
        // M16-04: the quarantine commit MUST also persist a recoverable rebuilt work order.
        val rebuiltPersisted = cleanupPrefs.getString("pending_clear_cleanup", null)
        assertNotNull("quarantine commit must persist rebuilt recoverable work order", rebuiltPersisted)
        val rebuiltOrder = SharedPrefsClearCleanupWorkOrderPersistence(context).load()
            ?: error("rebuilt work order must be loadable immediately")
        assertTrue(rebuiltOrder.needTriggerSnapshot)
        assertTrue(rebuiltOrder.needRetrySnapshot)
        assertTrue(wfSalvaged.id in rebuiltOrder.alarmIds)
        assertTrue(wfSalvaged.id in rebuiltOrder.notificationIds)
        assertTrue("retry must complete self-healed cleanup", scheduler2.retryDataClearCleanup())
        assertFalse(scheduler2.dataClearCleanupPending())
        assertNull(scheduler2.dataClearCleanupError())
        listOf(wfOld.id, wfSalvaged.id, "").forEach { id ->
            assertTrue("salvaged/normal/empty alarm id must be revoked: $id", id in cancelledAlarms)
            assertTrue("salvaged/normal/empty notification id must be revoked: $id", id in cancelledNotifications)
        }
        assertTrue(
            "all trigger keys including empty workflowId must be removed",
            context.getSharedPreferences(SharedPrefsScheduledTriggerPersistence.PREFS_NAME, Context.MODE_PRIVATE)
                .all.keys.none { it.startsWith("scheduled_instance:") },
        )
        assertTrue(
            "all retry keys including empty workflowId must be removed",
            context.getSharedPreferences(SharedPrefsScheduledRetryPersistence.PREFS_NAME, Context.MODE_PRIVATE)
                .all.keys.none { it.startsWith("retry_credential:") },
        )
        val shadowAlarm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
        assertTrue("all old alarms must be revoked", shadowAlarm.scheduledAlarms.isEmpty())
        val nm = context.getSystemService(NotificationManager::class.java)
        assertNull(
            "old notification must be revoked",
            Shadows.shadowOf(nm).getNotification(
                WorkflowMissedRunPolicy.notificationTag(wfOld.id),
                WorkflowMissedRunPolicy.notificationId(wfOld.id),
            ),
        )
        assertNull(
            "work order removed after complete cleanup",
            SharedPrefsClearCleanupWorkOrderPersistence(context).load(),
        )

        // New generation schedules normally after self-healing cleanup.
        val wfNew = workflow("wf_m1403_corrupt_new", "新代次流程", enabled = true, atMillis = now + 7_200_000L)
        h.db.saveWorkflow(wfNew)
        assertTrue(scheduler2.schedule(wfNew, now = now + 30, dataEpoch = h.taskEngine.currentDataEpoch()))
        assertEquals(1, shadowAlarm.scheduledAlarms.size)
        assertEquals(listOf(wfNew.id),
            SharedPrefsScheduledTriggerPersistence(context).snapshotIds().toList())
    }

    @Test
    fun m1403GarbageCleanupWorkOrderSelfHealsWithoutBlockingSchedule() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val scheduler1 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearCleanupListener { scheduler1.resetAfterDataCleared() }
        val now = System.currentTimeMillis()
        val wfOld = workflow("wf_m1403_garbage_old", "垃圾工单旧流程", enabled = true, atMillis = now + 3_600_000L)
        h.db.saveWorkflow(wfOld)
        assertTrue(scheduler1.schedule(wfOld, now = now))
        scheduler1.postNotExecuted(
            workflow = wfOld,
            scheduledAt = now + 3_600_000L,
            triggerToken = "tok_m1403_garbage",
            reason = WorkflowMissedRunPolicy.REASON_MISSED,
            kind = ScheduledRetryPolicy.KIND_MISSED,
            autoDisabledOnce = false,
        )
        val cleanupPrefs = context.getSharedPreferences(
            SharedPrefsClearCleanupWorkOrderPersistence.PREFS_NAME, Context.MODE_PRIVATE,
        )
        cleanupPrefs.edit().putString("pending_clear_cleanup", "{broken").commit()

        // Restart: the corrupted record must not permanently block new-generation scheduling.
        val scheduler2 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        assertTrue(scheduler2.dataClearCleanupPending())
        val wfNew = workflow("wf_m1403_garbage_new", "垃圾工单新流程", enabled = true, atMillis = now + 7_200_000L)
        h.db.saveWorkflow(wfNew)
        assertTrue(
            "schedule must self-heal corrupt cleanup instead of failing closed forever",
            scheduler2.schedule(wfNew, now = now + 30),
        )
        assertFalse(scheduler2.dataClearCleanupPending())
        assertNull(scheduler2.dataClearCleanupError())
        assertNull(
            "old notification cleaned during self-heal",
            Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(
                WorkflowMissedRunPolicy.notificationTag(wfOld.id),
                WorkflowMissedRunPolicy.notificationId(wfOld.id),
            ),
        )
        assertEquals(
            setOf(wfNew.id),
            SharedPrefsScheduledTriggerPersistence(context).snapshotIds(),
        )
        assertEquals(
            emptySet<String>(),
            SharedPrefsScheduledRetryPersistence(context).snapshotIds(),
        )
        val shadowAlarm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
        assertEquals("only new-generation alarm remains", 1, shadowAlarm.scheduledAlarms.size)
        assertEquals("{broken", cleanupPrefs.getString(
            SharedPrefsClearCleanupWorkOrderPersistence.QUARANTINE_KEY, null,
        ))
    }

    @Test
    fun m1403EmptyWorkflowIdKeysCleanedWithNormalKeys() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }
        val now = System.currentTimeMillis()
        val wfOld = workflow("wf_m1403_empty_old", "空 key 旧流程", enabled = true, atMillis = now + 3_600_000L)
        h.db.saveWorkflow(wfOld)
        assertTrue(scheduler.schedule(wfOld, now = now))
        scheduler.postNotExecuted(
            workflow = wfOld,
            scheduledAt = now + 3_600_000L,
            triggerToken = "tok_m1403_empty",
            reason = WorkflowMissedRunPolicy.REASON_MISSED,
            kind = ScheduledRetryPolicy.KIND_MISSED,
            autoDisabledOnce = false,
        )
        val triggerPrefs = context.getSharedPreferences(SharedPrefsScheduledTriggerPersistence.PREFS_NAME, Context.MODE_PRIVATE)
        val retryPrefs = context.getSharedPreferences(SharedPrefsScheduledRetryPersistence.PREFS_NAME, Context.MODE_PRIVATE)
        triggerPrefs.edit().putInt("scheduled_instance:", 9).commit()
        retryPrefs.edit().putString("retry_credential:", "{bad").commit()
        assertTrue("empty workflowId key enumerated for trigger cleanup",
            "" in SharedPrefsScheduledTriggerPersistence(context).snapshotIds())
        assertTrue("empty workflowId key enumerated for retry cleanup",
            "" in SharedPrefsScheduledRetryPersistence(context).snapshotIds())
        val cancelledAlarms = CopyOnWriteArrayList<String>()
        val cancelledNotifications = CopyOnWriteArrayList<String>()
        scheduler.cancelAlarmHook = { id -> cancelledAlarms += id }
        scheduler.cancelNotificationHook = { id -> cancelledNotifications += id }

        val receipt = h.taskEngine.resetAfterDataCleared()
        assertTrue("clear succeeds: ${receipt.error}", receipt.cleared)
        assertFalse("cleanup must complete", receipt.cleanupPending)
        assertTrue("empty id must be revoked as alarm too", "" in cancelledAlarms)
        assertTrue("empty id must be revoked as notification too", "" in cancelledNotifications)
        assertTrue("normal id must still be cleaned", wfOld.id in cancelledAlarms)
        assertTrue(triggerPrefs.all.keys.none { it.startsWith("scheduled_instance:") })
        assertTrue(retryPrefs.all.keys.none { it.startsWith("retry_credential:") })
        val shadowAlarm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
        assertTrue(shadowAlarm.scheduledAlarms.isEmpty())
        assertNull(
            Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(
                WorkflowMissedRunPolicy.notificationTag(wfOld.id),
                WorkflowMissedRunPolicy.notificationId(wfOld.id),
            ),
        )

        // New-generation plan stays intact after cleanup.
        val wfNew = workflow("wf_m1403_empty_new", "新计划流程", enabled = true, atMillis = now + 7_200_000L)
        h.db.saveWorkflow(wfNew)
        assertTrue(scheduler.schedule(wfNew, now = now + 30, dataEpoch = h.taskEngine.currentDataEpoch()))
        assertEquals(setOf(wfNew.id), SharedPrefsScheduledTriggerPersistence(context).snapshotIds())
        assertEquals(1, shadowAlarm.scheduledAlarms.size)
    }

    // ------------------------------------------------------------------
    // M14-07: save DB and schedule results are reported separately
    // ------------------------------------------------------------------

    @Test
    fun m1407SchedulerCleanupFailureDoesNotSaveEnabledWorkflowAsUnreported() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        h.taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }
        val now = System.currentTimeMillis()
        val wfOld = workflow("wf_m1407_old", "旧清理失败流程", enabled = true, atMillis = now + 3_600_000L)
        h.db.saveWorkflow(wfOld)
        assertTrue(scheduler.schedule(wfOld, now = now))
        scheduler.cancelAlarmHook = { id -> if (id == wfOld.id) throw IllegalStateException("alarm fail") }
        val receipt = h.taskEngine.resetAfterDataCleared()
        assertTrue("clear DB succeeds: ${receipt.error}", receipt.cleared)
        assertTrue(receipt.cleanupPending)
        val newEpoch = h.taskEngine.currentDataEpoch()

        val wfNew = workflow("wf_m1407_new", "新启用流程", enabled = true, atMillis = now + 7_200_000L)
        val outcome = WorkflowUiActions.saveWorkflow(
            barrier = h.taskEngine,
            db = h.db,
            scheduler = scheduler,
            workflow = wfNew,
            epoch = newEpoch,
            schedule = true,
        )
        assertFalse("enabled schedule save must be rejected while cleanup fails", outcome.saved)
        assertFalse(outcome.scheduled == true)
        assertTrue("error must explain scheduler cleanup", outcome.error.orEmpty().contains("定时清理尚未完成"))
        assertNull("DB must not hide enabled=true behind 'not saved' message", h.db.getWorkflow(wfNew.id))

        // Split result for non-enabled save while cleanup still pending: DB saved, schedule pending.
        val wfDraft = workflow("wf_m1407_draft", "草稿保存", enabled = false, atMillis = now + 3_600_000L)
        val draftOutcome = WorkflowUiActions.saveWorkflow(
            barrier = h.taskEngine,
            db = h.db,
            scheduler = scheduler,
            workflow = wfDraft,
            epoch = newEpoch,
            schedule = true,
        )
        assertTrue("draft row must be saved", draftOutcome.saved)
        assertFalse("old plan cleanup still failing", draftOutcome.scheduled == true)
        assertTrue("schedulePending must be explicit", draftOutcome.schedulePending)
        assertTrue(draftOutcome.error.orEmpty().contains("旧定时计划清理尚未完成"))
        assertNotNull(h.db.getWorkflow(wfDraft.id))

        scheduler.cancelAlarmHook = null
        val retryOutcome = WorkflowUiActions.saveWorkflow(
            barrier = h.taskEngine,
            db = h.db,
            scheduler = scheduler,
            workflow = wfNew,
            epoch = newEpoch,
            schedule = true,
        )
        assertTrue("retry after cleanup succeeds: ${retryOutcome.error}", retryOutcome.saved)
        assertTrue(retryOutcome.scheduled == true)
        assertFalse(retryOutcome.schedulePending)
        assertTrue(h.db.getWorkflow(wfNew.id)?.enabled == true)
        assertNotNull(SharedPrefsScheduledTriggerPersistence(context).snapshot()[wfNew.id])
    }

    // ------------------------------------------------------------------
    // 第十七轮只读复审修复（H16-01..M16-07）
    // ------------------------------------------------------------------

    @Test
    fun h1601QueueCancelUsesFrozenStartingTicketAcrossCompleteStart() {
        fun runCase(useOmittedId: Boolean, suffix: String) {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            val triggerName = "fail_task_insert_h1601_$suffix"
            try {
                assertTrue(h.gate.tryAcquire("blocker-h1601"))
                val taskId = "t_h1601_$suffix"
                val queued = h.taskEngine.submitMcp(
                    instruction = "排队取消任务",
                    clientName = "client-h1601",
                    queueIfBusy = true,
                    preferredTaskId = taskId,
                )
                assertTrue("must queue: $queued", queued is McpSubmitResult.Queued)
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER $triggerName BEFORE INSERT ON tasks " +
                        "BEGIN SELECT RAISE(ABORT, 'admission blocked'); END",
                )
                val completePaused = CountDownLatch(1)
                val releaseComplete = CountDownLatch(1)
                val drainDone = CountDownLatch(1)
                val drainThreadName = "drain-h1601-$suffix"
                h.taskEngine.beforeCompleteStartHook = {
                    if (Thread.currentThread().name == drainThreadName) {
                        completePaused.countDown()
                        if (!releaseComplete.await(5, TimeUnit.SECONDS)) error("completeStart hook timeout")
                    }
                }
                h.taskEngine.afterDrainFinishedHook = {
                    if (Thread.currentThread().name == drainThreadName) drainDone.countDown()
                }
                h.gate.onReleased = null
                h.gate.release("blocker-h1601")
                val drainThread = Thread({
                    h.taskEngine.requestMcpQueueDrain()
                }, drainThreadName).apply { isDaemon = true; start() }
                val cancelPaused = CountDownLatch(1)
                val releaseCancel = CountDownLatch(1)
                val cancelDone = CountDownLatch(1)
                val cancelThreadName = "cancel-h1601-$suffix"
                val cancelResult = AtomicReference<Boolean?>()
                var cancelThread: Thread? = null
                try {
                    assertTrue("drain must reach before completeStart", completePaused.await(3, TimeUnit.SECONDS))
                    // Admission failed and its pending ticket was removed; the STARTING physical
                    // ticket is still present. Restore task inserts so the taskless cancel
                    // placeholder can persist.
                    h.db.writableDatabase.execSQL("DROP TRIGGER $triggerName")
                    h.taskEngine.afterQueueCancelHook = {
                        if (Thread.currentThread().name == cancelThreadName) {
                            cancelPaused.countDown()
                            if (!releaseCancel.await(5, TimeUnit.SECONDS)) error("cancel hook timeout")
                        }
                    }
                    cancelThread = Thread({
                        cancelResult.set(
                            if (useOmittedId) h.taskEngine.cancelTaskById(null, "mcp_stop")
                            else h.taskEngine.cancelTaskById(taskId, "mcp_stop"),
                        )
                        cancelDone.countDown()
                    }, cancelThreadName).apply { isDaemon = true; start() }
                    assertTrue("cancel must pause after atomic queue cancel", cancelPaused.await(3, TimeUnit.SECONDS))
                    // Let drainer run completeStart() and clear the physical STARTING ticket while
                    // the cancellation thread is paused before persistence.
                    releaseComplete.countDown()
                    assertTrue("drain must finish after completeStart", drainDone.await(3, TimeUnit.SECONDS))
                    assertNull("frozen Starting cancel has not persisted yet", h.db.getTask(taskId))
                    releaseCancel.countDown()
                    assertTrue("cancel must finish", cancelDone.await(3, TimeUnit.SECONDS))
                    assertEquals(true, cancelResult.get())
                    val row = h.db.getTask(taskId) ?: error("cancelled placeholder missing")
                    assertEquals(TaskStatus.CANCELLED, row.status)
                    assertEquals("mcp_stop", row.cancelReason)
                    val status = h.taskEngine.statusFor(taskId) ?: error("status missing")
                    assertEquals("cancelled", status.status)
                    assertEquals("mcp_stop", status.cancelReason)
                    assertTrue(status.terminal)
                    assertFalse(status.compensationPending)
                    assertFalse(h.taskEngine.isBusy)
                } finally {
                    releaseCancel.countDown()
                    cancelThread?.join(2_000)
                    releaseComplete.countDown()
                    h.taskEngine.beforeCompleteStartHook = null
                    h.taskEngine.afterQueueCancelHook = null
                    h.taskEngine.afterDrainFinishedHook = null
                    h.taskEngine.afterQueueTakeHook = null
                    drainThread.join(2_000)
                    runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $triggerName") }
                }
            } finally {
                runCatching { h.db.close() }
            }
            val h2 = harness(database = AppDatabase(context))
            try {
                val restarted = h2.taskEngine.statusFor("t_h1601_$suffix") ?: error("restart status missing")
                assertEquals("cancelled", restarted.status)
                assertEquals("mcp_stop", restarted.cancelReason)
                assertTrue(restarted.terminal)
            } finally {
                runCatching { h2.db.close() }
            }
        }
        runCase(useOmittedId = false, suffix = "explicit")
        runCase(useOmittedId = true, suffix = "omitted")
    }

    @Test
    fun h1602CancelPersistingIsNonTerminalAndFailureNeverPollutesIdempotencyCache() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val backing = SharedPrefsCancelMarkerJournal(context)
        val failPut = AtomicBoolean(true)
        val journal = failingJournal(backing, failPut, AtomicBoolean(false))
        val db = AppDatabase(context)
        val key = "K_h1602"
        val externalId = "t_h1602"
        val now = System.currentTimeMillis()
        db.saveMcpIdempotencyRecord(
            McpIdempotencyRecord(
                key = key,
                taskId = externalId,
                createdAt = now,
                expiresAt = now + 24 * 3600_000L,
            )
        )
        db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_insert_h1602 BEFORE INSERT ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'task insert failed'); END",
        )
        val h = harness(database = db, cancelMarkerJournal = journal)
        val submitPaused = CountDownLatch(1)
        val releaseSubmit = CountDownLatch(1)
        val submitThreadName = "submit-h1602"
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == submitThreadName) {
                submitPaused.countDown()
                if (!releaseSubmit.await(5, TimeUnit.SECONDS)) error("submit pause timeout")
            }
        }
        val submitThread = Thread({
            h.taskEngine.submitMcp(
                instruction = "取消持久化中任务",
                clientName = "client-h1602",
                queueIfBusy = false,
                preferredTaskId = externalId,
            )
        }, submitThreadName).apply { isDaemon = true; start() }
        val releaseCancel = CountDownLatch(1)
        var cancelThread: Thread? = null
        try {
            assertTrue("submit must pause before first INSERT", submitPaused.await(3, TimeUnit.SECONDS))
            val cancelPaused = CountDownLatch(1)
            val cancelThreadName = "cancel-h1602"
            h.taskEngine.crashAtPointHook = { point ->
                if (point == "after_pending_cancel_mark" && Thread.currentThread().name == cancelThreadName) {
                    cancelPaused.countDown()
                    if (!releaseCancel.await(5, TimeUnit.SECONDS)) error("cancel pause timeout")
                }
            }
            val cancelReceipt = AtomicReference<TaskCancelReceipt?>()
            cancelThread = Thread({
                cancelReceipt.set(h.taskEngine.cancelTaskByIdWithReceipt(externalId, "mcp_stop"))
            }, cancelThreadName).apply { isDaemon = true; start() }
            assertTrue("cancel must pause before persistence", cancelPaused.await(3, TimeUnit.SECONDS))

            // 1) In-progress query must be non-terminal and never cached as terminal.
            val inProgress = h.taskEngine.statusFor(externalId) ?: error("in-progress status missing")
            assertFalse("in-progress cancel must not be terminal", inProgress.terminal)
            assertTrue("in-progress cancel must not be CANCELLED", inProgress.status != "cancelled")
            assertEquals("mcp_stop", inProgress.cancelReason)
            val mcpInProgress = mcpPayload(h.mcpServer.getTaskForTest(externalId, 0))
            assertTrue(
                "MCP get_task during persistence must not be cancelled: $mcpInProgress",
                mcpInProgress["status"]?.jsonPrimitive?.contentOrNull != "cancelled",
            )
            val reuseInProgress = mcpPayload(
                h.mcpServer.runTaskForTest(
                    buildJsonObject {
                        put("instruction", "同键复用进行中")
                        put("idempotency_key", key)
                        put("on_busy", "reject")
                    },
                    "client-h1602-reuse-inprogress",
                )
            )
            assertEquals(externalId, reuseInProgress["task_id"]?.jsonPrimitive?.contentOrNull)
            assertTrue(
                "in-progress reuse must not report cancelled: $reuseInProgress",
                reuseInProgress["status"]?.jsonPrimitive?.contentOrNull != "cancelled",
            )
            val cachedDuring = db.loadMcpIdempotencyRecords().single { it.key == key }
            assertNull("in-progress cancellation must not cache terminal", cachedDuring.terminalStatus)
            assertNull(cachedDuring.terminalJson)

            // 2) Resume with DB+journal failing: fail-closed non-terminal, no terminal cache.
            releaseCancel.countDown()
            cancelThread.join(5_000)
            val receipt = cancelReceipt.get() ?: error("cancel receipt missing")
            assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, receipt.status)
            assertFalse(receipt.accepted)
            assertTrue(receipt.retryable)
            assertEquals("persistence_unavailable", receipt.errorCode)
            assertEquals("mcp_stop", receipt.cancelReason)
            val failedStatus = h.taskEngine.statusFor(externalId) ?: error("failed status missing")
            assertEquals("failed", failedStatus.status)
            assertEquals("persistence_unavailable", failedStatus.errorCode)
            assertTrue(failedStatus.compensationPending)
            assertFalse(failedStatus.terminal)
            assertEquals("mcp_stop", failedStatus.cancelReason)
            val stopBody = mcpPayload(h.mcpServer.stopTaskForTest(externalId))
            assertEquals("false", stopBody["cancel_accepted"]?.jsonPrimitive?.contentOrNull)
            assertEquals("false", stopBody["terminal"]?.jsonPrimitive?.contentOrNull)
            assertEquals(
                "persistence_unavailable",
                stopBody["result"]?.jsonObject?.get("error_code")?.jsonPrimitive?.contentOrNull,
            )
            assertEquals(
                "mcp_stop",
                stopBody["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
            )
            val reuseFailed = mcpPayload(
                h.mcpServer.runTaskForTest(
                    buildJsonObject {
                        put("instruction", "同键复用失败态")
                        put("idempotency_key", key)
                        put("on_busy", "reject")
                    },
                    "client-h1602-reuse-failed",
                )
            )
            assertEquals("failed", reuseFailed["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(
                "persistence_unavailable",
                reuseFailed["result"]?.jsonObject?.get("error_code")?.jsonPrimitive?.contentOrNull,
            )
            val cachedAfterFail = db.loadMcpIdempotencyRecords().single { it.key == key }
            assertNull("fail-closed state must not pollute terminal cache", cachedAfterFail.terminalStatus)
            assertNull(cachedAfterFail.terminalJson)

            // 3) Storage/journal recover: retry closes CANCELLED and caches the real terminal.
            db.writableDatabase.execSQL("DROP TRIGGER fail_task_insert_h1602")
            failPut.set(false)
            val recovered = h.taskEngine.statusFor(externalId) ?: error("recovered status missing")
            assertEquals("cancelled", recovered.status)
            assertEquals("mcp_stop", recovered.cancelReason)
            assertTrue(recovered.terminal)
            val reused = mcpPayload(
                h.mcpServer.runTaskForTest(
                    buildJsonObject {
                        put("instruction", "同键复用收回")
                        put("idempotency_key", key)
                        put("on_busy", "reject")
                    },
                    "client-h1602-reuse-recovered",
                )
            )
            assertEquals("cancelled", reused["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(externalId, reused["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals(
                "mcp_stop",
                reused["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
            )
            val row = db.getTask(externalId) ?: error("cancelled placeholder missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertTrue("journal protection cleaned after closure", backing.snapshot().isEmpty())
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            h.taskEngine.crashAtPointHook = null
            releaseCancel.countDown()
            runCatching { db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_insert_h1602") }
            releaseSubmit.countDown()
            cancelThread?.join(2_000)
            submitThread.join(3_000)
            runCatching { db.close() }
        }
    }

    @Test
    fun h1603CancelJournalIsBoundToPersistedDataEpochAcrossRestart() {
        // Scenario A: clear succeeds, journal clear fails -> stale marker must not resurrect.
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val backing = SharedPrefsCancelMarkerJournal(context)
        backing.put(DurableCancelMarker(taskId = "t_h1603_old", source = "mcp_stop", dataEpoch = 0L))
        val db1 = AppDatabase(context)
        val failRemove = AtomicBoolean(true)
        val journal1 = failingJournal(backing, AtomicBoolean(false), failRemove)
        val h1 = harness(database = db1, cancelMarkerJournal = journal1)
        try {
            assertTrue(h1.taskEngine.resetAfterDataCleared().cleared)
            assertEquals(1L, h1.taskEngine.currentDataEpoch())
            assertTrue(
                "old marker remains after failed journal clear",
                backing.snapshot().any { it.taskId == "t_h1603_old" },
            )
        } finally {
            runCatching { db1.close() }
        }
        backing.put(DurableCancelMarker(taskId = "t_h1603_current", source = "mcp_stop", dataEpoch = 1L))
        val db2 = AppDatabase(context)
        val h2 = harness(database = db2)
        try {
            assertNull("ordinary recovery must stay available", h2.taskEngine.startupRecoveryUnavailable())
            assertNull("stale cleared-generation marker must not resurrect task", db2.getTask("t_h1603_old"))
            assertNull("stale marker must not create alias", db2.getMcpTaskInternalId("t_h1603_old"))
            assertNull("stale old task must not be queryable", h2.taskEngine.statusFor("t_h1603_old"))
            assertTrue(
                "stale marker is cleaned by generation comparison",
                backing.snapshot().none { it.taskId == "t_h1603_old" },
            )
            val currentRow = db2.getTask("t_h1603_current")
                ?: error("current-generation orphan marker must rebuild")
            assertEquals(TaskStatus.CANCELLED, currentRow.status)
            assertEquals("mcp_stop", currentRow.cancelReason)
            assertTrue(backing.snapshot().isEmpty())
        } finally {
            runCatching { db2.close() }
        }

        // Scenario B: old clear retry must only delete old-generation markers, keeping new ones.
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val backingB = SharedPrefsCancelMarkerJournal(context)
        val dbB = AppDatabase(context)
        val failRemoveB = AtomicBoolean(true)
        val journalB = failingJournal(backingB, AtomicBoolean(false), failRemoveB)
        val hB = harness(database = dbB, cancelMarkerJournal = journalB)
        var dbBClosed = false
        try {
            backingB.put(DurableCancelMarker(taskId = "t_h1603_old_b", source = "mcp_stop", dataEpoch = 0L))
            val clearReceipt = hB.taskEngine.resetAfterDataCleared()
            assertTrue(clearReceipt.cleared)
            assertTrue("journal clear failure must be pending", clearReceipt.cleanupPending)
            val newEpoch = hB.taskEngine.currentDataEpoch()
            assertEquals(1L, newEpoch)
            assertTrue(backingB.snapshot().any { it.taskId == "t_h1603_old_b" })
            // M17-01/M19-05: old clear cleanup failed; a new-generation crash-recovery marker is
            // independently durable (current generation, NOT a pending removal). Retrying old
            // cleanup must remove only old-generation markers and preserve the new marker.
            backingB.put(
                DurableCancelMarker(
                    taskId = "t_h1603_new_b",
                    source = "mcp_stop",
                    dataEpoch = newEpoch,
                )
            )
            val snapshotNow = backingB.snapshot()
            assertTrue(
                "old and new markers must coexist before retry",
                snapshotNow.any { it.taskId == "t_h1603_old_b" && it.dataEpoch == 0L } &&
                    snapshotNow.any { it.taskId == "t_h1603_new_b" && it.dataEpoch == newEpoch },
            )
            assertNotNull(
                "old clear cleanup must still be pending before failRemove is cleared",
                hB.taskEngine.cancelJournalCleanupUnavailable(),
            )
            failRemoveB.set(false)
            assertTrue("old clear retry must succeed", hB.taskEngine.retryCancelJournalCleanup())
            val afterRetry = backingB.snapshot()
            assertTrue(
                "old cleared-generation marker removed",
                afterRetry.none { it.taskId == "t_h1603_old_b" },
            )
            assertTrue(
                "new generation marker must be preserved",
                afterRetry.any { it.taskId == "t_h1603_new_b" && it.dataEpoch == newEpoch },
            )
            dbB.close()
            dbBClosed = true
            val dbB2 = AppDatabase(context)
            val hB2 = harness(database = dbB2)
            try {
                val newRow = dbB2.getTask("t_h1603_new_b") ?: error("new marker must rebuild after restart")
                assertEquals(TaskStatus.CANCELLED, newRow.status)
                assertEquals("mcp_stop", newRow.cancelReason)
                assertNull("old task must not resurrect", dbB2.getTask("t_h1603_old_b"))
                assertTrue("all markers cleaned after rebuild", backingB.snapshot().isEmpty())
            } finally {
                runCatching { dbB2.close() }
            }
        } finally {
            if (!dbBClosed) runCatching { dbB.close() }
        }
    }

    @Test
    fun h1604LiveReplacementPausedDuringClearRejectsOldInstruction() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val aEntered = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val provider = ScriptedProvider(
            listOf(
                {
                    aEntered.countDown()
                    if (!releaseA.await(5, TimeUnit.SECONDS)) error("A release timeout")
                    finishDecision("A 完成但不应落盘")
                },
                { finishDecision("新代次完成") },
                { finishDecision("不应执行") },
            )
        )
        val h = harness(provider)
        try {
            val classifier = LiveInstructionClassifier(
                object : ProviderFactory(h.secure) {
                    override fun create(settings: AppSettings): ModelProvider = h.provider
                },
                h.settings,
            )
            val router = LiveInstructionRouter(h.taskEngine, classifier)
            val submitAResult = AtomicReference<SubmitResult?>()
            val submitAThread = Thread({
                submitAResult.set(h.taskEngine.submitVoice("当前任务A"))
            }, "submit-h1604-A").apply { isDaemon = true; start() }
            assertTrue("A provider must start", aEntered.await(3, TimeUnit.SECONDS))
            val activeA = h.taskEngine.current.value ?: error("A must be active")
            assertTrue(activeA.isActive)
            assertTrue(activeA.id.isNotBlank())
            val waitPaused = CountDownLatch(1)
            val releaseWait = CountDownLatch(1)
            val replaceThreadName = "replace-h1604"
            h.taskEngine.insideReplaceWaitHook = {
                waitPaused.countDown()
                if (!releaseWait.await(5, TimeUnit.SECONDS)) error("replace wait timeout")
            }
            val routeResult = AtomicReference<LiveRouteResult?>()
            val replaceCrash = AtomicReference<Throwable?>()
            val replaceThread = Thread({
                try {
                    routeResult.set(
                        runBlocking {
                            router.routeActive(
                                active = activeA,
                                text = "打开设置",
                                source = TaskSource.VOICE,
                                shouldContinue = { true },
                            )
                        }
                    )
                } catch (t: Throwable) {
                    replaceCrash.set(t)
                }
            }, replaceThreadName).apply { isDaemon = true; start() }
            try {
                assertTrue("replace must pause in wait loop", waitPaused.await(3, TimeUnit.SECONDS))
                val receipt = h.taskEngine.resetAfterDataCleared()
                assertTrue(receipt.cleared)
                releaseWait.countDown()
                replaceThread.join(5_000)
                assertFalse("replace thread must finish", replaceThread.isAlive)
                val result = routeResult.get()
                assertTrue("old-generation live instruction must be rejected, got=$result",
                    result is LiveRouteResult.Error)
                assertTrue("rejection must explain data cleared: $result",
                    (result as LiveRouteResult.Error).message.contains("数据已清除"))
                assertNull("no old task may remain active", h.taskEngine.current.value)
                assertTrue("no task row may be written after clear", h.db.listTasks().isEmpty())
                assertTrue("no idempotency record may be written", h.db.loadMcpIdempotencyRecords().isEmpty())
            } finally {
                releaseWait.countDown()
                h.taskEngine.insideReplaceWaitHook = null
                releaseA.countDown()
                replaceThread.join(2_000)
                submitAThread.join(2_000)
            }
            // Wait for stale A coroutine to finish without resurrecting old generation.
            waitUntil(3_000L) { !h.taskEngine.isBusy }
            assertTrue("stale A must not write a row", h.db.listTasks().isEmpty())
            // Normal new-generation live instruction must still start and complete.
            val newEpoch = h.taskEngine.currentDataEpoch()
            val started = runBlocking {
                router.submitNew(
                    text = "新代次测试指令",
                    source = TaskSource.VOICE,
                    frozenEpoch = newEpoch,
                    shouldContinue = { true },
                )
            }
            assertTrue("new-generation live instruction must start: $started",
                started is LiveRouteResult.Started)
            val newTaskId = (started as LiveRouteResult.Started).taskId
            val deadlineNew = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadlineNew && h.taskEngine.statusFor(newTaskId)?.terminal != true) {
                Thread.sleep(10)
            }
            val newStatus = h.taskEngine.statusFor(newTaskId)
                ?: error(
                    "new task status missing; current=${h.taskEngine.current.value} " +
                        "tasks=${h.db.listTasks().map { it.id to it.status to it.instruction }} gate=${h.gate.isHeld()} " +
                        "decideCalls=${provider.decideCalls.get()}"
                )
            assertTrue("new task must be terminal: $newStatus", newStatus.terminal)
            assertTrue("new task must complete: $newStatus",
                newStatus.status == "succeeded" || newStatus.status == "done_unverified")
            assertEquals("新代次测试指令", newStatus.instruction)
        } finally {
            releaseA.countDown()
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1601CancelledPlaceholderAliasAndIdempotencyCompleteAtomicallyAcrossRestart() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val backing = SharedPrefsCancelMarkerJournal(context)
        val failPut = AtomicBoolean(false)
        val journal = failingJournal(backing, failPut, AtomicBoolean(false))
        val db = AppDatabase(context)
        val wf = workflow("wf_m1601", "M1601流程")
        db.saveWorkflow(wf)
        val key = "K_m1601"
        val external = "t_m1601"
        val now = System.currentTimeMillis()
        db.saveMcpIdempotencyRecord(
            McpIdempotencyRecord(
                key = key,
                taskId = external,
                createdAt = now,
                expiresAt = now + 24 * 3600_000L,
            )
        )
        val h = harness(database = db, cancelMarkerJournal = journal)
        val submitPaused = CountDownLatch(1)
        val releaseSubmit = CountDownLatch(1)
        val submitThreadName = "submit-m1601"
        h.taskEngine.beforeAdmissionPersistHook = {
            if (Thread.currentThread().name == submitThreadName) {
                submitPaused.countDown()
                if (!releaseSubmit.await(5, TimeUnit.SECONDS)) error("m1601 pause timeout")
            }
        }
        val submitResult = AtomicReference<McpSubmitResult?>()
        val worker = Thread({
            submitResult.set(
                h.taskEngine.submitMcp(
                    instruction = "执行 ${wf.name}",
                    clientName = "client-m1601",
                    queueIfBusy = false,
                    idempotencyKey = key,
                    preferredTaskId = external,
                )
            )
        }, submitThreadName).apply { isDaemon = true; start() }
        var internalId: String? = null
        try {
            assertTrue("automation submit must pause before admission", submitPaused.await(3, TimeUnit.SECONDS))
            db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_alias_m1601 BEFORE INSERT ON mcp_task_aliases " +
                    "BEGIN SELECT RAISE(ABORT, 'alias write failed'); END",
            )
            failPut.set(true)
            val cancelReceipt = h.taskEngine.cancelTaskByIdWithReceipt(external, "mcp_stop")
            assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, cancelReceipt.status)
            assertFalse(cancelReceipt.accepted)
            assertEquals("mcp_stop", cancelReceipt.cancelReason)
            assertTrue("atomic placeholder+alias transaction must roll back row on alias failure",
                db.listTasks().isEmpty())
            assertNull("failed alias transaction must not create alias", db.getMcpTaskInternalId(external))
            val failedStatus = h.taskEngine.statusFor(external) ?: error("fail-closed status missing")
            assertEquals("failed", failedStatus.status)
            assertEquals("persistence_unavailable", failedStatus.errorCode)
            assertEquals("mcp_stop", failedStatus.cancelReason)
            assertTrue(failedStatus.compensationPending)
            assertFalse(failedStatus.terminal)

            db.writableDatabase.execSQL("DROP TRIGGER fail_alias_m1601")
            failPut.set(false)
            val recovered = h.taskEngine.statusFor(external) ?: error("recovered status missing")
            assertEquals("cancelled", recovered.status)
            assertEquals("mcp_stop", recovered.cancelReason)
            assertTrue(recovered.terminal)
            internalId = db.getMcpTaskInternalId(external) ?: error("alias missing after recovery")
            val placeholder = db.getTask(internalId!!) ?: error("placeholder missing after recovery")
            assertEquals(TaskStatus.CANCELLED, placeholder.status)
            assertEquals("mcp_stop", placeholder.cancelReason)
            releaseSubmit.countDown()
            worker.join(5_000)
            assertTrue("worker must finish", !worker.isAlive)
            val settled = db.getTask(internalId!!) ?: error("settled row missing")
            assertEquals(TaskStatus.CANCELLED, settled.status)
            assertEquals("mcp_stop", settled.cancelReason)
            assertEquals(internalId, db.getMcpTaskInternalId(external))
        } finally {
            h.taskEngine.beforeAdmissionPersistHook = null
            releaseSubmit.countDown()
            runCatching { db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_alias_m1601") }
            worker.join(2_000)
            runCatching { db.close() }
        }
        // Restart: external id resolves to the same internal id and idempotency reuse is cancelled.
        val db2 = AppDatabase(context)
        val h2 = harness(database = db2)
        try {
            val restartedId = db2.getMcpTaskInternalId(external) ?: error("alias lost across restart")
            assertEquals(internalId, restartedId)
            val restartedStatus = h2.taskEngine.statusFor(external) ?: error("external status missing")
            assertEquals("cancelled", restartedStatus.status)
            assertEquals("mcp_stop", restartedStatus.cancelReason)
            assertTrue(restartedStatus.terminal)
            val reuse = mcpPayload(
                h2.mcpServer.runTaskForTest(
                    buildJsonObject {
                        put("instruction", "执行 ${wf.name}")
                        put("idempotency_key", key)
                        put("on_busy", "reject")
                    },
                    "client-m1601-reuse",
                )
            )
            assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(external, reuse["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals(
                "mcp_stop",
                reuse["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
            )
            assertEquals(0, h2.provider.decideCalls.get())
        } finally {
            runCatching { db2.close() }
        }

        // Existing CANCELLED row + missing alias + current-generation journal marker: restart
        // verifies and repairs the alias before declaring completion / clearing the marker.
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val backingPartial = SharedPrefsCancelMarkerJournal(context)
        val epoch = h2.taskEngine.currentDataEpoch()
        val dbPartial = AppDatabase(context)
        dbPartial.saveTask(
            TaskRecord(
                id = "r_m1601_partial",
                source = TaskSource.MCP.wire,
                instruction = "部分成功占位",
                status = TaskStatus.CANCELLED,
                cancelReason = "mcp_stop",
                createdAt = 1L,
                startedAt = 1L,
                finishedAt = 2L,
                resultSummary = "你已终止",
            )
        )
        dbPartial.saveMcpIdempotencyRecord(
            McpIdempotencyRecord(
                key = "K_m1601_partial",
                taskId = "t_m1601_partial",
                createdAt = now,
                expiresAt = now + 24 * 3600_000L,
            )
        )
        backingPartial.put(
            DurableCancelMarker(
                taskId = "r_m1601_partial",
                source = "mcp_stop",
                externalId = "t_m1601_partial",
                dataEpoch = epoch,
            )
        )
        dbPartial.close()
        val dbPartial2 = AppDatabase(context)
        val hPartial = harness(database = dbPartial2, cancelMarkerJournal = backingPartial)
        try {
            assertEquals(
                "r_m1601_partial",
                dbPartial2.getMcpTaskInternalId("t_m1601_partial"),
            )
            val status = hPartial.taskEngine.statusFor("t_m1601_partial")
                ?: error("external id must be queryable after alias repair")
            assertEquals("cancelled", status.status)
            assertEquals("mcp_stop", status.cancelReason)
            assertTrue(status.terminal)
            assertTrue("marker cleared only after row+alias complete", backingPartial.snapshot().isEmpty())
            val reusePartial = mcpPayload(
                hPartial.mcpServer.runTaskForTest(
                    buildJsonObject {
                        put("instruction", "部分成功复用")
                        put("idempotency_key", "K_m1601_partial")
                        put("on_busy", "reject")
                    },
                    "client-m1601-partial-reuse",
                )
            )
            assertEquals("cancelled", reusePartial["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("t_m1601_partial", reusePartial["task_id"]?.jsonPrimitive?.contentOrNull)
            assertEquals(
                "mcp_stop",
                reusePartial["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
            )
            assertEquals(0, hPartial.provider.decideCalls.get())
        } finally {
            runCatching { dbPartial2.close() }
        }
    }

    @Test
    fun m1602OldRunnerTerminalHoldIsInvalidatedOnClearAndDoesNotBlockNewMcpTask() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
            val h = harness(ScriptedProvider(listOf({ finishDecision("新代次完成") })))
        try {
            val service = DroidCueAccessibilityService.instance as? TestService
                ?: error("test service missing")
            service.liveElements = listOf(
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
                    source = "tree",
                    windowIdentity = "id=1|title=Main|class=MainActivity",
                )
            )
            val wf = WorkflowDefinition(
                id = "wf_m1602",
                name = "接管终态流程",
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
            val started = h.runner.run(wf, triggerType = "manual", dataEpoch = h.taskEngine.currentDataEpoch())
            assertTrue("workflow must start: $started", started is RunStart.Started)
            val deadlineConfirm = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadlineConfirm && h.confirmation.pending.value == null &&
                h.runner.current.value?.isActive == true
            ) {
                Thread.sleep(10)
            }
            val req = h.confirmation.pending.value
                ?: error("confirmation missing; run=${h.runner.current.value} gate=${h.gate.isHeld()}")
            assertTrue(h.confirmation.takeOver(instanceId = req.instanceId))
            waitUntil(5_000L) { h.runner.current.value?.isActive == false }
            waitUntil(5_000L) { !h.gate.isHeld() }
            val oldTerminal = h.runner.current.value ?: error("old run terminal missing")
            assertEquals(TaskStatus.CANCELLED, oldTerminal.status)
            assertEquals("take_over", oldTerminal.cancelReason)
            val blocked = h.taskEngine.submitMcp("旧代次应被拦住", queueIfBusy = false)
            assertTrue("old take_over hold must block MCP: $blocked", blocked is McpSubmitResult.Busy)

            val receipt = h.taskEngine.resetAfterDataCleared()
            assertTrue("clear must succeed: ${receipt.error}", receipt.cleared)
            assertNull("old runner terminal state must be invalidated", h.runner.current.value)
            val submitted = h.taskEngine.submitMcp("新代次 MCP 任务", queueIfBusy = false)
            assertTrue("new MCP task must start after clear: $submitted", submitted is McpSubmitResult.Started)
            val id = (submitted as McpSubmitResult.Started).taskId
            waitUntil(5_000L) { h.taskEngine.statusFor(id)?.terminal == true }
            val status = h.taskEngine.statusFor(id) ?: error("new task status missing")
            assertTrue("new task must finish normally: $status",
                status.status == "succeeded" || status.status == "done_unverified")
        } finally {
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1603UiAtomicStateDropsPausedOldRefreshAndRejectsOldSnapshotOperations() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += scope
        val snapshots = UiDataSnapshots(h.db, h.taskEngine, scope)
        try {
            val wfOld = workflow("wf_m1603_old", "旧代次流程")
            h.db.saveWorkflow(wfOld)
            h.db.saveTask(
                TaskRecord(
                    id = "task_m1603_old",
                    source = TaskSource.APP.wire,
                    instruction = "旧代次历史",
                    status = TaskStatus.SUCCEEDED,
                    createdAt = 1L,
                    startedAt = 1L,
                    finishedAt = 2L,
                    resultSummary = "完成",
                )
            )
            runBlocking { snapshots.refresh().join() }
            val oldEpoch = snapshots.state.value.epoch
            assertEquals(listOf(wfOld.id), snapshots.state.value.workflows.workflows.map { it.id })
            val oldWorkflowSnapshot = snapshots.state.value.workflows
            val paused = CountDownLatch(1)
            val release = CountDownLatch(1)
            snapshots.beforePublishHook = { epoch ->
                if (epoch == oldEpoch) {
                    paused.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) error("publish pause timeout")
                }
            }
            val staleRefresh = snapshots.refresh()
            assertTrue("refresh must pause before publishing old state", paused.await(3, TimeUnit.SECONDS))
            assertTrue(h.taskEngine.resetAfterDataCleared().cleared)
            val newEpoch = h.taskEngine.currentDataEpoch()
            assertTrue(newEpoch > oldEpoch)
            val afterClear = snapshots.state.value
            assertEquals(newEpoch, afterClear.epoch)
            assertEquals(newEpoch, afterClear.workflows.epoch)
            assertEquals(newEpoch, afterClear.history.epoch)
            assertTrue("atomic clear state must drop old workflows", afterClear.workflows.workflows.isEmpty())
            assertTrue("atomic clear state must drop old history", afterClear.history.items.isEmpty())
            assertNull(afterClear.readFailure)
            // Page strict epoch guard would drop the old snapshot; operations carrying old epoch fail.
            assertTrue(oldWorkflowSnapshot.epoch != afterClear.epoch)
            val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            val rejected = WorkflowUiActions.saveWorkflow(
                barrier = h.taskEngine,
                db = h.db,
                scheduler = scheduler,
                workflow = wfOld.copy(enabled = true),
                epoch = oldWorkflowSnapshot.epoch,
                schedule = true,
            )
            assertFalse("old snapshot operation must be rejected", rejected.saved)
            assertNull("old workflow must not be resurrected", h.db.getWorkflow(wfOld.id))
            snapshots.beforePublishHook = null
            release.countDown()
            runBlocking { staleRefresh.join() }
            val settled = snapshots.state.value
            assertEquals(newEpoch, settled.epoch)
            assertTrue(settled.workflows.workflows.isEmpty())
            assertTrue(settled.history.items.isEmpty())
            assertEquals(newEpoch, snapshots.workflows.value.epoch)
            assertEquals(newEpoch, snapshots.history.value.epoch)
            assertEquals(newEpoch, snapshots.dataEpoch.value)
            assertEquals(newEpoch, snapshots.readFailure.value?.epoch ?: newEpoch)
        } finally {
            snapshots.beforePublishHook = null
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1604CorruptWorkOrderRebuildPersistsInQuarantineCommitAndSurvivesImmediateRestart() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        try {
            val scheduler1 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            h.taskEngine.addDataClearCleanupListener { scheduler1.resetAfterDataCleared() }
            val now = System.currentTimeMillis()
            val wfOld = workflow("wf_m1604_old", "旧闹钟流程", enabled = true, atMillis = now + 3_600_000L)
            h.db.saveWorkflow(wfOld)
            assertTrue(scheduler1.schedule(wfOld, now = now))
            scheduler1.postNotExecuted(
                workflow = wfOld,
                scheduledAt = now + 3_600_000L,
                triggerToken = "tok_m1604",
                reason = WorkflowMissedRunPolicy.REASON_MISSED,
                kind = ScheduledRetryPolicy.KIND_MISSED,
                autoDisabledOnce = false,
            )
            val cleanupPrefs = context.getSharedPreferences(
                SharedPrefsClearCleanupWorkOrderPersistence.PREFS_NAME, Context.MODE_PRIVATE,
            )
            val rawCorrupt = "{\"version\":999,\"needTriggerSnapshot\":false,\"needRetrySnapshot\":false," +
                "\"triggerIds\":[],\"retryIds\":[],\"notificationIds\":[\"${wfOld.id}\"]," +
                "\"alarmIds\":[\"${wfOld.id}\"]}"
            cleanupPrefs.edit().putString("pending_clear_cleanup", rawCorrupt).commit()
            val scheduler2 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            assertTrue(scheduler2.dataClearCleanupPending())
            assertEquals(
                rawCorrupt,
                cleanupPrefs.getString(SharedPrefsClearCleanupWorkOrderPersistence.QUARANTINE_KEY, null),
            )
            val rebuiltRaw = cleanupPrefs.getString("pending_clear_cleanup", null)
                ?: error("rebuilt work order must be persisted in the quarantine commit")
            val rebuilt = SharedPrefsClearCleanupWorkOrderPersistence(context).load()
                ?: error("rebuilt work order must load")
            assertTrue(rebuilt.needTriggerSnapshot)
            assertTrue(rebuilt.needRetrySnapshot)
            assertTrue(wfOld.id in rebuilt.alarmIds)
            assertTrue(wfOld.id in rebuilt.notificationIds)
            assertTrue(rebuiltRaw.contains(wfOld.id))
            // Immediately construct a new scheduler WITHOUT retry/reschedule on scheduler2.
            val scheduler3 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            assertTrue("rebuilt work order must survive immediate restart", scheduler3.dataClearCleanupPending())
            val cancelledAlarms = CopyOnWriteArrayList<String>()
            val cancelledNotifications = CopyOnWriteArrayList<String>()
            scheduler3.cancelAlarmHook = { id -> cancelledAlarms += id }
            scheduler3.cancelNotificationHook = { id -> cancelledNotifications += id }
            assertTrue("retry after immediate restart must clean old IDs", scheduler3.retryDataClearCleanup())
            assertFalse(scheduler3.dataClearCleanupPending())
            assertTrue(wfOld.id in cancelledAlarms)
            assertTrue(wfOld.id in cancelledNotifications)
            val shadowAlarm = Shadows.shadowOf(
                context.getSystemService(AlarmManager::class.java) as AlarmManager,
            )
            assertTrue(shadowAlarm.scheduledAlarms.isEmpty())
            assertNull(
                Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(
                    WorkflowMissedRunPolicy.notificationTag(wfOld.id),
                    WorkflowMissedRunPolicy.notificationId(wfOld.id),
                )
            )
            assertNull(SharedPrefsClearCleanupWorkOrderPersistence(context).load())
        } finally {
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1605CleanupSalvageParsesFieldsIndependentlyAndRecoversTruncatedArrays() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        try {
            val cleanupPrefs = context.getSharedPreferences(
                SharedPrefsClearCleanupWorkOrderPersistence.PREFS_NAME, Context.MODE_PRIVATE,
            )
            val mixed = "{\"version\":2,\"needTriggerSnapshot\":false,\"needRetrySnapshot\":false," +
                "\"triggerIds\":123,\"retryIds\":[\"r_keep\"],\"notificationIds\":[\"n_keep\"]," +
                "\"alarmIds\":[\"a_keep\"]}"
            cleanupPrefs.edit().putString("pending_clear_cleanup", mixed).commit()
            val scheduler1 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            val rebuiltMixed = SharedPrefsClearCleanupWorkOrderPersistence(context).load()
                ?: error("mixed corrupted work order must rebuild")
            assertTrue("valid retryIds must survive damaged triggerIds", "r_keep" in rebuiltMixed.retryIds)
            assertTrue("valid notificationIds must survive", "n_keep" in rebuiltMixed.notificationIds)
            assertTrue("valid alarmIds must survive", "a_keep" in rebuiltMixed.alarmIds)
            assertTrue("damaged triggerIds field falls back to empty", rebuiltMixed.triggerIds.isEmpty())
            assertTrue(rebuiltMixed.needTriggerSnapshot)
            assertTrue(rebuiltMixed.needRetrySnapshot)
            val alarms1 = CopyOnWriteArrayList<String>()
            val notifications1 = CopyOnWriteArrayList<String>()
            scheduler1.cancelAlarmHook = { id -> alarms1 += id }
            scheduler1.cancelNotificationHook = { id -> notifications1 += id }
            assertTrue(scheduler1.dataClearCleanupPending())
            assertTrue(scheduler1.retryDataClearCleanup())
            assertTrue("a_keep" in alarms1)
            assertTrue("n_keep" in notifications1)
            assertNull(SharedPrefsClearCleanupWorkOrderPersistence(context).load())

            val truncated = "{\"version\":2,\"needTriggerSnapshot\":true,\"needRetrySnapshot\":true," +
                "\"triggerIds\":[\"t_trunc\"],\"retryIds\":[\"r_trunc\"]," +
                "\"notificationIds\":[\"n1\",\"n2\""
            cleanupPrefs.edit().putString("pending_clear_cleanup", truncated).commit()
            val scheduler2 = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            val rebuiltTruncated = SharedPrefsClearCleanupWorkOrderPersistence(context).load()
                ?: error("truncated work order must rebuild")
            assertTrue("truncated triggerIds recovered", "t_trunc" in rebuiltTruncated.triggerIds)
            assertTrue("truncated retryIds recovered", "r_trunc" in rebuiltTruncated.retryIds)
            assertTrue("truncated notificationIds recovered", rebuiltTruncated.notificationIds.containsAll(listOf("n1", "n2")))
            val notifications2 = CopyOnWriteArrayList<String>()
            scheduler2.cancelNotificationHook = { id -> notifications2 += id }
            assertTrue(scheduler2.retryDataClearCleanup())
            assertTrue("n1" in notifications2)
            assertTrue("n2" in notifications2)
            assertNull(SharedPrefsClearCleanupWorkOrderPersistence(context).load())
        } finally {
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1606VoiceAndWebLiveCancellationFailurePropagatesRealReceipt() {
        fun installFailure(db: AppDatabase): String {
            val trigger = "fail_task_update_m1606"
            db.writableDatabase.execSQL(
                "CREATE TRIGGER $trigger BEFORE UPDATE ON tasks " +
                    "BEGIN SELECT RAISE(ABORT, 'task update failed'); END",
            )
            return trigger
        }
        // Voice live stop failure must match MCP fail-closed state.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val entered = CountDownLatch(1)
            val releaseTask = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                entered.countDown()
                if (!releaseTask.await(5, TimeUnit.SECONDS)) error("voice task release timeout")
                finishDecision("不应执行")
            }))
            val failPut = AtomicBoolean(false)
            val journal = failingJournal(SharedPrefsCancelMarkerJournal(context), failPut, AtomicBoolean(false))
            val h = harness(provider, cancelMarkerJournal = journal)
            val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
            val submitThread = Thread({
                h.taskEngine.submitVoice("语音长任务")
            }, "submit-voice-m1606").apply { isDaemon = true; start() }
            try {
                assertTrue("voice task provider must start", entered.await(3, TimeUnit.SECONDS))
                val trigger = installFailure(h.db)
                failPut.set(true)
                try {
                    voice.stopTaskFromUi("app_stop")
                    val state = voice.state.value
                    assertEquals("persistence_pending", state.cancelState)
                    assertFalse("voice UI must not claim ended", state.ended)
                    assertFalse(state.statusLabel.contains("已终止"))
                    val receipt = state.lastCancelReceipt ?: error("voice cancel receipt missing")
                    assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, receipt.status)
                    assertEquals("app_stop", receipt.cancelReason)
                    assertEquals("persistence_unavailable", receipt.errorCode)
                    assertTrue(receipt.retryable)
                    assertFalse(receipt.accepted)
                    assertEquals(receipt.message, state.cancelMessage)
                    val mcp = mcpPayload(h.mcpServer.getTaskForTest(null, 0))
                    assertEquals("failed", mcp["status"]?.jsonPrimitive?.contentOrNull)
                    val result = mcp["result"]?.jsonObject ?: error("mcp result missing")
                    assertEquals("persistence_unavailable", result["error_code"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("app_stop", result["cancel_reason"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("true", result["compensation_pending"]?.jsonPrimitive?.contentOrNull)
                    assertTrue(
                        "MCP summary must carry the real persistence detail",
                        result["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            .contains(receipt.message.orEmpty()),
                    )
                } finally {
                    runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $trigger") }
                }
                failPut.set(false)
                releaseTask.countDown()
                submitThread.join(3_000)
                waitUntil(5_000L) { h.taskEngine.current.value?.isActive != true }
            } finally {
                failPut.set(false)
                releaseTask.countDown()
                runCatching { submitThread.join(2_000) }
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_update_m1606") }
                runCatching { h.db.close() }
            }
        }
        // Web Live stop command + live exit failure must not report success.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val entered = CountDownLatch(1)
            val releaseTask = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                entered.countDown()
                if (!releaseTask.await(5, TimeUnit.SECONDS)) error("web task release timeout")
                finishDecision("不应执行")
            }))
            val failPut = AtomicBoolean(false)
            val journal = failingJournal(SharedPrefsCancelMarkerJournal(context), failPut, AtomicBoolean(false))
            val h = harness(provider, cancelMarkerJournal = journal)
            val session = WebLiveSession(
                taskEngine = h.taskEngine,
                recordingController = RecordingController(SegmentSink {}),
                confirmationManager = h.confirmation,
            )
            assertTrue(session.start().ok)
            val submitThread = Thread({
                session.submitText("网页长任务")
            }, "submit-web-m1606").apply { isDaemon = true; start() }
            try {
                assertTrue("web task provider must start", entered.await(3, TimeUnit.SECONDS))
                val trigger = installFailure(h.db)
                failPut.set(true)
                try {
                    val stopped = session.submitText("终止操作")
                    assertEquals("rejected", stopped.action)
                    assertEquals("persistence_unavailable", stopped.errorCode)
                    assertEquals("web_stop", stopped.cancelReason)
                    assertTrue(stopped.retryable)
                    assertEquals("persistence_pending", stopped.cancelState)
                    assertFalse("must not claim stopped success", stopped.message.startsWith("已终止"))
                    val mcp = mcpPayload(h.mcpServer.getTaskForTest(null, 0))
                    val result = mcp["result"]?.jsonObject ?: error("mcp result missing")
                    assertEquals("failed", mcp["status"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("persistence_unavailable", result["error_code"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("web_stop", result["cancel_reason"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("true", result["compensation_pending"]?.jsonPrimitive?.contentOrNull)

                    val liveExit = session.stop()
                    assertFalse("live exit must not report ok when cancel persistence failed", liveExit.ok)
                    assertEquals("persistence_unavailable", liveExit.errorCode)
                    assertFalse("cancelledTask must stay false on persistence failure", liveExit.cancelledTask)
                    assertEquals("web_live_exit", liveExit.cancelReason)
                    assertTrue(liveExit.retryable)
                    assertEquals("persistence_pending", liveExit.cancelState)
                    assertTrue(liveExit.message.contains("未持久化"))

                    val mcpAfterExit = mcpPayload(h.mcpServer.getTaskForTest(null, 0))
                    val resultAfter = mcpAfterExit["result"]?.jsonObject ?: error("mcp result missing")
                    assertEquals("persistence_unavailable", resultAfter["error_code"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("web_live_exit", resultAfter["cancel_reason"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("true", resultAfter["compensation_pending"]?.jsonPrimitive?.contentOrNull)
                } finally {
                    runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $trigger") }
                }
                failPut.set(false)
                releaseTask.countDown()
                submitThread.join(3_000)
                waitUntil(5_000L) { h.taskEngine.current.value?.isActive != true }
            } finally {
                failPut.set(false)
                releaseTask.countDown()
                runCatching { submitThread.join(2_000) }
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_update_m1606") }
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun m1607AlarmInstallationFailureIsReportedAsSchedulePendingAndRecoverable() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        try {
            val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            h.taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }
            val now = System.currentTimeMillis()
            val wf = workflow("wf_m1607_install", "闹钟安装失败流程", enabled = true, atMillis = now + 3_600_000L)
            h.db.saveWorkflow(wf)
            val epoch = h.taskEngine.currentDataEpoch()
            scheduler.armHook = { throw IllegalStateException("alarm install failed") }
            val failed = WorkflowUiActions.saveWorkflow(
                barrier = h.taskEngine,
                db = h.db,
                scheduler = scheduler,
                workflow = wf,
                epoch = epoch,
                schedule = true,
            )
            assertTrue("DB save must succeed", failed.saved)
            assertFalse("arm installation failure must not report scheduled", failed.scheduled == true)
            assertTrue("schedulePending must be explicit", failed.schedulePending)
            assertTrue("error must explain schedule pending", failed.error.orEmpty().contains("定时排程尚未生效"))
            assertEquals(true, h.db.getWorkflow(wf.id)?.enabled)
            assertNotNull(
                "trigger plan must remain persisted as recoverable path",
                SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id],
            )
            val shadowAlarm = Shadows.shadowOf(
                context.getSystemService(AlarmManager::class.java) as AlarmManager,
            )
            assertTrue("failed installation must not claim an installed alarm", shadowAlarm.scheduledAlarms.isEmpty())

            scheduler.armHook = null
            val retried = WorkflowUiActions.saveWorkflow(
                barrier = h.taskEngine,
                db = h.db,
                scheduler = scheduler,
                workflow = wf,
                epoch = epoch,
                schedule = true,
            )
            assertTrue("retry must save: ${retried.error}", retried.saved)
            assertTrue("retry must install alarm", retried.scheduled == true)
            assertFalse(retried.schedulePending)
            assertEquals(1, shadowAlarm.scheduledAlarms.size)
        } finally {
            runCatching { h.db.close() }
        }
    }

    // ------------------------------------------------------------------
    // H17-01/H17-02: clear scheduling freeze + atomic cancel protection
    // ------------------------------------------------------------------

    @Test
    fun h1701ClearFreezesOldQueueAndTakeOverQueuedMcpNeverStarts() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        try {
            val service = DroidCueAccessibilityService.instance as? TestService
                ?: error("test service missing")
            service.liveElements = listOf(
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
                    source = "tree",
                    windowIdentity = "id=1|title=Main|class=MainActivity",
                )
            )
            val wf = WorkflowDefinition(
                id = "wf_h1701",
                name = "清除冻结排队流程",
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
            val started = h.runner.run(wf, triggerType = "manual", dataEpoch = h.taskEngine.currentDataEpoch())
            assertTrue("workflow must start: $started", started is RunStart.Started)
            val confirmDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < confirmDeadline && h.confirmation.pending.value == null &&
                h.runner.current.value?.isActive == true
            ) {
                Thread.sleep(10)
            }
            val req = h.confirmation.pending.value
                ?: error("confirmation missing; run=${h.runner.current.value} gate=${h.gate.isHeld()}")
            assertTrue(h.confirmation.takeOver(instanceId = req.instanceId))
            waitUntil(5_000L) { h.runner.current.value?.isActive == false }
            waitUntil(5_000L) { !h.gate.isHeld() }

            val key = "K_h1701"
            val external = "t_h1701"
            val now = System.currentTimeMillis()
            h.db.saveMcpIdempotencyRecord(
                McpIdempotencyRecord(
                    key = key,
                    taskId = external,
                    createdAt = now,
                    expiresAt = now + 24 * 3600_000L,
                )
            )
            val queued = h.taskEngine.submitMcp(
                instruction = "旧代次排队任务",
                queueIfBusy = true,
                idempotencyKey = key,
                preferredTaskId = external,
            )
            assertTrue("MCP task must queue behind take_over hold: $queued", queued is McpSubmitResult.Queued)
            assertEquals(1, h.db.loadMcpIdempotencyRecords().size)

            val receipt = h.taskEngine.resetAfterDataCleared()
            assertTrue("clear must succeed: ${receipt.error}", receipt.cleared)
            // Immediate drain after clear must not resurrect any old queued ticket.
            h.taskEngine.requestMcpQueueDrain()
            Thread.sleep(80)
            assertEquals(0, h.provider.decideCalls.get())
            assertTrue("no task row may be written after clear", h.db.listTasks().isEmpty())
            assertNull("no alias may be resurrected", h.db.getMcpTaskInternalId(external))
            assertTrue("no idempotency record may survive", h.db.loadMcpIdempotencyRecords().isEmpty())
            assertFalse("device must stay idle", h.taskEngine.isBusy)
            assertFalse("execution gate must stay free", h.gate.isHeld())
            assertNull("old runner state must stay invalidated", h.runner.current.value)
        } finally {
            runCatching { h.db.close() }
        }
    }

    @Test
    fun h1702CancelProtectionSnapshotRaceAndOverlappingTokens() {
        // Part A: query paused at the legacy fault->cancelling boundary must observe fail-closed.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseProvider = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                if (!releaseProvider.await(5, TimeUnit.SECONDS)) error("provider timeout")
                finishDecision("不应执行")
            }))
            val backing = SharedPrefsCancelMarkerJournal(context)
            val failPut = AtomicBoolean(false)
            val journal = failingJournal(backing, failPut, AtomicBoolean(false))
            val key = "K_h1702_query"
            val external = "t_h1702_query"
            val now = System.currentTimeMillis()
            val seed = AppDatabase(context)
            seed.saveMcpIdempotencyRecord(
                McpIdempotencyRecord(
                    key = key,
                    taskId = external,
                    createdAt = now,
                    expiresAt = now + 24 * 3600_000L,
                )
            )
            seed.close()
            val h = harness(provider, database = AppDatabase(context), cancelMarkerJournal = journal)
            var cancelThread: Thread? = null
            var queryThread: Thread? = null
            var submitThread: Thread? = null
            try {
                submitThread = submitInBackground("submit-h1702") {
                    h.taskEngine.submitMcp(
                        instruction = "取消快照竞态任务",
                        queueIfBusy = false,
                        idempotencyKey = key,
                        preferredTaskId = external,
                    )
                }
                waitUntil(3_000L) {
                    val c = h.taskEngine.current.value
                    c != null && c.id == external && c.isActive
                }
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_task_update_h1702 BEFORE UPDATE ON tasks " +
                        "BEGIN SELECT RAISE(ABORT, 'update failed'); END",
                )
                failPut.set(true)

                val cancelPaused = CountDownLatch(1)
                val releaseCancel = CountDownLatch(1)
                h.taskEngine.beforeActiveCancelPersistHook = {
                    if (Thread.currentThread().name == "cancel-h1702") {
                        cancelPaused.countDown()
                        if (!releaseCancel.await(5, TimeUnit.SECONDS)) error("cancel pause timeout")
                    }
                }
                val cancelReceipt = AtomicReference<TaskCancelReceipt?>()
                cancelThread = Thread({
                    cancelReceipt.set(h.taskEngine.cancelTaskByIdWithReceipt(external, "voice_stop"))
                }, "cancel-h1702").apply { isDaemon = true; start() }
                assertTrue(cancelPaused.await(3, TimeUnit.SECONDS))

                // Let the cancelled task publish in-memory CANCELLED while persistence is paused.
                releaseProvider.countDown()
                waitUntil(3_000L) { h.taskEngine.current.value?.status == TaskStatus.CANCELLED }

                val queryPaused = CountDownLatch(1)
                val releaseQuery = CountDownLatch(1)
                h.taskEngine.beforeCancelProtectionSnapshotHook = { id ->
                    if (Thread.currentThread().name == "query-h1702") {
                        queryPaused.countDown()
                        if (!releaseQuery.await(5, TimeUnit.SECONDS)) error("query pause timeout")
                    }
                }
                val queryResult = AtomicReference<McpTaskStatus?>()
                queryThread = Thread({
                    queryResult.set(h.taskEngine.statusFor(external))
                }, "query-h1702").apply { isDaemon = true; start() }
                assertTrue(queryPaused.await(3, TimeUnit.SECONDS))

                // Failure protection is registered and the cancelling token ends while the query
                // is paused at the old two-read boundary.
                releaseCancel.countDown()
                cancelThread.join(5_000)
                assertFalse("cancel thread must finish", cancelThread.isAlive)
                val receipt = cancelReceipt.get() ?: error("cancel receipt missing")
                assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, receipt.status)
                assertFalse(receipt.accepted)
                assertEquals("voice_stop", receipt.cancelReason)

                releaseQuery.countDown()
                queryThread.join(5_000)
                assertFalse("query thread must finish", queryThread.isAlive)
                val queried = queryResult.get() ?: error("query status missing")
                assertFalse("failed cancel protection must never become terminal: $queried", queried.terminal)
                assertTrue("must not report cancelled: $queried", queried.status != "cancelled")
                assertEquals("failed", queried.status)
                assertEquals("persistence_unavailable", queried.errorCode)
                assertTrue(queried.compensationPending)
                assertEquals("voice_stop", queried.cancelReason)

                h.taskEngine.beforeCancelProtectionSnapshotHook = null
                val reuse = mcpPayload(
                    h.mcpServer.runTaskForTest(
                        buildJsonObject {
                            put("instruction", "同键复用不应污染缓存")
                            put("idempotency_key", key)
                            put("on_busy", "reject")
                        },
                        "client-h1702-reuse",
                    )
                )
                assertTrue(
                    "reuse must not claim cancelled: $reuse",
                    reuse["status"]?.jsonPrimitive?.contentOrNull != "cancelled",
                )
                val cached = h.db.loadMcpIdempotencyRecords().single { it.key == key }
                assertNull("terminal_status must stay empty", cached.terminalStatus)
                assertNull("terminal_json must stay empty", cached.terminalJson)
            } finally {
                h.taskEngine.beforeActiveCancelPersistHook = null
                h.taskEngine.beforeCancelProtectionSnapshotHook = null
                releaseProvider.countDown()
                cancelThread?.join(2_000)
                queryThread?.join(2_000)
                submitThread?.join(2_000)
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_update_h1702") }
                runCatching { h.db.close() }
            }
        }

        // Part B: overlapping cancel/finalize tokens; shorter finalize must not remove the longer
        // cancel operation's protection.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseProvider = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                if (!releaseProvider.await(5, TimeUnit.SECONDS)) error("provider timeout")
                finishDecision("不应执行")
            }))
            val key = "K_h1702_overlap"
            val external = "t_h1702_overlap"
            val now = System.currentTimeMillis()
            val seed = AppDatabase(context)
            seed.saveMcpIdempotencyRecord(
                McpIdempotencyRecord(
                    key = key,
                    taskId = external,
                    createdAt = now,
                    expiresAt = now + 24 * 3600_000L,
                )
            )
            seed.close()
            val h = harness(provider, database = AppDatabase(context))
            var cancelThread: Thread? = null
            var submitThread: Thread? = null
            try {
                submitThread = submitInBackground("submit-h1702-overlap") {
                    h.taskEngine.submitMcp(
                        instruction = "重叠取消令牌任务",
                        queueIfBusy = false,
                        idempotencyKey = key,
                        preferredTaskId = external,
                    )
                }
                waitUntil(3_000L) {
                    val c = h.taskEngine.current.value
                    c != null && c.id == external && c.isActive
                }
                val cancelPaused = CountDownLatch(1)
                val releaseCancel = CountDownLatch(1)
                h.taskEngine.beforeActiveCancelPersistLockHook = {
                    if (Thread.currentThread().name == "cancel-h1702-overlap") {
                        cancelPaused.countDown()
                        if (!releaseCancel.await(5, TimeUnit.SECONDS)) error("overlap pause timeout")
                    }
                }
                val receiptRef = AtomicReference<TaskCancelReceipt?>()
                cancelThread = Thread({
                    receiptRef.set(h.taskEngine.cancelWithReceipt("voice_stop"))
                }, "cancel-h1702-overlap").apply { isDaemon = true; start() }
                assertTrue(cancelPaused.await(3, TimeUnit.SECONDS))
                releaseProvider.countDown()
                // Finalize publishes/saves CANCELLED and ends its own token while cancel token stays.
                waitUntil(3_000L) {
                    h.taskEngine.current.value?.status == TaskStatus.CANCELLED &&
                        h.db.listTasks().singleOrNull()?.status == TaskStatus.CANCELLED
                }
                val during = h.taskEngine.statusFor(external) ?: error("overlap status missing")
                assertFalse("longer cancel token must keep non-terminal state: $during", during.terminal)
                assertTrue("must not report cancelled while cancel token active: $during", during.status != "cancelled")

                releaseCancel.countDown()
                cancelThread.join(5_000)
                assertFalse("cancel thread must finish", cancelThread.isAlive)
                val finalReceipt = receiptRef.get() ?: error("overlap receipt missing")
                assertTrue(
                    "cancel must close terminal or requested, got=$finalReceipt",
                    finalReceipt.status == TaskCancelStatus.CANCELLED ||
                        finalReceipt.status == TaskCancelStatus.REQUESTED,
                )
                val finalStatus = h.taskEngine.statusFor(external) ?: error("final status missing")
                assertTrue("final status must be terminal cancelled: $finalStatus", finalStatus.terminal)
                assertEquals("cancelled", finalStatus.status)
                assertEquals("voice_stop", finalStatus.cancelReason)
                val idem = h.db.loadMcpIdempotencyRecords().single { it.key == key }
                assertNull("idempotency binding must be cleared after cancel completion", idem.internalId)
            } finally {
                h.taskEngine.beforeActiveCancelPersistLockHook = null
                releaseProvider.countDown()
                cancelThread?.join(2_000)
                submitThread?.join(2_000)
                runCatching { h.db.close() }
            }
        }
    }

    // ------------------------------------------------------------------
    // H17-03/H17-04/H17-05: automation cancel protection, epoch load, journal epoch
    // ------------------------------------------------------------------

    private fun workflowConfirmTap(id: String, name: String) = WorkflowDefinition(
        id = id,
        name = name,
        steps = listOf(
            WorkflowStep(
                id = "s_$id",
                type = "tap",
                label = "删除全部",
                target = Selector(text = "删除全部"),
            ),
        ),
    )

    private fun installConfirmTapElement() {
        val service = DroidCueAccessibilityService.instance as? TestService
            ?: error("test service missing")
        service.liveElements = listOf(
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
                source = "tree",
                windowIdentity = "id=1|title=Main|class=MainActivity",
            )
        )
    }

    @Test
    fun h1703AutomationCancelledProtectionStaysInProgressUntilTaskSaveOrCompensation() {
        // Save success path: CANCELLED must not be cacheable before the task row is persisted.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            try {
                installConfirmTapElement()
                val wf = workflowConfirmTap("wf_h1703_ok", "自动化取消保护成功")
                h.db.saveWorkflow(wf)
                val key = "K_h1703_ok"
                val args = buildJsonObject {
                    put("instruction", "执行 ${wf.name}")
                    put("idempotency_key", key)
                    put("on_busy", "reject")
                }
                val startPayload = mcpPayload(h.mcpServer.runTaskForTest(args, "client-h1703-ok"))
                val externalId = startPayload["task_id"]?.jsonPrimitive?.contentOrNull
                    ?: h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
                val confirmDeadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < confirmDeadline && h.confirmation.pending.value == null &&
                    h.taskEngine.current.value?.isActive == true
                ) {
                    Thread.sleep(10)
                }
                val req = h.confirmation.pending.value
                    ?: error("confirmation missing; current=${h.taskEngine.current.value}")
                val paused = CountDownLatch(1)
                val release = CountDownLatch(1)
                val pausedOnce = AtomicBoolean(false)
                h.taskEngine.beforeAutomationFinalizeRecordHook = {
                    if (pausedOnce.compareAndSet(false, true)) {
                        paused.countDown()
                        if (!release.await(5, TimeUnit.SECONDS)) error("h1703 ok pause timeout")
                    }
                }
                assertTrue(h.confirmation.takeOver(instanceId = req.instanceId))
                assertTrue("finalize must pause after publish and before save", paused.await(3, TimeUnit.SECONDS))

                val during = h.taskEngine.statusFor(externalId) ?: error("in-progress status missing")
                assertFalse("published CANCELLED must stay non-terminal before save: $during", during.terminal)
                assertTrue("must not be cacheable CANCELLED: $during", during.status != "cancelled")
                assertEquals("take_over", during.cancelReason)
                val internalId = h.db.getMcpTaskInternalId(externalId) ?: error("alias missing")
                val rowBeforeSave = h.db.getTask(internalId) ?: error("task row missing")
                assertEquals(TaskStatus.RUNNING, rowBeforeSave.status)
                assertEquals("take_over", rowBeforeSave.cancelReason)
                val idemBefore = h.db.loadMcpIdempotencyRecords().single { it.key == key }
                assertNull("terminal_status must stay empty while cancelling", idemBefore.terminalStatus)
                assertNull("terminal_json must stay empty while cancelling", idemBefore.terminalJson)
                val mcpDuring = mcpPayload(h.mcpServer.getTaskForTest(externalId, 0))
                assertTrue(
                    "MCP get_task must stay non-terminal during cancel protection: $mcpDuring",
                    mcpDuring["status"]?.jsonPrimitive?.contentOrNull != "cancelled",
                )

                release.countDown()
                waitUntil(5_000L) { h.taskEngine.statusFor(externalId)?.terminal == true }
                val settled = h.taskEngine.statusFor(externalId) ?: error("settled status missing")
                assertEquals("cancelled", settled.status)
                assertEquals("take_over", settled.cancelReason)
                val row = h.db.getTask(internalId) ?: error("saved row missing")
                assertEquals(TaskStatus.CANCELLED, row.status)
                assertEquals("take_over", row.cancelReason)
                assertEquals(internalId, h.db.getMcpTaskInternalId(externalId))
                assertTrue("journal must be cleaned after save", SharedPrefsCancelMarkerJournal(context).snapshot().isEmpty())
                val reuse = mcpPayload(h.mcpServer.runTaskForTest(args, "client-h1703-ok-reuse"))
                assertEquals("cancelled", reuse["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals(
                    "take_over",
                    reuse["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
                )
            } finally {
                h.taskEngine.beforeAutomationFinalizeRecordHook = null
                runCatching { h.db.close() }
            }
        }

        // Save failure path: fail-closed protection, no cache pollution, restart recovers CANCELLED.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            var reopened: AppDatabase? = null
            try {
                installConfirmTapElement()
                val wf = workflowConfirmTap("wf_h1703_fail", "自动化取消保护失败")
                h.db.saveWorkflow(wf)
                val key = "K_h1703_fail"
                val args = buildJsonObject {
                    put("instruction", "执行 ${wf.name}")
                    put("idempotency_key", key)
                    put("on_busy", "reject")
                }
                val startPayload = mcpPayload(h.mcpServer.runTaskForTest(args, "client-h1703-fail"))
                val externalId = startPayload["task_id"]?.jsonPrimitive?.contentOrNull
                    ?: h.db.loadMcpIdempotencyRecords().single { it.key == key }.taskId
                val confirmDeadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < confirmDeadline && h.confirmation.pending.value == null &&
                    h.taskEngine.current.value?.isActive == true
                ) {
                    Thread.sleep(10)
                }
                val req = h.confirmation.pending.value ?: error("confirmation missing")
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_task_update_h1703 BEFORE UPDATE ON tasks " +
                        "BEGIN SELECT RAISE(ABORT, 'task save failed'); END",
                )
                val paused = CountDownLatch(1)
                val release = CountDownLatch(1)
                val pausedOnce = AtomicBoolean(false)
                h.taskEngine.beforeAutomationFinalizeRecordHook = {
                    if (pausedOnce.compareAndSet(false, true)) {
                        paused.countDown()
                        if (!release.await(5, TimeUnit.SECONDS)) error("h1703 fail pause timeout")
                    }
                }
                assertTrue(h.confirmation.takeOver(instanceId = req.instanceId))
                assertTrue(paused.await(3, TimeUnit.SECONDS))
                val during = h.taskEngine.statusFor(externalId) ?: error("in-progress status missing")
                assertFalse(during.terminal)
                assertTrue(during.status != "cancelled")
                release.countDown()
                waitUntil(5_000L) {
                    val s = h.taskEngine.statusFor(externalId)
                    s != null && s.status == "failed" && s.errorCode == "persistence_unavailable"
                }
                val failed = h.taskEngine.statusFor(externalId) ?: error("fail-closed status missing")
                assertFalse("failed cancel protection must not become terminal: $failed", failed.terminal)
                assertTrue(failed.compensationPending)
                assertEquals("take_over", failed.cancelReason)
                val cached = h.db.loadMcpIdempotencyRecords().single { it.key == key }
                assertNull(cached.terminalStatus)
                assertNull(cached.terminalJson)
                val reuseFailed = mcpPayload(h.mcpServer.runTaskForTest(args, "client-h1703-fail-reuse"))
                assertTrue(
                    "reuse must not see cancelled while persistence failed: $reuseFailed",
                    reuseFailed["status"]?.jsonPrimitive?.contentOrNull != "cancelled",
                )
                assertNull(h.db.loadMcpIdempotencyRecords().single { it.key == key }.terminalStatus)

                h.db.writableDatabase.execSQL("DROP TRIGGER fail_task_update_h1703")
                val internalId = h.db.getMcpTaskInternalId(externalId) ?: error("alias missing")
                h.db.close()
                val db2 = AppDatabase(context)
                reopened = db2
                val h2 = harness(database = db2)
                waitUntil(5_000L) { h2.taskEngine.statusFor(externalId)?.terminal == true }
                val recovered = h2.taskEngine.statusFor(externalId) ?: error("restart status missing")
                assertEquals("cancelled", recovered.status)
                assertEquals("take_over", recovered.cancelReason)
                assertEquals(internalId, db2.getMcpTaskInternalId(externalId))
                val row = db2.getTask(internalId) ?: error("recovered row missing")
                assertEquals(TaskStatus.CANCELLED, row.status)
                assertEquals("take_over", row.cancelReason)
                assertFalse("must not be interrupted FAILED", row.errorCode == "interrupted")
                assertTrue(SharedPrefsCancelMarkerJournal(context).snapshot().isEmpty())
                val reuseAfter = mcpPayload(h2.mcpServer.runTaskForTest(args, "client-h1703-restart-reuse"))
                assertEquals("cancelled", reuseAfter["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals(
                    "take_over",
                    reuseAfter["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
                )
            } finally {
                h.taskEngine.beforeAutomationFinalizeRecordHook = null
                runCatching { reopened?.close() }
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun h1704PersistentEpochLoadFailureBlocksRecoveryWritesAndRetries() {
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val seed = AppDatabase(context)
            val epoch = seed.clearAllData()
            assertEquals(1L, epoch)
            val now = System.currentTimeMillis()
            seed.saveTask(
                TaskRecord(
                    id = "r_h1704_new",
                    source = TaskSource.MCP.wire,
                    instruction = "新代次取消任务",
                    status = TaskStatus.RUNNING,
                    createdAt = now,
                    startedAt = now,
                )
            )
            seed.saveMcpTaskAlias("t_h1704_new", "r_h1704_new", now)
            val journal = SharedPrefsCancelMarkerJournal(context)
            journal.put(DurableCancelMarker(taskId = "t_h1704_old", source = "mcp_stop", dataEpoch = 0L))
            journal.put(
                DurableCancelMarker(
                    taskId = "r_h1704_new",
                    source = "mcp_stop",
                    externalId = "t_h1704_new",
                    dataEpoch = 1L,
                )
            )
            seed.writableDatabase.execSQL("ALTER TABLE app_metadata RENAME TO app_metadata_offline_h1704")
            seed.close()

            val broken = harness()
            try {
                val unavailable = broken.taskEngine.startupRecoveryUnavailable()
                assertNotNull("epoch read failure must block recovery", unavailable)
                val rowBefore = broken.db.getTask("r_h1704_new") ?: error("row missing")
                assertEquals("ordinary recovery must not run", TaskStatus.RUNNING, rowBefore.status)
                val submit = broken.taskEngine.submitMcp("恢复前不允许写", queueIfBusy = false)
                assertTrue("new writes must be blocked: $submit", submit is McpSubmitResult.Error)
                assertTrue("old marker must not be deleted before epoch loads",
                    journal.snapshot().any { it.taskId == "t_h1704_old" })

                broken.db.writableDatabase.execSQL(
                    "ALTER TABLE app_metadata_offline_h1704 RENAME TO app_metadata",
                )
                assertNull("later entry must retry epoch load and recover", broken.taskEngine.startupRecoveryUnavailable())
                assertEquals(1L, broken.taskEngine.currentDataEpoch())
                assertNull("stale old-generation marker must not resurrect", broken.db.getTask("t_h1704_old"))
                assertTrue("confirmed old marker is cleaned", journal.snapshot().none { it.taskId == "t_h1704_old" })
                waitUntil(5_000L) { broken.taskEngine.statusFor("t_h1704_new")?.terminal == true }
                val recovered = broken.taskEngine.statusFor("t_h1704_new") ?: error("recovered status missing")
                assertEquals("cancelled", recovered.status)
                assertEquals("mcp_stop", recovered.cancelReason)
                val row = broken.db.getTask("r_h1704_new") ?: error("row missing")
                assertEquals(TaskStatus.CANCELLED, row.status)
                assertEquals("mcp_stop", row.cancelReason)
                assertFalse("must not be interrupted FAILED", row.errorCode == "interrupted")
                assertTrue("current marker cleaned after closure", journal.snapshot().isEmpty())
                assertTrue("current epoch remains 1", broken.db.currentDataEpoch() == 1L)
                val started = broken.taskEngine.submitMcp("恢复后可写任务", queueIfBusy = false)
                assertTrue("writes must work after epoch load: $started", started is McpSubmitResult.Started)
                waitUntil(5_000L) { broken.taskEngine.statusFor((started as McpSubmitResult.Started).taskId)?.terminal == true }
            } finally {
                runCatching { broken.db.close() }
            }
        }
        // Invalid metadata must fail closed too and retry once repaired.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val seed = AppDatabase(context)
            seed.clearAllData()
            seed.writableDatabase.execSQL(
                "UPDATE app_metadata SET meta_value = 'not-a-number' WHERE meta_key = 'data_clear_epoch'",
            )
            seed.close()
            val h = harness()
            try {
                assertNotNull("invalid epoch metadata must block", h.taskEngine.startupRecoveryUnavailable())
                assertTrue(h.taskEngine.submitMcp("非法元数据", queueIfBusy = false) is McpSubmitResult.Error)
                h.db.writableDatabase.execSQL(
                    "UPDATE app_metadata SET meta_value = '1' WHERE meta_key = 'data_clear_epoch'",
                )
                assertNull("repaired metadata must retry", h.taskEngine.startupRecoveryUnavailable())
                assertEquals(1L, h.taskEngine.currentDataEpoch())
            } finally {
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun h1705DamagedCurrentGenerationJournalMarkerAfterClearStaysProtected() {
        // Outer epoch key survives payload truncation before dataEpoch.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val seed = AppDatabase(context)
            assertEquals(1L, seed.clearAllData())
            val now = System.currentTimeMillis()
            seed.saveTask(
                TaskRecord(
                    id = "r_h1705_outer",
                    source = TaskSource.MCP.wire,
                    instruction = "损坏当前代次日志",
                    status = TaskStatus.RUNNING,
                    createdAt = now,
                    startedAt = now,
                )
            )
            seed.saveMcpTaskAlias("t_h1705_outer", "r_h1705_outer", now)
            val journal = SharedPrefsCancelMarkerJournal(context)
            journal.put(
                DurableCancelMarker(
                    taskId = "r_h1705_outer",
                    source = "mcp_stop",
                    externalId = "t_h1705_outer",
                    dataEpoch = 1L,
                )
            )
            journal.put(DurableCancelMarker(taskId = "t_h1705_old", source = "mcp_stop", dataEpoch = 0L))
            val prefs = context.getSharedPreferences(SharedPrefsCancelMarkerJournal.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString("cancel_marker:r_h1705_outer", "{\"taskId\":\"r_h1705_outer\",\"source\":\"mcp_stop\"")
                .commit()
            seed.close()
            val h = harness()
            try {
                assertNull(h.taskEngine.startupRecoveryUnavailable())
                waitUntil(5_000L) { h.taskEngine.statusFor("t_h1705_outer")?.terminal == true }
                val row = h.db.getTask("r_h1705_outer") ?: error("row missing")
                assertEquals(TaskStatus.CANCELLED, row.status)
                assertEquals("mcp_stop", row.cancelReason)
                assertFalse("must not be FAILED(interrupted)", row.errorCode == "interrupted")
                assertEquals(
                    "cancelled",
                    h.taskEngine.statusFor("t_h1705_outer")?.status,
                )
                assertTrue("confirmed old marker cleaned",
                    journal.snapshot().none { it.taskId == "t_h1705_old" })
                assertTrue("current marker cleaned after closure",
                    journal.snapshot().none { it.taskId == "r_h1705_outer" })
            } finally {
                runCatching { h.db.close() }
            }
        }
        // No outer key and truncated payload: task facts must protect and repair the epoch.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val seed = AppDatabase(context)
            assertEquals(1L, seed.clearAllData())
            val now = System.currentTimeMillis()
            seed.saveTask(
                TaskRecord(
                    id = "r_h1705_legacy",
                    source = TaskSource.MCP.wire,
                    instruction = "未知代次但任务存在",
                    status = TaskStatus.RUNNING,
                    createdAt = now,
                    startedAt = now,
                )
            )
            seed.saveMcpTaskAlias("t_h1705_legacy", "r_h1705_legacy", now)
            val prefs = context.getSharedPreferences(SharedPrefsCancelMarkerJournal.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(
                    "cancel_marker:r_h1705_legacy",
                    "{\"taskId\":\"r_h1705_legacy\",\"source\":\"mcp_stop\"",
                )
                .commit()
            seed.close()
            val h = harness()
            try {
                assertNull(h.taskEngine.startupRecoveryUnavailable())
                waitUntil(5_000L) { h.taskEngine.statusFor("t_h1705_legacy")?.terminal == true }
                val row = h.db.getTask("r_h1705_legacy") ?: error("row missing")
                assertEquals(TaskStatus.CANCELLED, row.status)
                assertEquals("mcp_stop", row.cancelReason)
                assertFalse(row.errorCode == "interrupted")
                assertEquals("cancelled", h.taskEngine.statusFor("t_h1705_legacy")?.status)
                assertTrue(
                    "unknown-epoch marker repaired/cleaned after closure",
                    SharedPrefsCancelMarkerJournal(context).snapshot().isEmpty(),
                )
            } finally {
                runCatching { h.db.close() }
            }
        }
        // Unknown epoch with no task facts must be isolated diagnostically, never resurrected/deleted.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val seed = AppDatabase(context)
            seed.clearAllData()
            val prefs = context.getSharedPreferences(SharedPrefsCancelMarkerJournal.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString("cancel_marker:r_h1705_orphan", "{broken")
                .commit()
            seed.close()
            val h = harness()
            try {
                assertNull("unknown orphan marker must not block ordinary recovery",
                    h.taskEngine.startupRecoveryUnavailable())
                assertNull("must not resurrect a stale placeholder", h.db.getTask("r_h1705_orphan"))
                val raw = SharedPrefsCancelMarkerJournal(context).snapshot()
                assertTrue("unknown marker stays in journal", raw.any {
                    it.taskId == "r_h1705_orphan" && it.epochUnknown
                })
                val issues = h.taskEngine.cancelJournalRecoveryIssues()
                assertTrue("diagnostic must name unknown epoch: $issues", issues.any {
                    it.contains("代次未知") && it.contains("r_h1705_orphan")
                })
                assertTrue("explicit cleanup removes diagnostic marker",
                    h.taskEngine.clearUnassociatedCancelMarkers())
                assertTrue(SharedPrefsCancelMarkerJournal(context).snapshot().isEmpty())
                assertTrue(h.taskEngine.cancelJournalRecoveryIssues().isEmpty())
            } finally {
                runCatching { h.db.close() }
            }
        }
    }

    // ------------------------------------------------------------------
    // H17-06/H17-07: lock order + live append/idle submit guards
    // ------------------------------------------------------------------

    @Test
    fun h1706WebLiveStopDoesNotDeadlockAgainstReplacementAdmission() {
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseA = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                if (!releaseA.await(5, TimeUnit.SECONDS)) error("provider A timeout")
                finishDecision("A 完成")
            }))
            val h = harness(provider)
            try {
                val tracker = LiveSessionTracker(h.db)
                tracker.attachDataClearBarrier(h.taskEngine)
                val classifier = LiveInstructionClassifier(
                    object : ProviderFactory(h.secure) {
                        override fun create(settings: AppSettings): ModelProvider = NewIntentProvider()
                    },
                    h.settings,
                )
                val session = WebLiveSession(
                    taskEngine = h.taskEngine,
                    recordingController = RecordingController(SegmentSink {}),
                    confirmationManager = h.confirmation,
                    classifier = classifier,
                    liveSessionTracker = tracker,
                )
                assertTrue(session.start().ok)
                submitInBackground("submit-h1706") { h.taskEngine.submit("长任务", TaskSource.WEB) }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                val releasedWait = AtomicBoolean(false)
                h.taskEngine.insideReplaceWaitHook = {
                    if (releasedWait.compareAndSet(false, true)) releaseA.countDown()
                }
                val admissionPaused = CountDownLatch(1)
                val releaseAdmission = CountDownLatch(1)
                h.taskEngine.beforeAdmissionExtraGuardHook = {
                    admissionPaused.countDown()
                    if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("admission pause timeout")
                }
                val routeResult = AtomicReference<LiveSubmitResult?>()
                val routeThread = Thread({
                    routeResult.set(session.submitText("打开设置"))
                }, "route-h1706").apply { isDaemon = true; start() }
                assertTrue("replacement admission must reach live guard", admissionPaused.await(3, TimeUnit.SECONDS))
                val stopResult = AtomicReference<LiveStopResult?>()
                val stopThread = Thread({
                    stopResult.set(session.stop())
                }, "stop-h1706").apply { isDaemon = true; start() }
                waitUntil(3_000L) { !session.active() }
                Thread.sleep(50)
                releaseAdmission.countDown()
                routeThread.join(4_000)
                stopThread.join(4_000)
                assertFalse("replacement must not deadlock", routeThread.isAlive)
                assertFalse("web stop must not deadlock", stopThread.isAlive)
                val route = routeResult.get()
                assertTrue("old session instruction must reject: $route", route?.action == "rejected")
                val stop = stopResult.get() ?: error("stop result missing")
                assertTrue("web stop must succeed: $stop", stop.ok)
                assertNull(
                    "rejected old-session instruction must not create a task row",
                    h.db.listTasks().firstOrNull { it.instruction == "打开设置" },
                )
            } finally {
                releaseA.countDown()
                h.taskEngine.beforeAdmissionExtraGuardHook = null
                h.taskEngine.insideReplaceWaitHook = null
                runCatching { h.db.close() }
            }
        }
        // Clear interleaving: clear freeze must reject the replacement instead of deadlocking.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseA = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                if (!releaseA.await(5, TimeUnit.SECONDS)) error("provider clear timeout")
                finishDecision("A 完成")
            }))
            val h = harness(provider)
            try {
                val tracker = LiveSessionTracker(h.db)
                tracker.attachDataClearBarrier(h.taskEngine)
                val classifier = LiveInstructionClassifier(
                    object : ProviderFactory(h.secure) {
                        override fun create(settings: AppSettings): ModelProvider = NewIntentProvider()
                    },
                    h.settings,
                )
                val session = WebLiveSession(
                    taskEngine = h.taskEngine,
                    recordingController = RecordingController(SegmentSink {}),
                    confirmationManager = h.confirmation,
                    classifier = classifier,
                    liveSessionTracker = tracker,
                )
                assertTrue(session.start().ok)
                submitInBackground("submit-h1706-clear") { h.taskEngine.submit("长任务", TaskSource.WEB) }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                val releasedWait = AtomicBoolean(false)
                h.taskEngine.insideReplaceWaitHook = {
                    if (releasedWait.compareAndSet(false, true)) releaseA.countDown()
                }
                val admissionPaused = CountDownLatch(1)
                val releaseAdmission = CountDownLatch(1)
                h.taskEngine.beforeAdmissionExtraGuardHook = {
                    admissionPaused.countDown()
                    if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("clear admission pause timeout")
                }
                val routeResult = AtomicReference<LiveSubmitResult?>()
                val routeThread = Thread({
                    routeResult.set(session.submitText("打开设置"))
                }, "route-h1706-clear").apply { isDaemon = true; start() }
                assertTrue(admissionPaused.await(3, TimeUnit.SECONDS))
                val clearReceipt = AtomicReference<DataClearReceipt?>()
                val clearThread = Thread({
                    clearReceipt.set(h.taskEngine.resetAfterDataCleared())
                }, "clear-h1706").apply { isDaemon = true; start() }
                Thread.sleep(60)
                releaseAdmission.countDown()
                routeThread.join(4_000)
                clearThread.join(4_000)
                assertFalse("route must not deadlock on clear", routeThread.isAlive)
                assertFalse("clear must not deadlock", clearThread.isAlive)
                assertTrue("clear must succeed: ${clearReceipt.get()}", clearReceipt.get()?.cleared == true)
                val route = routeResult.get() ?: error("route result missing")
                assertEquals("rejected", route.action)
            } finally {
                releaseA.countDown()
                h.taskEngine.beforeAdmissionExtraGuardHook = null
                h.taskEngine.insideReplaceWaitHook = null
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun h1707LiveAppendAndIdleSubmitsRejectAcrossClearAndSessionEnd() {
        // Append during clear window must not borrow the advanced clear epoch.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseProvider = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                if (!releaseProvider.await(5, TimeUnit.SECONDS)) error("provider timeout")
                finishDecision("不应执行")
            }))
            val h = harness(provider)
            var appendThread: Thread? = null
            try {
                submitInBackground("submit-h1707-append") {
                    h.taskEngine.submit("长任务追加目标", TaskSource.WEB)
                }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                val active = h.taskEngine.current.value ?: error("active missing")
                val router = LiveInstructionRouter(h.taskEngine, null)
                val appendPaused = CountDownLatch(1)
                val releaseAppend = CountDownLatch(1)
                val appendOnce = AtomicBoolean(false)
                h.taskEngine.insideAppendCommitHook = {
                    if (appendOnce.compareAndSet(false, true)) {
                        appendPaused.countDown()
                        if (!releaseAppend.await(5, TimeUnit.SECONDS)) error("append pause timeout")
                    }
                }
                val routeResult = AtomicReference<LiveRouteResult?>()
                appendThread = Thread({
                    routeResult.set(
                        runBlocking {
                            router.routeActive(
                                active = active,
                                text = "继续当前任务",
                                source = TaskSource.WEB,
                            )
                        }
                    )
                }, "append-h1707").apply { isDaemon = true; start() }
                assertTrue("append must pause before commit lock", appendPaused.await(3, TimeUnit.SECONDS))
                val clearReceipt = h.taskEngine.resetAfterDataCleared()
                assertTrue(clearReceipt.cleared)
                releaseAppend.countDown()
                appendThread.join(5_000)
                assertFalse(appendThread.isAlive)
                val result = routeResult.get()
                assertTrue("old-generation append must be rejected: $result", result is LiveRouteResult.Error)
                assertTrue("rejection must explain clear: $result",
                    (result as LiveRouteResult.Error).message.contains("数据已清除"))
                assertTrue("no task row may be recreated", h.db.listTasks().isEmpty())
                assertFalse(h.taskEngine.isBusy)
            } finally {
                h.taskEngine.insideAppendCommitHook = null
                releaseProvider.countDown()
                appendThread?.join(2_000)
                runCatching { h.db.close() }
            }
        }

        // Web idle submit paused then session ended must reject without writes/execution.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
            var submitThread: Thread? = null
            try {
                val session = WebLiveSession(
                    taskEngine = h.taskEngine,
                    recordingController = RecordingController(SegmentSink {}),
                    confirmationManager = h.confirmation,
                )
                assertTrue(session.start().ok)
                val paused = CountDownLatch(1)
                val release = CountDownLatch(1)
                h.taskEngine.beforeAdmissionPersistHook = {
                    if (Thread.currentThread().name == "web-idle-h1707") {
                        paused.countDown()
                        if (!release.await(5, TimeUnit.SECONDS)) error("web idle pause timeout")
                    }
                }
                val resultRef = AtomicReference<LiveSubmitResult?>()
                submitThread = Thread({
                    resultRef.set(session.submitText("打开设置"))
                }, "web-idle-h1707").apply { isDaemon = true; start() }
                assertTrue(paused.await(3, TimeUnit.SECONDS))
                val stopped = session.stop()
                assertTrue("session stop must succeed even with paused idle submit", stopped.ok)
                release.countDown()
                submitThread.join(5_000)
                assertFalse(submitThread.isAlive)
                val result = resultRef.get() ?: error("web idle result missing")
                assertEquals("rejected", result.action)
                assertTrue("rejection must mention session end: ${result.message}",
                    result.message.contains("实时指令"))
                assertTrue(h.db.listTasks().isEmpty())
                assertTrue(h.db.loadMcpIdempotencyRecords().isEmpty())
                assertEquals(0, h.provider.decideCalls.get())
                assertFalse(h.taskEngine.isBusy)
            } finally {
                h.taskEngine.beforeAdmissionPersistHook = null
                submitThread?.join(2_000)
                runCatching { h.db.close() }
            }
        }

        // Voice idle submit paused then live session cleared must reject without writes/execution.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
            var submitThread: Thread? = null
            try {
                val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
                voice.prepareLiveSessionForTest()
                val paused = CountDownLatch(1)
                val release = CountDownLatch(1)
                h.taskEngine.beforeAdmissionPersistHook = {
                    if (Thread.currentThread().name == "voice-idle-h1707") {
                        paused.countDown()
                        if (!release.await(5, TimeUnit.SECONDS)) error("voice idle pause timeout")
                    }
                }
                submitThread = Thread({
                    runCatching { voice.handleFinal("打开设置") }
                }, "voice-idle-h1707").apply { isDaemon = true; start() }
                assertTrue(paused.await(3, TimeUnit.SECONDS))
                voice.resetAfterDataCleared()
                release.countDown()
                submitThread.join(5_000)
                assertFalse(submitThread.isAlive)
                assertTrue(h.db.listTasks().isEmpty())
                assertTrue(h.db.loadMcpIdempotencyRecords().isEmpty())
                assertEquals(0, h.provider.decideCalls.get())
                assertFalse(h.taskEngine.isBusy)
                assertFalse("no failed gate may remain held", h.gate.isHeld())
            } finally {
                h.taskEngine.beforeAdmissionPersistHook = null
                submitThread?.join(2_000)
                runCatching { h.db.close() }
            }
        }
    }

    // ------------------------------------------------------------------
    // M17-02/M17-03/M17-04: completion fact, identity chain, concurrent stop
    // ------------------------------------------------------------------

    @Test
    fun m1702ExistingCancelledRowCompensationFailureKeepsMarkerAndRepairsAliasAcrossRestart() {
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val now = System.currentTimeMillis()
            val backing = SharedPrefsCancelMarkerJournal(context)
            val db = AppDatabase(context)
            db.saveTask(
                TaskRecord(
                    id = "r_m1702",
                    source = TaskSource.MCP.wire,
                    instruction = "已有取消行",
                    status = TaskStatus.CANCELLED,
                    cancelReason = "mcp_stop",
                    createdAt = 1L,
                    startedAt = 1L,
                    finishedAt = 2L,
                    resultSummary = "你已终止",
                )
            )
            db.saveMcpIdempotencyRecord(
                McpIdempotencyRecord(
                    key = "K_m1702",
                    taskId = "t_m1702",
                    internalId = "r_m1702",
                    createdAt = now,
                    expiresAt = now + 24 * 3600_000L,
                )
            )
            backing.put(
                DurableCancelMarker(
                    taskId = "r_m1702",
                    source = "mcp_stop",
                    externalId = "t_m1702",
                    dataEpoch = 0L,
                )
            )
            db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_comp_m1702 BEFORE INSERT ON task_compensations " +
                    "BEGIN SELECT RAISE(ABORT, 'compensation intent failed'); END",
            )
            db.close()
            val h = harness(database = AppDatabase(context), cancelMarkerJournal = backing)
            val failed = h.taskEngine.statusFor("t_m1702")
                ?: error("fail-closed compensation status missing")
            assertEquals("failed", failed.status)
            assertEquals("mcp_stop", failed.cancelReason)
            assertTrue(failed.compensationPending)
            assertFalse(failed.terminal)
            assertTrue("marker must stay while compensation intent failed",
                backing.snapshot().any { it.taskId == "r_m1702" && it.externalId == "t_m1702" })
            assertNull("alias must not be fabricated before completion",
                h.db.getMcpTaskInternalId("t_m1702"))
            h.db.close()

            val h2 = harness(database = AppDatabase(context), cancelMarkerJournal = backing)
            try {
                val stillPending = h2.taskEngine.statusFor("t_m1702")
                    ?: error("restart fail-closed status missing")
                assertEquals("failed", stillPending.status)
                assertTrue(stillPending.compensationPending)
                assertFalse(stillPending.terminal)
                assertTrue("marker must survive crash while intent still fails",
                    backing.snapshot().any { it.taskId == "r_m1702" })
                assertNull("alias still missing until compensation resumes",
                    h2.db.getMcpTaskInternalId("t_m1702"))
                h2.db.writableDatabase.execSQL("DROP TRIGGER fail_comp_m1702")
                waitUntil(5_000L) { h2.taskEngine.statusFor("t_m1702")?.status == "cancelled" }
                val done = h2.taskEngine.statusFor("t_m1702") ?: error("final status missing")
                assertEquals("cancelled", done.status)
                assertEquals("mcp_stop", done.cancelReason)
                assertTrue(done.terminal)
                assertEquals("r_m1702", h2.db.getMcpTaskInternalId("t_m1702"))
                assertTrue("marker cleared only after full closure", backing.snapshot().isEmpty())
                assertNull("idempotency binding cleared during completion",
                    h2.db.loadMcpIdempotencyRecords().single { it.key == "K_m1702" }.internalId)
            } finally {
                runCatching { h2.db.close() }
            }
        }

        // Idempotency read exception must preserve marker/failure semantics instead of becoming null.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val now = System.currentTimeMillis()
            val backing = SharedPrefsCancelMarkerJournal(context)
            val db = AppDatabase(context)
            db.saveTask(
                TaskRecord(
                    id = "r_m1702_ro",
                    source = TaskSource.MCP.wire,
                    instruction = "幂等读取失败取消行",
                    status = TaskStatus.CANCELLED,
                    cancelReason = "mcp_stop",
                    createdAt = 1L,
                    startedAt = 1L,
                    finishedAt = 2L,
                    resultSummary = "你已终止",
                )
            )
            db.saveMcpIdempotencyRecord(
                McpIdempotencyRecord(
                    key = "K_m1702_ro",
                    taskId = "t_m1702_ro",
                    internalId = "r_m1702_ro",
                    createdAt = now,
                    expiresAt = now + 24 * 3600_000L,
                )
            )
            backing.put(
                DurableCancelMarker(
                    taskId = "r_m1702_ro",
                    source = "mcp_stop",
                    externalId = "t_m1702_ro",
                    dataEpoch = 0L,
                )
            )
            db.writableDatabase.execSQL("ALTER TABLE mcp_idempotency RENAME TO mcp_idempotency_offline_m1702")
            db.close()
            val h = harness(database = AppDatabase(context), cancelMarkerJournal = backing)
            try {
                assertNotNull("idempotency read failure must keep recovery fail-closed",
                    h.taskEngine.startupRecoveryUnavailable())
                assertTrue("marker must be retained on idempotency read failure",
                    backing.snapshot().any { it.taskId == "r_m1702_ro" })
                assertNull("alias not fabricated while idempotency unreadable",
                    h.db.getMcpTaskInternalId("t_m1702_ro"))
                h.db.writableDatabase.execSQL(
                    "ALTER TABLE mcp_idempotency_offline_m1702 RENAME TO mcp_idempotency",
                )
                assertNull("recovered idempotency table unblocks retry",
                    h.taskEngine.startupRecoveryUnavailable())
                waitUntil(5_000L) { h.taskEngine.statusFor("t_m1702_ro")?.status == "cancelled" }
                assertEquals("r_m1702_ro", h.db.getMcpTaskInternalId("t_m1702_ro"))
                assertTrue(backing.snapshot().isEmpty())
                assertNull(h.db.loadMcpIdempotencyRecords().single { it.key == "K_m1702_ro" }.internalId)
            } finally {
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun m1703ExplicitStartingCommittedCancelTargetsInternalIdentity() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val releaseBlocker = CountDownLatch(1)
        val provider = ScriptedProvider(listOf({
            if (!releaseBlocker.await(5, TimeUnit.SECONDS)) error("blocker timeout")
            finishDecision("阻塞完成")
        }))
        val h = harness(provider)
        var cancelThread: Thread? = null
        try {
            installConfirmTapElement()
            val wf = workflowConfirmTap("wf_m1703_a", "流程A")
            h.db.saveWorkflow(wf)
            submitInBackground("submit-m1703-blocker") {
                h.taskEngine.submit("阻塞任务", TaskSource.WEB)
            }
            waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
            val queued = h.taskEngine.submitMcp(
                instruction = "执行 ${wf.name}",
                queueIfBusy = true,
                preferredTaskId = "t_m1703_a",
            )
            assertTrue("automation A must queue behind blocker: $queued", queued is McpSubmitResult.Queued)

            val cancelPaused = CountDownLatch(1)
            val releaseCancel = CountDownLatch(1)
            h.taskEngine.afterCancelResolveAliasHook = {
                if (Thread.currentThread().name == "cancel-m1703") {
                    cancelPaused.countDown()
                    if (!releaseCancel.await(5, TimeUnit.SECONDS)) error("cancel resolve timeout")
                }
            }
            val cancelRef = AtomicReference<TaskCancelReceipt?>()
            cancelThread = Thread({
                cancelRef.set(h.taskEngine.cancelTaskByIdWithReceipt("t_m1703_a", "mcp_stop"))
            }, "cancel-m1703").apply { isDaemon = true; start() }
            assertTrue(cancelPaused.await(3, TimeUnit.SECONDS))

            val completePaused = CountDownLatch(1)
            val releaseComplete = CountDownLatch(1)
            val completeOnce = AtomicBoolean(false)
            h.taskEngine.beforeCompleteStartHook = {
                if (completeOnce.compareAndSet(false, true)) {
                    completePaused.countDown()
                    if (!releaseComplete.await(5, TimeUnit.SECONDS)) error("completeStart pause timeout")
                }
            }
            releaseBlocker.countDown()
            waitUntil(5_000L) {
                val c = h.taskEngine.current.value
                c != null && c.workflowId == wf.id && c.isActive
            }
            assertTrue("STARTING ticket must pause before completeStart", completePaused.await(3, TimeUnit.SECONDS))
            val internalId = h.db.getMcpTaskInternalId("t_m1703_a")
                ?: error("automation alias must be written at admission")
            releaseCancel.countDown()
            cancelThread.join(5_000)
            assertFalse("cancel thread must finish", cancelThread.isAlive)
            val receipt = cancelRef.get() ?: error("cancel receipt missing")
            assertTrue(
                "explicit cancel must not miss committed ticket: $receipt",
                receipt.status != TaskCancelStatus.NOT_FOUND,
            )
            releaseComplete.countDown()
            waitUntil(5_000L) { h.taskEngine.statusFor("t_m1703_a")?.terminal == true }
            val settled = h.taskEngine.statusFor("t_m1703_a") ?: error("A status missing")
            assertEquals("cancelled", settled.status)
            assertEquals("mcp_stop", settled.cancelReason)
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(internalId)?.status)
            assertEquals("mcp_stop", h.db.getTask(internalId)?.cancelReason)
        } finally {
            h.taskEngine.afterCancelResolveAliasHook = null
            h.taskEngine.beforeCompleteStartHook = null
            releaseBlocker.countDown()
            cancelThread?.join(2_000)
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1703OmittedCancelFrozenQueueHeadDoesNotCancelSuccessor() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val releaseA = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val provider = ScriptedProvider(listOf(
            {
                if (!releaseA.await(5, TimeUnit.SECONDS)) error("A timeout")
                finishDecision("A 完成")
            },
            {
                if (!releaseB.await(5, TimeUnit.SECONDS)) error("B timeout")
                finishDecision("B 完成")
            },
        ))
        val h = harness(provider)
        var cancelThread: Thread? = null
        var drainThread: Thread? = null
        try {
            assertTrue(h.gate.tryAcquire("blocker-m1703"))
            val qA = h.taskEngine.submitMcp("A任务", queueIfBusy = true, preferredTaskId = "t_m1703_qA")
            val qB = h.taskEngine.submitMcp("B任务", queueIfBusy = true, preferredTaskId = "t_m1703_qB")
            assertTrue("A must queue: $qA", qA is McpSubmitResult.Queued)
            assertTrue("B must queue: $qB", qB is McpSubmitResult.Queued)
            val takePaused = CountDownLatch(1)
            val releaseTake = CountDownLatch(1)
            val takeOnce = AtomicBoolean(false)
            h.taskEngine.afterQueueTakeHook = {
                if (takeOnce.compareAndSet(false, true)) {
                    takePaused.countDown()
                    if (!releaseTake.await(5, TimeUnit.SECONDS)) error("queue take pause timeout")
                }
            }
            drainThread = Thread({
                h.gate.release("blocker-m1703")
            }, "drain-m1703").apply { isDaemon = true; start() }
            assertTrue("queue take must pause with STARTING head A", takePaused.await(3, TimeUnit.SECONDS))

            val omittedPaused = CountDownLatch(1)
            val releaseOmitted = CountDownLatch(1)
            h.taskEngine.afterOmittedCancelTargetResolveHook = {
                if (Thread.currentThread().name == "cancel-m1703-omitted") {
                    omittedPaused.countDown()
                    if (!releaseOmitted.await(5, TimeUnit.SECONDS)) error("omitted resolve pause timeout")
                }
            }
            val cancelRef = AtomicReference<TaskCancelReceipt?>()
            cancelThread = Thread({
                cancelRef.set(h.taskEngine.cancelTaskByIdWithReceipt(null, "mcp_stop"))
            }, "cancel-m1703-omitted").apply { isDaemon = true; start() }
            assertTrue("omitted cancel must freeze STARTING head A", omittedPaused.await(3, TimeUnit.SECONDS))

            releaseTake.countDown()
            waitUntil(5_000L) { h.taskEngine.current.value?.id == "t_m1703_qA" }
            releaseA.countDown()
            waitUntil(5_000L) {
                val c = h.taskEngine.current.value
                c != null && c.id == "t_m1703_qB" && c.isActive
            }
            releaseOmitted.countDown()
            cancelThread.join(5_000)
            assertFalse("omitted cancel thread must finish", cancelThread.isAlive)
            val receipt = cancelRef.get() ?: error("omitted receipt missing")
            assertTrue(
                "frozen target A must not report cancelling successor B: $receipt",
                receipt.status != TaskCancelStatus.CANCELLED,
            )
            val activeB = h.taskEngine.current.value ?: error("B must remain active")
            assertEquals("t_m1703_qB", activeB.id)
            assertTrue("B must remain running", activeB.isActive)
            assertFalse(h.db.getTask("t_m1703_qB")?.status == TaskStatus.CANCELLED)
            releaseB.countDown()
            waitUntil(5_000L) { h.taskEngine.statusFor("t_m1703_qB")?.terminal == true }
            val doneB = h.taskEngine.statusFor("t_m1703_qB") ?: error("B final status missing")
            assertTrue("B must finish normally: $doneB",
                doneB.status == "succeeded" || doneB.status == "done_unverified")
        } finally {
            h.taskEngine.afterQueueTakeHook = null
            h.taskEngine.afterOmittedCancelTargetResolveHook = null
            releaseA.countDown()
            releaseB.countDown()
            cancelThread?.join(2_000)
            drainThread?.join(2_000)
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1704ConcurrentStopTaskReturnsInProgressWithoutBlockingOrRepeatingPersistence() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val releaseTask = CountDownLatch(1)
        val provider = ScriptedProvider(listOf({
            if (!releaseTask.await(5, TimeUnit.SECONDS)) error("task timeout")
            finishDecision("不应执行")
        }))
        val h = harness(provider)
        var firstThread: Thread? = null
        val release = CountDownLatch(1)
        var submitThread: Thread? = null
        try {
            submitThread = submitInBackground("submit-m1704") {
                h.taskEngine.submitMcp(
                    instruction = "并发停止任务",
                    queueIfBusy = false,
                    preferredTaskId = "t_m1704",
                )
            }
                waitUntil(3_000L) {
                    val c = h.taskEngine.current.value
                    c != null && c.id == "t_m1704" && c.isActive
                }
                val paused = CountDownLatch(1)
            val persistHookCalls = AtomicInteger(0)
            h.taskEngine.beforeActiveCancelPersistHook = {
                persistHookCalls.incrementAndGet()
                if (Thread.currentThread().name == "stop-first-m1704") {
                    paused.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) error("first stop pause timeout")
                }
            }
            val firstReceipt = AtomicReference<String?>()
            firstThread = Thread({
                firstReceipt.set(h.mcpServer.stopTaskForTest("t_m1704"))
            }, "stop-first-m1704").apply { isDaemon = true; start() }
            assertTrue("first stop_task must pause in persistence", paused.await(3, TimeUnit.SECONDS))

            val startedAt = System.currentTimeMillis()
            val second = mcpPayload(h.mcpServer.stopTaskForTest("t_m1704"))
            val elapsed = System.currentTimeMillis() - startedAt
            assertTrue("second stop_task must return promptly, elapsed=${elapsed}ms", elapsed < 1_500L)
            assertEquals("false", second["terminal"]?.jsonPrimitive?.contentOrNull)
            assertTrue(
                "second stop_task must report non-terminal in-progress: $second",
                second["status"]?.jsonPrimitive?.contentOrNull != "cancelled",
            )
            assertEquals("second stop_task must not repeat persistence", 1, persistHookCalls.get())

            release.countDown()
            firstThread.join(5_000)
            assertFalse(firstThread.isAlive)
            releaseTask.countDown()
            waitUntil(5_000L) { h.taskEngine.statusFor("t_m1704")?.terminal == true }
            val finalStatus = h.taskEngine.statusFor("t_m1704") ?: error("final status missing")
            assertEquals("cancelled", finalStatus.status)
        } finally {
            h.taskEngine.beforeActiveCancelPersistHook = null
            releaseTask.countDown()
            release.countDown()
            firstThread?.join(2_000)
            submitThread?.join(2_000)
            runCatching { h.db.close() }
        }
    }

    // ------------------------------------------------------------------
    // M17-05: structured cancellation receipts across terminal/voice/notification/Web paths
    // ------------------------------------------------------------------

    @Test
    fun m1705RepeatedCancelKeepsFailureProtectionAndOriginalReason() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val releaseTask = CountDownLatch(1)
        val provider = ScriptedProvider(listOf({
            if (!releaseTask.await(5, TimeUnit.SECONDS)) error("task timeout")
            finishDecision("不应执行")
        }))
        val backing = SharedPrefsCancelMarkerJournal(context)
        val failPut = AtomicBoolean(true)
        val journal = failingJournal(backing, failPut, AtomicBoolean(false))
        val h = harness(provider, cancelMarkerJournal = journal)
        var submitThread: Thread? = null
        try {
            submitThread = submitInBackground("submit-m1705-fail") {
                h.taskEngine.submitMcp(
                    instruction = "取消失败优先任务",
                    queueIfBusy = false,
                    preferredTaskId = "t_m1705_fail",
                )
            }
            waitUntil(3_000L) {
                val c = h.taskEngine.current.value
                c != null && c.id == "t_m1705_fail" && c.isActive
            }
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_task_update_m1705a BEFORE UPDATE ON tasks " +
                    "BEGIN SELECT RAISE(ABORT, 'update failed'); END",
            )
            val first = h.taskEngine.cancelTaskByIdWithReceipt("t_m1705_fail", "voice_stop")
            assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, first.status)
            releaseTask.countDown()
            waitUntil(3_000L) { h.taskEngine.current.value?.status == TaskStatus.CANCELLED }
            waitUntil(5_000L) { h.taskEngine.statusFor("t_m1705_fail")?.status == "failed" }

            val repeated = h.taskEngine.cancelTaskByIdWithReceipt("t_m1705_fail", "mcp_stop")
            assertEquals("existing failure protection must win over memory CANCELLED",
                TaskCancelStatus.PERSISTENCE_PENDING, repeated.status)
            assertFalse(repeated.accepted)
            assertTrue(repeated.retryable)
            assertEquals("voice_stop", repeated.cancelReason)
            assertEquals("persistence_unavailable", repeated.errorCode)
            val repeatedWithReceipt = h.taskEngine.cancelWithReceipt("app_stop")
            assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, repeatedWithReceipt.status)
            assertEquals("voice_stop", repeatedWithReceipt.cancelReason)
            assertFalse(repeatedWithReceipt.terminal)
        } finally {
            failPut.set(false)
            releaseTask.countDown()
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_update_m1705a") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1705VoiceRetryStaysBoundToFailedTaskAndTerminalClearsPill() {
        // Retry after failure must target original A; a newly started B must stay untouched.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseA = CountDownLatch(1)
            val releaseB = CountDownLatch(1)
            val provider = ScriptedProvider(listOf(
                {
                    if (!releaseA.await(5, TimeUnit.SECONDS)) error("A timeout")
                    finishDecision("A 完成")
                },
                {
                    if (!releaseB.await(5, TimeUnit.SECONDS)) error("B timeout")
                    finishDecision("B 完成")
                },
            ))
            val backing = SharedPrefsCancelMarkerJournal(context)
            val failPut = AtomicBoolean(true)
            val journal = failingJournal(backing, failPut, AtomicBoolean(false))
            val h = harness(provider, cancelMarkerJournal = journal)
            val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
            var submitAThread: Thread? = null
            var submitBThread: Thread? = null
            try {
                submitAThread = submitInBackground("submit-m1705-a") {
                    h.taskEngine.submit(
                        "语音任务A",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("语音任务A", "instruction"),
                    )
                }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                val idA = h.taskEngine.current.value?.id ?: error("A id missing")
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_task_update_m1705b BEFORE UPDATE ON tasks " +
                        "BEGIN SELECT RAISE(ABORT, 'update failed'); END",
                )
                voice.stopTaskFromUi("app_stop")
                val pendingUi = voice.state.value
                assertEquals("persistence_pending", pendingUi.cancelState)
                assertEquals(idA, pendingUi.lastCancelReceipt?.taskId)
                assertFalse(pendingUi.ended)
                releaseA.countDown()
                waitUntil(3_000L) { h.taskEngine.current.value?.status == TaskStatus.CANCELLED }
                waitUntil(5_000L) { h.taskEngine.statusFor(idA)?.status == "failed" }
                waitUntil(3_000L) { !h.gate.isHeld() }

                submitBThread = submitInBackground("submit-m1705-b") {
                    h.taskEngine.submit(
                        "语音任务B",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("语音任务B", "instruction"),
                    )
                }
                waitUntil(3_000L) {
                    val c = h.taskEngine.current.value
                    c != null && c.id != idA && c.isActive
                }
                val idB = h.taskEngine.current.value?.id ?: error("B id missing")

                h.db.writableDatabase.execSQL("DROP TRIGGER fail_task_update_m1705b")
                failPut.set(false)
                voice.stopTaskFromUi("app_stop")
                val activeNow = h.taskEngine.current.value
                assertEquals("retry must not target new task B", idB, activeNow?.id)
                assertTrue("retry must not cancel B", activeNow?.isActive == true)
                assertFalse(h.db.getTask(idB)?.status == TaskStatus.CANCELLED)
                waitUntil(5_000L) { h.taskEngine.statusFor(idA)?.terminal == true }
                assertEquals("cancelled", h.taskEngine.statusFor(idA)?.status)
                releaseB.countDown()
                waitUntil(5_000L) { h.taskEngine.statusFor(idB)?.terminal == true }
                assertTrue(h.taskEngine.statusFor(idB)?.status in listOf("succeeded", "done_unverified"))
            } finally {
                failPut.set(false)
                releaseA.countDown()
                releaseB.countDown()
                submitAThread?.join(2_000)
                submitBThread?.join(2_000)
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_update_m1705b") }
                runCatching { h.db.close() }
            }
        }

        // REQUESTED -> real terminal must close the "正在终止" pill; new instruction clears it too.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseA = CountDownLatch(1)
            val provider = ScriptedProvider(listOf(
                {
                    if (!releaseA.await(5, TimeUnit.SECONDS)) error("A timeout")
                    finishDecision("A 完成")
                },
                { finishDecision("新指令完成") },
            ))
            val h = harness(provider)
            val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
            var submitThread: Thread? = null
            try {
                voice.prepareLiveSessionForTest()
                submitThread = submitInBackground("submit-m1705-pill") {
                    h.taskEngine.submit(
                        "实时长任务",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("实时长任务", "instruction"),
                    )
                }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                val idA = h.taskEngine.current.value?.id ?: error("A id missing")
                val finalizePaused = CountDownLatch(1)
                val releaseFinalize = CountDownLatch(1)
                val pauseOnce = AtomicBoolean(false)
                h.taskEngine.beforeFinalizePublishHook = {
                    if (pauseOnce.compareAndSet(false, true)) {
                        finalizePaused.countDown()
                        if (!releaseFinalize.await(5, TimeUnit.SECONDS)) error("finalize pause timeout")
                    }
                }
                voice.stopTaskFromUi("app_stop")
                assertEquals("requested", voice.state.value.cancelState)
                releaseA.countDown()
                assertTrue("finalize must pause before publish", finalizePaused.await(3, TimeUnit.SECONDS))
                voice.updateTaskBackedStatus()
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                assertEquals("requested", voice.state.value.cancelState)
                releaseFinalize.countDown()
                waitUntil(5_000L) { h.taskEngine.statusFor(idA)?.terminal == true }
                voice.updateTaskBackedStatus()
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                val settled = voice.state.value
                assertEquals("cancelled", settled.cancelState)
                assertTrue(settled.ended)
                assertTrue("pill label must settle: ${settled.statusLabel}",
                    settled.statusLabel.contains("已终止"))
                // New instruction starts and clears the stale cancel state.
                voice.handleFinal("新任务")
                val afterNew = voice.state.value
                assertNull("new instruction must clear requested/cancelled state", afterNew.cancelState)
                assertFalse(afterNew.ended)
                assertFalse(afterNew.statusLabel.contains("正在终止"))
                assertEquals("正在执行", afterNew.statusLabel)
            } finally {
                h.taskEngine.beforeFinalizePublishHook = null
                releaseA.countDown()
                submitThread?.join(2_000)
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun m1705NotificationStopUsesFrozenTargetAndWebLiveKeepsRequestedNonTerminal() {
        // Notification action frozen target A must not cancel successor B.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseA = CountDownLatch(1)
            val releaseB = CountDownLatch(1)
            val provider = ScriptedProvider(listOf(
                {
                    if (!releaseA.await(5, TimeUnit.SECONDS)) error("A timeout")
                    finishDecision("A 完成")
                },
                {
                    if (!releaseB.await(5, TimeUnit.SECONDS)) error("B timeout")
                    finishDecision("B 完成")
                },
            ))
            val h = harness(provider)
            val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
            var notifyThread: Thread? = null
            var submitAThread: Thread? = null
            var submitBThread: Thread? = null
            try {
                submitAThread = submitInBackground("submit-m1705-notify-a") {
                    h.taskEngine.submit(
                        "通知任务A",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("通知任务A", "instruction"),
                    )
                }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                val idA = h.taskEngine.current.value?.id ?: error("通知 A id missing")
                val hookPaused = CountDownLatch(1)
                val releaseHook = CountDownLatch(1)
                voice.beforeStopLiveByNotificationHook = {
                    hookPaused.countDown()
                    if (!releaseHook.await(5, TimeUnit.SECONDS)) error("notification hook timeout")
                }
                notifyThread = Thread({
                    dev.droidcue.app.service.ControlReceiver().handleVoiceStopAction(
                        voice, h.taskEngine, h.runner,
                    )
                }, "notify-m1705").apply { isDaemon = true; start() }
                assertTrue(hookPaused.await(3, TimeUnit.SECONDS))
                releaseA.countDown()
                waitUntil(3_000L) { !h.gate.isHeld() && h.taskEngine.current.value?.isActive != true }
                submitBThread = submitInBackground("submit-m1705-notify-b") {
                    h.taskEngine.submit(
                        "通知任务B",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("通知任务B", "instruction"),
                    )
                }
                waitUntil(3_000L) {
                    val c = h.taskEngine.current.value
                    c != null && c.id != idA && c.isActive
                }
                val idB = h.taskEngine.current.value?.id ?: error("通知 B id missing")
                releaseHook.countDown()
                notifyThread.join(5_000)
                assertFalse("notification thread must finish", notifyThread.isAlive)
                val activeB = h.taskEngine.current.value ?: error("B missing")
                assertEquals(idB, activeB.id)
                assertTrue("notification must not cancel successor B", activeB.isActive)
                releaseB.countDown()
                waitUntil(5_000L) { h.taskEngine.statusFor(idB)?.terminal == true }
                assertTrue(h.taskEngine.statusFor(idB)?.status in listOf("succeeded", "done_unverified"))
            } finally {
                voice.beforeStopLiveByNotificationHook = null
                releaseA.countDown()
                releaseB.countDown()
                notifyThread?.join(2_000)
                submitAThread?.join(2_000)
                submitBThread?.join(2_000)
                runCatching { h.db.close() }
            }
        }

        // Web Live exit with REQUESTED must not report cancelledTask/terminated text early.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseTask = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                if (!releaseTask.await(5, TimeUnit.SECONDS)) error("web task timeout")
                finishDecision("不应执行")
            }))
            val h = harness(provider)
            try {
                val session = WebLiveSession(
                    taskEngine = h.taskEngine,
                    recordingController = RecordingController(SegmentSink {}),
                    confirmationManager = h.confirmation,
                )
                assertTrue(session.start().ok)
                submitInBackground("submit-m1705-web") {
                    session.submitText("网页长任务")
                }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                val id = h.taskEngine.current.value?.id ?: error("task id missing")
                val stopped = session.stop()
                assertTrue(stopped.ok)
                assertFalse("REQUESTED must not claim cancelledTask early", stopped.cancelledTask)
                assertEquals("requested", stopped.cancelState)
                assertFalse("message must not claim task terminated: ${stopped.message}",
                    stopped.message.contains("并终止当前任务"))
                assertTrue("message should say cancellation requested: ${stopped.message}",
                    stopped.message.contains("已请求终止"))
                releaseTask.countDown()
                waitUntil(5_000L) { h.taskEngine.statusFor(id)?.terminal == true }
                assertEquals("cancelled", h.taskEngine.statusFor(id)?.status)
            } finally {
                releaseTask.countDown()
                runCatching { h.db.close() }
            }
        }
    }

    // ------------------------------------------------------------------
    // M17-07/M17-08/M17-09: alarm reinstall, expired once, single-side read failure
    // ------------------------------------------------------------------

    @Test
    fun m1707AlarmInstallFailureAfterPendingIntentCreationIsRetriedByPatrol() {
        listOf(true, false).forEach { exact ->
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            try {
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                val now = System.currentTimeMillis()
                val wf = workflow("wf_m1707_$exact", "巡检重装 $exact", enabled = true, atMillis = now + 3_600_000L)
                h.db.saveWorkflow(wf)
                scheduler.exactAlarmCapabilityOverride = exact
                scheduler.armHook = { throw IllegalStateException("install api failed exact=$exact") }
                assertFalse("arm failure must be reported", scheduler.schedule(wf, now = now))
                assertTrue("install failure must enter queryable retry path", scheduler.alarmInstallPending(wf.id))
                assertNotNull(scheduler.alarmInstallError())
                val shadowAlarm = Shadows.shadowOf(
                    context.getSystemService(AlarmManager::class.java) as AlarmManager,
                )
                assertTrue("failed install must not claim an alarm", shadowAlarm.scheduledAlarms.isEmpty())
                val persisted = SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id]
                    ?: error("trigger instance must stay persisted for retry")
                assertNotNull("PendingIntent exists after install API failure", PendingIntent.getBroadcast(
                    context,
                    wf.id.hashCode(),
                    Intent(context, ScheduleReceiver::class.java)
                        .setAction(ScheduleReceiver.ACTION_RUN_WORKFLOW)
                        .putExtra(ScheduleReceiver.EXTRA_WORKFLOW_ID, wf.id)
                        .putExtra(ScheduleReceiver.EXTRA_SCHEDULED_AT, persisted.scheduledAt)
                        .putExtra(ScheduleReceiver.EXTRA_TRIGGER_TOKEN, persisted.token),
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
                ))

                scheduler.armHook = null
                scheduler.checkMissedRuns(now = now)
                assertFalse("patrol must clear pending install on success", scheduler.alarmInstallPending(wf.id))
                assertNull(scheduler.alarmInstallError())
                assertEquals("reinstall must keep original scheduledAt", persisted.scheduledAt, scheduler.scheduledAt(wf.id))
                assertEquals("patrol must reinstall exactly one alarm", 1, shadowAlarm.scheduledAlarms.size)
                scheduler.cancel(wf.id)
                assertTrue("alarm removed for next branch", shadowAlarm.scheduledAlarms.isEmpty())
            } finally {
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun m1708ExpiredOnceReenableIsRejectedInsteadOfReportingScheduled() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        try {
            val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
            val now = System.currentTimeMillis()
            val expired = workflow(
                "wf_m1708_expired",
                "过期单次流程",
                enabled = true,
                atMillis = now - 60_000L,
            )
            val epoch = h.taskEngine.currentDataEpoch()
            val outcome = WorkflowUiActions.saveWorkflow(
                barrier = h.taskEngine,
                db = h.db,
                scheduler = scheduler,
                workflow = expired,
                epoch = epoch,
                schedule = true,
            )
            assertFalse("expired once must not be saved as enabled", outcome.saved)
            assertFalse("must not report scheduled=true", outcome.scheduled == true)
            assertFalse(outcome.fullyApplied)
            assertNotNull(outcome.error)
            assertTrue("error must ask to pick a new time: ${outcome.error}",
                outcome.error.orEmpty().contains("过期") && outcome.error.orEmpty().contains("重新选择"))
            assertNull("rejected save must not write workflow row", h.db.getWorkflow(expired.id))
            assertFalse("scheduler must return false for expired once", scheduler.schedule(expired, now = now))
            assertNull("no trigger instance may be stored", scheduler.scheduledAt(expired.id))
            val shadowAlarm = Shadows.shadowOf(
                context.getSystemService(AlarmManager::class.java) as AlarmManager,
            )
            assertTrue("no alarm may be armed for expired once", shadowAlarm.scheduledAlarms.isEmpty())

            val future = expired.copy(
                id = "wf_m1708_future",
                name = "未来单次流程",
                trigger = Trigger(type = "schedule", kind = "once", atMillis = now + 3_600_000L),
            )
            h.db.saveWorkflow(future)
            assertTrue("future once must still schedule", scheduler.schedule(future, now = now))
            assertNotNull(scheduler.scheduledAt(future.id))
        } finally {
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1709SingleSideReadFailureUpdatesSuccessSideAndMarksCachedSide() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += scope
        val snapshots = UiDataSnapshots(h.db, h.taskEngine, scope)
        try {
            val wf1 = workflow("wf_m1709_1", "流程一")
            val wf2 = workflow("wf_m1709_2", "流程二")
            h.db.saveWorkflow(wf1)
            h.db.saveTask(
                TaskRecord(
                    id = "task_m1709_1",
                    source = TaskSource.APP.wire,
                    instruction = "历史一",
                    status = TaskStatus.SUCCEEDED,
                    createdAt = 1L,
                    startedAt = 1L,
                    finishedAt = 2L,
                    resultSummary = "完成",
                )
            )
            runBlocking { snapshots.refresh().join() }
            val epoch = h.taskEngine.currentDataEpoch()
            assertEquals(UiListAvailability.OK, workflowListAvailability(snapshots.workflows.value, snapshots.readFailure.value))
            assertEquals(UiListAvailability.OK, historyListAvailability(snapshots.history.value, snapshots.readFailure.value))

            // History read fails while workflows read succeeds with new content.
            h.db.saveWorkflow(wf2)
            h.db.writableDatabase.execSQL("ALTER TABLE tasks RENAME TO tasks_offline_m1709")
            try {
                runBlocking { snapshots.refresh().join() }
                val failure = snapshots.readFailure.value ?: error("history failure missing")
                assertNotNull(failure.historyError)
                assertNull(failure.workflowsError)
                assertTrue(failure.historyCached)
                assertFalse(failure.workflowsCached)
                assertEquals(epoch, snapshots.workflows.value.epoch)
                assertEquals(setOf(wf1.id, wf2.id), snapshots.workflows.value.workflows.map { it.id }.toSet())
                assertEquals("frozen history snapshot stays same epoch", epoch, snapshots.history.value.epoch)
                assertEquals(1, snapshots.history.value.items.size)
                assertEquals(UiListAvailability.OK,
                    workflowListAvailability(snapshots.workflows.value, failure))
                assertEquals(UiListAvailability.STALE_CACHE,
                    historyListAvailability(snapshots.history.value, failure))
            } finally {
                h.db.writableDatabase.execSQL("ALTER TABLE tasks_offline_m1709 RENAME TO tasks")
            }

            // Workflows read fails while history read succeeds with new content.
            h.db.saveTask(
                TaskRecord(
                    id = "task_m1709_2",
                    source = TaskSource.APP.wire,
                    instruction = "历史二",
                    status = TaskStatus.SUCCEEDED,
                    createdAt = 3L,
                    startedAt = 3L,
                    finishedAt = 4L,
                    resultSummary = "完成",
                )
            )
            h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_offline_m1709")
            try {
                runBlocking { snapshots.refresh().join() }
                val failure = snapshots.readFailure.value ?: error("workflow failure missing")
                assertNotNull(failure.workflowsError)
                assertNull(failure.historyError)
                assertTrue(failure.workflowsCached)
                assertFalse(failure.historyCached)
                assertEquals(2, snapshots.history.value.items.size)
                assertEquals(epoch, snapshots.history.value.epoch)
                assertEquals(setOf(wf1.id, wf2.id), snapshots.workflows.value.workflows.map { it.id }.toSet())
                assertEquals(UiListAvailability.STALE_CACHE,
                    workflowListAvailability(snapshots.workflows.value, failure))
                assertEquals(UiListAvailability.OK,
                    historyListAvailability(snapshots.history.value, failure))
            } finally {
                h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_m1709 RENAME TO workflows")
            }

            runBlocking { snapshots.retry().join() }
            assertNull(snapshots.readFailure.value)
            assertEquals(UiListAvailability.OK,
                workflowListAvailability(snapshots.workflows.value, snapshots.readFailure.value))
            assertEquals(UiListAvailability.OK,
                historyListAvailability(snapshots.history.value, snapshots.readFailure.value))
        } finally {
            runCatching { h.db.writableDatabase.execSQL("ALTER TABLE tasks_offline_m1709 RENAME TO tasks") }
            runCatching { h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_m1709 RENAME TO workflows") }
            runCatching { h.db.close() }
        }
    }

    // ------------------------------------------------------------------
    // H18-01/H18-02: clear freeze/failure settle semantics
    // ------------------------------------------------------------------

    @Test
    fun h1801ClearFreezeBlocksAdmittedNormalAndAutomationFinalCommit() {
        // Normal admitted task paused at final commit while clear transaction succeeds.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
            val shadowApp = Shadows.shadowOf(context)
            shadowApp.clearStartedServices()
            var submitThread: Thread? = null
            var clearThread: Thread? = null
            val dbCleared = CountDownLatch(1)
            val releaseClear = CountDownLatch(1)
            val releaseSubmit = CountDownLatch(1)
            val submitPaused = CountDownLatch(1)
            try {
                h.taskEngine.addDataClearPreHook {
                    if (Thread.currentThread().name == "clear-h1801-normal") {
                        dbCleared.countDown()
                        if (!releaseClear.await(5, TimeUnit.SECONDS)) error("normal clear pause timeout")
                    }
                }
                h.taskEngine.beforeStartCommitHook = {
                    if (Thread.currentThread().name == "submit-h1801-normal") {
                        submitPaused.countDown()
                        if (!releaseSubmit.await(5, TimeUnit.SECONDS)) error("normal submit pause timeout")
                    }
                }
                val submitResult = AtomicReference<McpSubmitResult?>()
                submitThread = Thread({
                    submitResult.set(
                        h.taskEngine.submitMcp(
                            instruction = "清除期间普通任务",
                            queueIfBusy = false,
                            preferredTaskId = "t_h1801_normal",
                        )
                    )
                }, "submit-h1801-normal").apply { isDaemon = true; start() }
                assertTrue("admission pause missing", submitPaused.await(3, TimeUnit.SECONDS))
                assertEquals("admitted row must exist before final commit", TaskStatus.RUNNING, h.db.getTask("t_h1801_normal")?.status)
                val clearReceipt = AtomicReference<DataClearReceipt?>()
                clearThread = Thread({
                    clearReceipt.set(h.taskEngine.resetAfterDataCleared())
                }, "clear-h1801-normal").apply { isDaemon = true; start() }
                assertTrue("clear must reach pre-epoch hook after DB clear", dbCleared.await(3, TimeUnit.SECONDS))
                releaseSubmit.countDown()
                Thread.sleep(120)
                assertTrue("admitted task must wait for clear result", submitThread.isAlive)
                assertEquals("no agent action may run during clear", 0, h.provider.decideCalls.get())
                assertNull("no foreground service during clear", TaskForegroundService.currentOwner())
                releaseClear.countDown()
                clearThread.join(5_000)
                submitThread.join(5_000)
                assertFalse(clearThread.isAlive)
                assertFalse(submitThread.isAlive)
                assertTrue("clear must succeed: ${clearReceipt.get()}", clearReceipt.get()?.cleared == true)
                val result = submitResult.get()
                assertTrue("admitted task must be rejected after clear: $result", result is McpSubmitResult.Error)
                assertTrue("zero task rows after clear", h.db.listTasks().isEmpty())
                assertNull("no alias after clear", h.db.getMcpTaskInternalId("t_h1801_normal"))
                assertTrue("no idempotency row after clear", h.db.loadMcpIdempotencyRecords().isEmpty())
                assertEquals(0, h.provider.decideCalls.get())
                assertFalse(h.taskEngine.isBusy)
                assertFalse(h.gate.isHeld())
                assertNull(TaskForegroundService.currentOwner())
                assertNull("clear window must not start foreground service", shadowApp.nextStartedService)
            } finally {
                h.taskEngine.beforeStartCommitHook = null
                releaseSubmit.countDown()
                releaseClear.countDown()
                clearThread?.join(2_000)
                submitThread?.join(2_000)
                runCatching { h.db.close() }
            }
        }
        // Automation admitted task paused before runner launch while clear succeeds.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
            val shadowApp = Shadows.shadowOf(context)
            shadowApp.clearStartedServices()
            val wf = workflow("wf_h1801_auto", "清除期间自动化")
            h.db.saveWorkflow(wf)
            var submitThread: Thread? = null
            var clearThread: Thread? = null
            val dbCleared = CountDownLatch(1)
            val releaseClear = CountDownLatch(1)
            val submitPaused = CountDownLatch(1)
            val releaseSubmit = CountDownLatch(1)
            try {
                h.taskEngine.addDataClearPreHook {
                    if (Thread.currentThread().name == "clear-h1801-auto") {
                        dbCleared.countDown()
                        if (!releaseClear.await(5, TimeUnit.SECONDS)) error("auto clear pause timeout")
                    }
                }
                h.taskEngine.beforeStartCommitHook = {
                    if (Thread.currentThread().name == "submit-h1801-auto") {
                        submitPaused.countDown()
                        if (!releaseSubmit.await(5, TimeUnit.SECONDS)) error("auto submit pause timeout")
                    }
                }
                val submitResult = AtomicReference<McpSubmitResult?>()
                submitThread = Thread({
                    submitResult.set(
                        h.taskEngine.submitMcp(
                            instruction = "执行 ${wf.name}",
                            queueIfBusy = false,
                            preferredTaskId = "t_h1801_auto",
                        )
                    )
                }, "submit-h1801-auto").apply { isDaemon = true; start() }
                assertTrue("automation admission pause missing", submitPaused.await(3, TimeUnit.SECONDS))
                val internalId = h.db.getMcpTaskInternalId("t_h1801_auto") ?: error("automation alias missing")
                assertEquals(TaskStatus.RUNNING, h.db.getTask(internalId)?.status)
                val clearReceipt = AtomicReference<DataClearReceipt?>()
                clearThread = Thread({
                    clearReceipt.set(h.taskEngine.resetAfterDataCleared())
                }, "clear-h1801-auto").apply { isDaemon = true; start() }
                assertTrue("auto clear DB clear stage missing", dbCleared.await(3, TimeUnit.SECONDS))
                releaseSubmit.countDown()
                Thread.sleep(120)
                assertTrue("automation first bind must wait for clear result", submitThread.isAlive)
                assertNull("runner must not publish during clear", h.runner.current.value)
                assertNull("no foreground service during clear", TaskForegroundService.currentOwner())
                releaseClear.countDown()
                clearThread.join(5_000)
                submitThread.join(5_000)
                assertFalse(clearThread.isAlive)
                assertFalse(submitThread.isAlive)
                assertTrue("auto clear must succeed: ${clearReceipt.get()}", clearReceipt.get()?.cleared == true)
                val result = submitResult.get()
                assertTrue("automation must be rejected after clear: $result", result is McpSubmitResult.Error)
                assertTrue("zero task rows after automation clear", h.db.listTasks().isEmpty())
                assertNull("no automation alias after clear", h.db.getMcpTaskInternalId("t_h1801_auto"))
                assertTrue("no automation idempotency after clear", h.db.loadMcpIdempotencyRecords().isEmpty())
                assertNull(h.runner.current.value)
                assertFalse(h.gate.isHeld())
                assertNull(TaskForegroundService.currentOwner())
                assertNull("automation clear window must not start foreground service", shadowApp.nextStartedService)
            } finally {
                h.taskEngine.beforeStartCommitHook = null
                releaseSubmit.countDown()
                releaseClear.countDown()
                clearThread?.join(2_000)
                submitThread?.join(2_000)
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun h1802ClearFailureKeepsExistingTaskPersistenceAndRetriesScheduling() {
        // Clear failure during an active user cancel + queued successor drain.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseA = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                if (!releaseA.await(5, TimeUnit.SECONDS)) error("A provider timeout")
                finishDecision("A 完成")
            }))
            val h = harness(provider)
            var submitThread: Thread? = null
            var clearThread: Thread? = null
            var cancelThread: Thread? = null
            val clearPaused = CountDownLatch(1)
            val releaseClear = CountDownLatch(1)
            try {
                submitThread = submitInBackground("submit-h1802-a") {
                    h.taskEngine.submitMcp("任务A", queueIfBusy = false, preferredTaskId = "t_h1802_a")
                }
                waitUntil(3_000L) {
                    val c = h.taskEngine.current.value
                    c != null && c.id == "t_h1802_a" && c.isActive
                }
                val queued = h.taskEngine.submitMcp("任务B", queueIfBusy = true, preferredTaskId = "t_h1802_b")
                assertTrue("B must queue behind A: $queued", queued is McpSubmitResult.Queued)
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_clear_h1802_a BEFORE DELETE ON tasks " +
                        "BEGIN SELECT RAISE(ABORT, 'clear failed'); END",
                )
                h.taskEngine.beforeDataClearLockHook = {
                    if (Thread.currentThread().name == "clear-h1802-a") {
                        clearPaused.countDown()
                        if (!releaseClear.await(5, TimeUnit.SECONDS)) error("clear pause timeout")
                    }
                }
                val clearReceipt = AtomicReference<DataClearReceipt?>()
                clearThread = Thread({
                    clearReceipt.set(h.taskEngine.resetAfterDataCleared())
                }, "clear-h1802-a").apply { isDaemon = true; start() }
                assertTrue("clear freeze pause missing", clearPaused.await(3, TimeUnit.SECONDS))
                val cancelReceipt = AtomicReference<TaskCancelReceipt?>()
                cancelThread = Thread({
                    cancelReceipt.set(h.taskEngine.cancelLocalTaskByIdWithReceipt("t_h1802_a", "voice_stop"))
                }, "cancel-h1802-a").apply { isDaemon = true; start() }
                Thread.sleep(120)
                assertTrue("cancel must wait for clear result", cancelThread.isAlive)
                assertEquals("failed clear must not lose the existing row", TaskStatus.RUNNING, h.db.getTask("t_h1802_a")?.status)
                h.taskEngine.requestMcpQueueDrain()
                releaseClear.countDown()
                clearThread.join(5_000)
                cancelThread.join(5_000)
                assertFalse(clearThread.isAlive)
                assertFalse(cancelThread.isAlive)
                val clear = clearReceipt.get() ?: error("clear receipt missing")
                assertFalse("clear must fail: $clear", clear.cleared)
                assertTrue(clear.error.orEmpty().contains("清除本地数据失败"))
                val receipt = cancelReceipt.get() ?: error("cancel receipt missing")
                assertTrue(
                    "cancel persistence must survive failed clear: $receipt",
                    receipt.status != TaskCancelStatus.PERSISTENCE_PENDING && receipt.accepted,
                )
                assertEquals("voice_stop", receipt.cancelReason)
                releaseA.countDown()
                waitUntil(5_000L) {
                    val s = h.taskEngine.statusFor("t_h1802_a")
                    s != null && s.terminal && s.status == "cancelled"
                }
                val row = h.db.getTask("t_h1802_a") ?: error("A row disappeared after failed clear")
                assertEquals(TaskStatus.CANCELLED, row.status)
                assertEquals("voice_stop", row.cancelReason)
                // Queue drain requested during freeze must resume and start B after A ends.
                waitUntil(5_000L) {
                    val s = h.taskEngine.statusFor("t_h1802_b")
                    s != null && s.terminal
                }
                val rowB = h.db.getTask("t_h1802_b") ?: error("B row missing after drain retry")
                assertTrue("B must finish after failed-clear drain retry: ${rowB.status}", rowB.status.isTerminal)
                assertFalse("gate must release after drained work", h.gate.isHeld())
            } finally {
                h.taskEngine.beforeDataClearLockHook = null
                releaseClear.countDown()
                releaseA.countDown()
                clearThread?.join(2_000)
                cancelThread?.join(2_000)
                submitThread?.join(2_000)
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_clear_h1802_a") }
                runCatching { h.db.close() }
            }
        }
        // Automation cancelled during a frozen clear that later fails: terminal must persist.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            installConfirmTapElement()
            val wf = workflowConfirmTap("wf_h1802_auto", "清除失败自动化终态")
            h.db.saveWorkflow(wf)
            h.db.writableDatabase.execSQL(
                "CREATE TRIGGER fail_clear_h1802_b BEFORE DELETE ON tasks " +
                    "BEGIN SELECT RAISE(ABORT, 'clear failed'); END",
            )
            var clearThread: Thread? = null
            val clearPaused = CountDownLatch(1)
            val releaseClear = CountDownLatch(1)
            try {
                val startPayload = mcpPayload(
                    h.mcpServer.runTaskForTest(
                        buildJsonObject {
                            put("instruction", "执行 ${wf.name}")
                            put("idempotency_key", "K_h1802_auto")
                            put("on_busy", "reject")
                        },
                        "client-h1802",
                    )
                )
                val externalId = startPayload["task_id"]?.jsonPrimitive?.contentOrNull
                    ?: error("automation external id missing: $startPayload")
                val deadlineConfirm = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadlineConfirm && h.confirmation.pending.value == null &&
                    h.taskEngine.current.value?.isActive == true
                ) {
                    Thread.sleep(10)
                }
                val req = h.confirmation.pending.value ?: error("automation confirmation missing")
                h.taskEngine.beforeDataClearLockHook = {
                    if (Thread.currentThread().name == "clear-h1802-b") {
                        clearPaused.countDown()
                        if (!releaseClear.await(5, TimeUnit.SECONDS)) error("clear b pause timeout")
                    }
                }
                val clearReceipt = AtomicReference<DataClearReceipt?>()
                clearThread = Thread({
                    clearReceipt.set(h.taskEngine.resetAfterDataCleared())
                }, "clear-h1802-b").apply { isDaemon = true; start() }
                assertTrue("clear freeze pause missing", clearPaused.await(3, TimeUnit.SECONDS))
                assertTrue(h.confirmation.takeOver(instanceId = req.instanceId))
                Thread.sleep(120)
                val during = h.taskEngine.statusFor(externalId)
                assertTrue("automation cancel must wait for failed clear result: $during", during == null || !during.terminal)
                releaseClear.countDown()
                clearThread.join(5_000)
                assertFalse(clearThread.isAlive)
                assertFalse("clear must fail", clearReceipt.get()?.cleared == true)
                waitUntil(5_000L) { h.taskEngine.statusFor(externalId)?.terminal == true }
                val settled = h.taskEngine.statusFor(externalId) ?: error("automation settled status missing")
                assertEquals("cancelled", settled.status)
                assertEquals("take_over", settled.cancelReason)
                val internalId = h.db.getMcpTaskInternalId(externalId) ?: error("automation alias missing")
                val row = h.db.getTask(internalId) ?: error("automation row missing")
                assertEquals(TaskStatus.CANCELLED, row.status)
                assertEquals("take_over", row.cancelReason)
                assertTrue("journal cleaned after automation finalize", SharedPrefsCancelMarkerJournal(context).snapshot().isEmpty())
                waitUntil(5_000L) { !h.gate.isHeld() }
            } finally {
                h.taskEngine.beforeDataClearLockHook = null
                releaseClear.countDown()
                clearThread?.join(2_000)
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_clear_h1802_b") }
                runCatching { h.db.close() }
            }
        }
    }

    // ------------------------------------------------------------------
    // H18-03/H18-04: cancellation protection identity/overlap
    // ------------------------------------------------------------------

    @Test
    fun h1803StartingCancelCanonicalMigrationHasNoZeroProtectionWindow() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        installConfirmTapElement()
        val wf = workflowConfirmTap("wf_h1803", "启动取消切换流程")
        h.db.saveWorkflow(wf)
        val now = System.currentTimeMillis()
        h.db.saveMcpIdempotencyRecord(
            McpIdempotencyRecord(
                key = "K_h1803",
                taskId = "t_h1803",
                createdAt = now,
                expiresAt = now + 24 * 3600_000L,
            )
        )
        var submitThread: Thread? = null
        var cancelThread: Thread? = null
        val registerPaused = CountDownLatch(1)
        val releaseRegister = CountDownLatch(1)
        val admissionPaused = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        val cancelPaused = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        val migrationPaused = CountDownLatch(1)
        val releaseMigration = CountDownLatch(1)
        val afterMarkPaused = CountDownLatch(1)
        val releaseAfterMark = CountDownLatch(1)
        try {
            val registerOnce = AtomicBoolean(false)
            h.taskEngine.beforePendingStartRegisterHook = {
                if (registerOnce.compareAndSet(false, true)) {
                    registerPaused.countDown()
                    if (!releaseRegister.await(5, TimeUnit.SECONDS)) error("register pause timeout")
                }
            }
            val admissionOnce = AtomicBoolean(false)
            h.taskEngine.beforeAdmissionPersistHook = {
                if (admissionOnce.compareAndSet(false, true)) {
                    admissionPaused.countDown()
                    if (!releaseAdmission.await(5, TimeUnit.SECONDS)) error("admission pause timeout")
                }
            }
            val submitResult = AtomicReference<McpSubmitResult?>()
            submitThread = Thread({
                submitResult.set(
                    h.taskEngine.submitMcp(
                        instruction = "执行 ${wf.name}",
                        queueIfBusy = false,
                        idempotencyKey = "K_h1803",
                        preferredTaskId = "t_h1803",
                    )
                )
            }, "submit-h1803").apply { isDaemon = true; start() }
            assertTrue("submit must pause before pending register", registerPaused.await(3, TimeUnit.SECONDS))
            h.taskEngine.afterQueueCancelHook = {
                if (Thread.currentThread().name == "cancel-h1803") {
                    cancelPaused.countDown()
                    if (!releaseCancel.await(5, TimeUnit.SECONDS)) error("cancel pause timeout")
                }
            }
            h.taskEngine.beforeCancelCanonicalMigrationHook = {
                if (Thread.currentThread().name == "cancel-h1803") {
                    migrationPaused.countDown()
                    if (!releaseMigration.await(5, TimeUnit.SECONDS)) error("migration pause timeout")
                }
            }
            h.taskEngine.crashAtPointHook = { point ->
                if (point == "after_pending_cancel_mark" && Thread.currentThread().name == "cancel-h1803") {
                    afterMarkPaused.countDown()
                    if (!releaseAfterMark.await(5, TimeUnit.SECONDS)) error("after mark pause timeout")
                }
            }
            val cancelResult = AtomicReference<TaskCancelReceipt?>()
            cancelThread = Thread({
                cancelResult.set(h.taskEngine.cancelTaskByIdWithReceipt("t_h1803", "mcp_stop"))
            }, "cancel-h1803").apply { isDaemon = true; start() }
            assertTrue("cancel must start with external identity before ticket exists", cancelPaused.await(3, TimeUnit.SECONDS))
            releaseRegister.countDown()
            assertTrue("automation must register internal pending ticket", admissionPaused.await(3, TimeUnit.SECONDS))
            val internalId = h.taskEngine.pendingInternalIdForTest("t_h1803")
                ?: error("internal pending ticket id missing")
            releaseCancel.countDown()
            assertTrue("cancel must reach atomic migration hook", migrationPaused.await(3, TimeUnit.SECONDS))
            val duringInternal = h.taskEngine.statusFor(internalId) ?: error("internal during status missing")
            val duringExternal = h.taskEngine.statusFor("t_h1803") ?: error("external during status missing")
            assertTrue(
                "internal id must not be terminal during migration: $duringInternal",
                !duringInternal.terminal && duringInternal.status != "cancelled",
            )
            assertTrue(
                "external id must not be terminal during migration: $duringExternal",
                !duringExternal.terminal && duringExternal.status != "cancelled",
            )
            val mcpDuring = mcpPayload(h.mcpServer.getTaskForTest("t_h1803", 0))
            assertTrue(
                "MCP get during migration must stay non-terminal: $mcpDuring",
                mcpDuring["status"]?.jsonPrimitive?.contentOrNull != "cancelled",
            )
            val cachedDuring = h.db.loadMcpIdempotencyRecords().single { it.key == "K_h1803" }
            assertNull("terminal_status must stay empty during migration", cachedDuring.terminalStatus)
            assertNull("terminal_json must stay empty during migration", cachedDuring.terminalJson)
            releaseMigration.countDown()
            assertTrue("cancel must pause after pending mark", afterMarkPaused.await(3, TimeUnit.SECONDS))
            val afterMarkInternal = h.taskEngine.statusFor(internalId) ?: error("internal after-mark status missing")
            val afterMarkExternal = h.taskEngine.statusFor("t_h1803") ?: error("external after-mark status missing")
            assertTrue(
                "internal id must stay in-progress after mark: $afterMarkInternal",
                !afterMarkInternal.terminal && afterMarkInternal.status != "cancelled",
            )
            assertTrue(
                "external id must stay in-progress after mark: $afterMarkExternal",
                !afterMarkExternal.terminal && afterMarkExternal.status != "cancelled",
            )
            val cachedAfterMark = h.db.loadMcpIdempotencyRecords().single { it.key == "K_h1803" }
            assertNull(cachedAfterMark.terminalStatus)
            assertNull(cachedAfterMark.terminalJson)
            releaseAfterMark.countDown()
            cancelThread.join(5_000)
            assertFalse("cancel thread must finish", cancelThread.isAlive)
            val receipt = cancelResult.get() ?: error("cancel receipt missing")
            assertEquals(TaskCancelStatus.CANCELLED, receipt.status)
            assertTrue(receipt.accepted)
            assertEquals("mcp_stop", receipt.cancelReason)
            releaseAdmission.countDown()
            submitThread.join(5_000)
            assertFalse("submit thread must finish", submitThread.isAlive)
            val submitted = submitResult.get()
            assertTrue("cancelled submit must not report started: $submitted", submitted !is McpSubmitResult.Started)
            waitUntil(5_000L) {
                val s = h.taskEngine.statusFor("t_h1803")
                s != null && s.terminal && s.status == "cancelled"
            }
            val row = h.db.getTask(internalId) ?: error("cancelled automation row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertFalse("must not become interrupted FAILED", row.errorCode == "interrupted")
            h.db.getMcpTaskInternalId("t_h1803")?.let { alias ->
                assertEquals("alias must keep frozen internal identity", internalId, alias)
            }
        } finally {
            h.taskEngine.beforePendingStartRegisterHook = null
            h.taskEngine.beforeAdmissionPersistHook = null
            h.taskEngine.afterQueueCancelHook = null
            h.taskEngine.beforeCancelCanonicalMigrationHook = null
            h.taskEngine.crashAtPointHook = null
            releaseRegister.countDown()
            releaseAdmission.countDown()
            releaseCancel.countDown()
            releaseMigration.countDown()
            releaseAfterMark.countDown()
            submitThread?.join(2_000)
            cancelThread?.join(2_000)
            runCatching { h.db.close() }
        }
    }

    @Test
    fun h1804ExternalCancelOverlapKeepsIndependentAutomationCancelToken() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        installConfirmTapElement()
        val wf = workflowConfirmTap("wf_h1804", "取消独立令牌")
        h.db.saveWorkflow(wf)
        val args = buildJsonObject {
            put("instruction", "执行 ${wf.name}")
            put("idempotency_key", "K_h1804")
            put("on_busy", "reject")
        }
        var stopThread: Thread? = null
        val externalPaused = CountDownLatch(1)
        val releaseExternal = CountDownLatch(1)
        val autoPaused = CountDownLatch(1)
        val releaseAuto = CountDownLatch(1)
        val autoOnce = AtomicBoolean(false)
        try {
            val startPayload = mcpPayload(h.mcpServer.runTaskForTest(args, "client-h1804"))
            val externalId = startPayload["task_id"]?.jsonPrimitive?.contentOrNull
                ?: h.db.loadMcpIdempotencyRecords().single { it.key == "K_h1804" }.taskId
            val internalId = h.db.getMcpTaskInternalId(externalId) ?: error("automation alias missing")
            val deadlineConfirm = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadlineConfirm && h.confirmation.pending.value == null &&
                h.taskEngine.current.value?.isActive == true
            ) {
                Thread.sleep(10)
            }
            val req = h.confirmation.pending.value ?: error("automation confirmation missing")
            h.taskEngine.beforeActiveCancelPersistLockHook = {
                if (Thread.currentThread().name == "stop-h1804") {
                    externalPaused.countDown()
                    if (!releaseExternal.await(5, TimeUnit.SECONDS)) error("external cancel pause timeout")
                }
            }
            h.taskEngine.beforeAutomationFinalizeRecordHook = {
                if (autoOnce.compareAndSet(false, true)) {
                    autoPaused.countDown()
                    if (!releaseAuto.await(5, TimeUnit.SECONDS)) error("automation finalize pause timeout")
                }
            }
            stopThread = Thread({
                runCatching { h.mcpServer.stopTaskForTest(externalId) }
            }, "stop-h1804").apply { isDaemon = true; start() }
            assertTrue("external cancel must pause before write lock", externalPaused.await(3, TimeUnit.SECONDS))
            assertTrue("automation cancel publish/finalize must pause", autoPaused.await(3, TimeUnit.SECONDS))
            // External cancel resumes/finishes while automation finalize is still paused.
            releaseExternal.countDown()
            stopThread.join(5_000)
            assertFalse("external stop thread must finish", stopThread.isAlive)
            val duringExternal = h.taskEngine.statusFor(externalId) ?: error("external status missing during finalize")
            assertTrue("external query must stay non-terminal: $duringExternal",
                !duringExternal.terminal && duringExternal.status != "cancelled")
            val duringInternal = h.taskEngine.statusFor(internalId) ?: error("internal status missing during finalize")
            assertTrue("internal query must stay non-terminal: $duringInternal",
                !duringInternal.terminal && duringInternal.status != "cancelled")
            val getPayload = mcpPayload(h.mcpServer.getTaskForTest(externalId, 0))
            assertTrue("get_task must not expose terminal CANCELLED: $getPayload",
                getPayload["status"]?.jsonPrimitive?.contentOrNull != "cancelled")
            val reusePayload = mcpPayload(h.mcpServer.runTaskForTest(args, "client-h1804-reuse"))
            assertTrue("same-key reuse must not expose terminal CANCELLED: $reusePayload",
                reusePayload["status"]?.jsonPrimitive?.contentOrNull != "cancelled")
            val cached = h.db.loadMcpIdempotencyRecords().single { it.key == "K_h1804" }
            assertNull("terminal_status must stay empty before automation finalize save", cached.terminalStatus)
            assertNull("terminal_json must stay empty before automation finalize save", cached.terminalJson)
            val rowDuring = h.db.getTask(internalId) ?: error("task row missing during finalize")
            assertEquals(TaskStatus.RUNNING, rowDuring.status)
            releaseAuto.countDown()
            waitUntil(5_000L) {
                val s = h.taskEngine.statusFor(externalId)
                s != null && s.terminal && s.status == "cancelled"
            }
            val settled = h.taskEngine.statusFor(externalId) ?: error("settled status missing")
            assertEquals("cancelled", settled.status)
            assertEquals("mcp_stop", settled.cancelReason)
            val row = h.db.getTask(internalId) ?: error("saved row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertTrue("journal cleaned after save", SharedPrefsCancelMarkerJournal(context).snapshot().isEmpty())
            val finalReuse = mcpPayload(h.mcpServer.runTaskForTest(args, "client-h1804-final-reuse"))
            assertEquals("cancelled", finalReuse["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals(
                "mcp_stop",
                finalReuse["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
            )
        } finally {
            h.taskEngine.beforeActiveCancelPersistLockHook = null
            h.taskEngine.beforeAutomationFinalizeRecordHook = null
            releaseExternal.countDown()
            releaseAuto.countDown()
            stopThread?.join(2_000)
            runCatching { h.db.close() }
        }
    }

    // ------------------------------------------------------------------
    // H18-05/H18-06/H18-07: journal epoch, web identity, STARTING closure
    // ------------------------------------------------------------------

    @Test
    fun h1805MissingOrTruncatedEpochMarkersTakeUnknownPathAcrossRestart() {
        fun seedEpochOneRunningTask(id: String) {
            val db = AppDatabase(app())
            assertEquals(1L, db.clearAllData())
            val now = System.currentTimeMillis()
            db.saveTask(
                TaskRecord(
                    id = id,
                    source = TaskSource.MCP.wire,
                    instruction = "未知代次保护任务",
                    status = TaskStatus.RUNNING,
                    createdAt = now,
                    startedAt = now,
                )
            )
            db.close()
        }

        // Valid JSON but dataEpoch field missing (serialization default 0 must not be trusted).
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            seedEpochOneRunningTask("r_h1805_missing")
            val prefs = context.getSharedPreferences(SharedPrefsCancelMarkerJournal.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(
                    "cancel_marker:r_h1805_missing",
                    "{\"taskId\":\"r_h1805_missing\",\"source\":\"mcp_stop\",\"externalId\":\"t_h1805_missing\"}",
                )
                .commit()
            val marker = SharedPrefsCancelMarkerJournal(context).snapshot().single {
                it.taskId == "r_h1805_missing"
            }
            assertTrue("missing dataEpoch field must be unknown epoch: $marker", marker.epochUnknown)
            val h = harness(database = AppDatabase(context))
            try {
                assertNull(h.taskEngine.startupRecoveryUnavailable())
                waitUntil(5_000L) {
                    val s = h.taskEngine.statusFor("t_h1805_missing")
                    s != null && s.terminal && s.status == "cancelled"
                }
                val row = h.db.getTask("r_h1805_missing") ?: error("row missing")
                assertEquals(TaskStatus.CANCELLED, row.status)
                assertEquals("mcp_stop", row.cancelReason)
                assertFalse("must not be FAILED(interrupted)", row.errorCode == "interrupted")
                assertEquals("r_h1805_missing", h.db.getMcpTaskInternalId("t_h1805_missing"))
                assertTrue(
                    "marker cleaned only after full closure",
                    SharedPrefsCancelMarkerJournal(context).snapshot().isEmpty(),
                )
            } finally {
                runCatching { h.db.close() }
            }
        }
        // Truncated numeric epoch (e.g. 12 truncated to 1 at EOF) must not be taken as known 1.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            seedEpochOneRunningTask("r_h1805_trunc")
            val prefs = context.getSharedPreferences(SharedPrefsCancelMarkerJournal.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(
                    "cancel_marker:r_h1805_trunc",
                    "{\"taskId\":\"r_h1805_trunc\",\"source\":\"mcp_stop\",\"externalId\":\"t_h1805_trunc\",\"dataEpoch\":1",
                )
                .commit()
            val marker = SharedPrefsCancelMarkerJournal(context).snapshot().single {
                it.taskId == "r_h1805_trunc"
            }
            assertTrue("truncated numeric epoch must be unknown epoch: $marker", marker.epochUnknown)
            val h = harness(database = AppDatabase(context))
            try {
                assertNull(h.taskEngine.startupRecoveryUnavailable())
                waitUntil(5_000L) {
                    val s = h.taskEngine.statusFor("r_h1805_trunc")
                    s != null && s.terminal && s.status == "cancelled"
                }
                val row = h.db.getTask("r_h1805_trunc") ?: error("row missing")
                assertEquals(TaskStatus.CANCELLED, row.status)
                assertEquals("mcp_stop", row.cancelReason)
                assertFalse("must not be FAILED(interrupted)", row.errorCode == "interrupted")
                assertEquals("cancelled", h.taskEngine.statusFor("r_h1805_trunc")?.status)
                assertTrue(
                    "marker cleaned only after full closure",
                    SharedPrefsCancelMarkerJournal(context).snapshot().isEmpty(),
                )
            } finally {
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun h1806WebRequestIdentityFrozenAndAudioCallbackBoundToConnectionLease() {
        // Text: A1 holds submitLock paused; A2 waits; session A stops & B starts -> both rejected.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
            val session = WebLiveSession(
                taskEngine = h.taskEngine,
                recordingController = RecordingController(SegmentSink {}),
                confirmationManager = h.confirmation,
            )
            var a1Thread: Thread? = null
            var a2Thread: Thread? = null
            val releaseA1 = CountDownLatch(1)
            val a1Paused = CountDownLatch(1)
            val a2Entered = CountDownLatch(1)
            try {
                assertTrue(session.start().ok)
                h.taskEngine.beforeAdmissionPersistHook = {
                    if (Thread.currentThread().name == "req-h1806-a1") {
                        a1Paused.countDown()
                        if (!releaseA1.await(5, TimeUnit.SECONDS)) error("a1 pause timeout")
                    }
                }
                val a1Result = AtomicReference<LiveSubmitResult?>()
                a1Thread = Thread({
                    a1Result.set(session.submitText("任务A1"))
                }, "req-h1806-a1").apply { isDaemon = true; start() }
                assertTrue("A1 must hold submitLock in admission", a1Paused.await(3, TimeUnit.SECONDS))
                session.beforeSubmitLockHook = { text ->
                    if (text == "任务A2" && Thread.currentThread().name == "req-h1806-a2") {
                        a2Entered.countDown()
                    }
                }
                val a2Result = AtomicReference<LiveSubmitResult?>()
                a2Thread = Thread({
                    a2Result.set(session.submitText("任务A2"))
                }, "req-h1806-a2").apply { isDaemon = true; start() }
                assertTrue("A2 must enter and wait on submitLock", a2Entered.await(3, TimeUnit.SECONDS))
                val stopped = session.stop()
                assertTrue("stop must succeed while old request waits: $stopped", stopped.ok)
                assertTrue(session.start().ok)
                releaseA1.countDown()
                a1Thread.join(5_000)
                a2Thread.join(5_000)
                assertFalse("A1 must finish", a1Thread.isAlive)
                assertFalse("A2 must finish", a2Thread.isAlive)
                assertEquals("rejected", a1Result.get()?.action)
                assertEquals("rejected", a2Result.get()?.action)
                assertTrue("old requests must not create task rows", h.db.listTasks().isEmpty())
                assertTrue("old requests must not create idempotency rows", h.db.loadMcpIdempotencyRecords().isEmpty())
                assertEquals(0, h.provider.decideCalls.get())
                assertFalse(h.taskEngine.isBusy)
                assertFalse(h.gate.isHeld())
                // New session B still works normally.
                val bResult = session.submitText("任务B")
                assertEquals("submitted", bResult.action)
                val bTaskId = bResult.taskId ?: error("B task id missing")
                waitUntil(5_000L) { h.taskEngine.statusFor(bTaskId)?.terminal == true }
                val rows = h.db.listTasks()
                assertEquals(1, rows.size)
                assertEquals("任务B", rows.single().instruction)
            } finally {
                h.taskEngine.beforeAdmissionPersistHook = null
                session.beforeSubmitLockHook = null
                releaseA1.countDown()
                a1Thread?.join(2_000)
                a2Thread?.join(2_000)
                runCatching { h.db.close() }
            }
        }
        // Audio callbacks are bound to the connection lease captured at open; closed/old finals reject.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness(ScriptedProvider(listOf({ finishDecision("完成") })))
            val session = WebLiveSession(
                taskEngine = h.taskEngine,
                recordingController = RecordingController(SegmentSink {}),
                confirmationManager = h.confirmation,
            )
            val capturedBindings = CopyOnWriteArrayList<Any?>()
            val factoryCalls = AtomicInteger(0)
            val acceptEntered = CountDownLatch(1)
            val releaseAccept = CountDownLatch(1)
            val manager = WebLiveAudioManager(
                webLiveActive = { session.active() },
                phoneLiveActive = { false },
                speechReady = { true },
                recognizerFactory = {
                    val index = factoryCalls.getAndIncrement()
                    ScriptedDualStageRecognizer {
                        if (index == 0) {
                            acceptEntered.countDown()
                            if (!releaseAccept.await(5, TimeUnit.SECONDS)) error("audio accept timeout")
                            listOf(SpeechEvent.Final("旧音频指令"))
                        } else {
                            listOf(SpeechEvent.Final("新音频指令"))
                        }
                    }
                },
                submitFinal = { LiveSubmitResult("rejected", "fallback") },
                updatePartial = {},
                captureConnectionBinding = {
                    session.currentConnectionBinding()?.also { capturedBindings += it }
                },
                submitFinalBound = { text, binding ->
                    val b = binding as? WebLiveConnectionBinding
                    if (b == null) LiveSubmitResult("rejected", "实时指令已结束")
                    else session.submitFinal(text, b)
                },
                updatePartialBound = { _, binding ->
                    (binding as? WebLiveConnectionBinding)?.let { session.updatePartial("", it) }
                },
            )
            try {
                assertTrue(session.start().ok)
                val openA = manager.open { } as? WebLiveAudioOpenResult.Ok
                    ?: error("audio open A failed")
                openA.handle.feedPcm16(byteArrayOf(1, 0, 2, 0))
                assertTrue("audio worker must accept old final", acceptEntered.await(3, TimeUnit.SECONDS))
                val oldBinding = capturedBindings.firstOrNull() as? WebLiveConnectionBinding
                    ?: error("old connection binding missing")
                assertTrue(session.stop().ok)
                assertTrue(session.start().ok)
                releaseAccept.countDown()
                val stale = session.submitFinal("旧音频指令", oldBinding)
                assertEquals("rejected", stale.action)
                session.updatePartial("旧音频部分", oldBinding)
                assertTrue("stale partial must be ignored", session.state.value.partial.isEmpty())
                Thread.sleep(120)
                assertTrue("old audio final must not write a task", h.db.listTasks().none { it.instruction == "旧音频指令" })
                manager.closeActive()
                val openB = manager.open { } as? WebLiveAudioOpenResult.Ok
                    ?: error("audio open B failed")
                openB.handle.feedPcm16(byteArrayOf(1, 0, 2, 0))
                waitUntil(5_000L) {
                    h.db.listTasks().any { it.instruction == "新音频指令" }
                }
                assertTrue("old audio text must stay absent", h.db.listTasks().none { it.instruction == "旧音频指令" })
            } finally {
                releaseAccept.countDown()
                runCatching { manager.closeActive() }
                runCatching { h.db.close() }
            }
        }
        // Closed audio connection flag rejects a late final even while a new session is active.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness(ScriptedProvider(listOf({ finishDecision("完成") })))
            val session = WebLiveSession(
                taskEngine = h.taskEngine,
                recordingController = RecordingController(SegmentSink {}),
                confirmationManager = h.confirmation,
            )
            val acceptEntered = CountDownLatch(1)
            val releaseAccept = CountDownLatch(1)
            val closeFlagSet = CountDownLatch(1)
            val releaseClose = CountDownLatch(1)
            val events = CopyOnWriteArrayList<WebLiveAudioEvent>()
            val manager = WebLiveAudioManager(
                webLiveActive = { session.active() },
                phoneLiveActive = { false },
                speechReady = { true },
                recognizerFactory = {
                    ScriptedDualStageRecognizer {
                        acceptEntered.countDown()
                        if (!releaseAccept.await(5, TimeUnit.SECONDS)) error("closed audio accept timeout")
                        listOf(SpeechEvent.Final("关闭后旧音频"))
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
            )
            var closeThread: Thread? = null
            try {
                assertTrue(session.start().ok)
                val open = manager.open { events += it } as? WebLiveAudioOpenResult.Ok
                    ?: error("closed audio open failed")
                open.handle.feedPcm16(byteArrayOf(1, 0, 2, 0))
                assertTrue("closed audio worker must accept", acceptEntered.await(3, TimeUnit.SECONDS))
                manager.afterCloseFlagSetHook = {
                    closeFlagSet.countDown()
                    if (!releaseClose.await(5, TimeUnit.SECONDS)) error("close release timeout")
                }
                closeThread = Thread({ manager.closeActive() }, "audio-close-h1806").apply {
                    isDaemon = true; start()
                }
                assertTrue("close must set closed flag", closeFlagSet.await(3, TimeUnit.SECONDS))
                releaseAccept.countDown()
                waitUntil(3_000L) {
                    events.any { it is WebLiveAudioEvent.Result && it.action == "rejected" }
                }
                assertTrue("closed connection final must be rejected", h.db.listTasks().isEmpty())
                releaseClose.countDown()
                closeThread.join(5_000)
                assertFalse("close thread must finish", closeThread.isAlive)
            } finally {
                manager.afterCloseFlagSetHook = null
                releaseAccept.countDown()
                releaseClose.countDown()
                closeThread?.join(2_000)
                runCatching { manager.closeActive() }
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun h1807StartingCancelCompensationFailureStaysNonTerminalUntilClosed() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val wf = workflowConfirmTap("wf_h1807", "启动取消收口流程")
        h.db.saveWorkflow(wf)
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_comp_h1807 BEFORE INSERT ON task_compensations " +
                "BEGIN SELECT RAISE(ABORT, 'intent write failed'); END",
        )
        val submitPaused = CountDownLatch(1)
        val releaseSubmit = CountDownLatch(1)
        var submitThread: Thread? = null
        var reopened: AppDatabase? = null
        try {
            h.taskEngine.beforeStartCommitHook = {
                if (Thread.currentThread().name == "submit-h1807") {
                    submitPaused.countDown()
                    if (!releaseSubmit.await(5, TimeUnit.SECONDS)) error("h1807 submit pause timeout")
                }
            }
            val submitResult = AtomicReference<McpSubmitResult?>()
            submitThread = Thread({
                submitResult.set(
                    h.taskEngine.submitMcp(
                        instruction = "执行 ${wf.name}",
                        queueIfBusy = false,
                        preferredTaskId = "t_h1807",
                    )
                )
            }, "submit-h1807").apply { isDaemon = true; start() }
            assertTrue("admission must pause before runner commit", submitPaused.await(3, TimeUnit.SECONDS))
            val internalId = h.db.getMcpTaskInternalId("t_h1807") ?: error("alias missing")
            assertEquals(TaskStatus.RUNNING, h.db.getTask(internalId)?.status)
            val receipt = h.taskEngine.cancelTaskByIdWithReceipt("t_h1807", "mcp_stop")
            assertEquals(TaskCancelStatus.PERSISTENCE_PENDING, receipt.status)
            assertFalse(receipt.accepted)
            assertEquals("mcp_stop", receipt.cancelReason)
            assertEquals("persistence_unavailable", receipt.errorCode)
            assertTrue(receipt.retryable)
            val journal = SharedPrefsCancelMarkerJournal(context)
            assertTrue("journal crash basis must be persisted", journal.snapshot().any { it.taskId == internalId })
            // Pending query stays non-terminal while compensation intent is blocked.
            val pendingStatus = h.taskEngine.statusFor("t_h1807") ?: error("pending status missing")
            assertEquals("failed", pendingStatus.status)
            assertEquals("persistence_unavailable", pendingStatus.errorCode)
            assertEquals("mcp_stop", pendingStatus.cancelReason)
            assertTrue(pendingStatus.compensationPending)
            assertFalse(pendingStatus.terminal)
            // Generic retries must not clear the marker or prematurely expose terminal CANCELLED.
            repeat(2) {
                val again = h.taskEngine.statusFor("t_h1807")
                assertTrue("status must stay non-terminal: $again", again != null && !again.terminal)
            }
            assertTrue("marker must survive generic retries", journal.snapshot().any { it.taskId == internalId })
            // Release the original submit thread while storage is still blocked.
            releaseSubmit.countDown()
            submitThread.join(5_000)
            assertFalse(submitThread.isAlive)
            assertTrue(
                "paused submit must not resurrect RUNNING row: ${h.db.getTask(internalId)?.status}",
                h.db.getTask(internalId)?.status != TaskStatus.RUNNING,
            )
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(internalId)?.status)
            assertEquals("mcp_stop", h.db.getTask(internalId)?.cancelReason)
            assertTrue("marker still required while intent unwritable", journal.snapshot().any { it.taskId == internalId })
            h.db.close()
            // Restart with the intent trigger still installed: fail-closed, then close once writable.
            val db2 = AppDatabase(context)
            reopened = db2
            val h2 = harness(database = db2)
            val restartedPending = h2.taskEngine.statusFor("t_h1807")
            assertNotNull("restart protection must be queryable", restartedPending)
            assertFalse("restart must stay non-terminal while intent blocked: $restartedPending", restartedPending!!.terminal)
            assertTrue(restartedPending.compensationPending)
            assertTrue("marker must survive restart while blocked", journal.snapshot().any { it.taskId == internalId })
            db2.writableDatabase.execSQL("DROP TRIGGER fail_comp_h1807")
            waitUntil(5_000L) {
                val s = h2.taskEngine.statusFor("t_h1807")
                s != null && s.terminal && s.status == "cancelled"
            }
            val settled = h2.taskEngine.statusFor("t_h1807") ?: error("restart settled status missing")
            assertEquals("cancelled", settled.status)
            assertEquals("mcp_stop", settled.cancelReason)
            val row = db2.getTask(internalId) ?: error("restart row missing")
            assertEquals(TaskStatus.CANCELLED, row.status)
            assertEquals("mcp_stop", row.cancelReason)
            assertFalse("must not become interrupted FAILED", row.errorCode == "interrupted")
            assertTrue("marker cleared after restart closure", journal.snapshot().isEmpty())
            assertTrue("compensation intent cleaned", db2.loadTaskCompensations().isEmpty())
        } finally {
            h.taskEngine.beforeStartCommitHook = null
            releaseSubmit.countDown()
            submitThread?.join(2_000)
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_h1807") }
            runCatching { reopened?.writableDatabase?.execSQL("DROP TRIGGER IF EXISTS fail_comp_h1807") }
            runCatching { reopened?.close() }
            runCatching { h.db.close() }
        }
    }

    // ------------------------------------------------------------------
    // M18-01/M18-02/M18-04: startup epoch/UI, fast stop, pill watcher
    // ------------------------------------------------------------------

    @Test
    fun m1801EpochLoadFailureDefersStartupWritesAndExposesUiUnavailable() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val now = System.currentTimeMillis()
        val seed = AppDatabase(context)
        assertEquals(1L, seed.clearAllData())
        seed.saveWorkflow(workflow("wf_m1801", "代次不可用流程"))
        seed.saveTask(
            TaskRecord(
                id = "task_m1801",
                source = TaskSource.APP.wire,
                instruction = "代次不可用历史",
                status = TaskStatus.SUCCEEDED,
                createdAt = 1L,
                startedAt = 1L,
                finishedAt = 2L,
                resultSummary = "完成",
            )
        )
        seed.saveLiveSession(
            LiveSessionRecord(
                id = "live_m1801",
                source = "web",
                status = TaskStatus.RUNNING,
                startedAt = now,
                createdAt = now,
            )
        )
        seed.saveMcpIdempotencyRecord(
            McpIdempotencyRecord(
                key = "K_m1801_exp",
                taskId = "t_m1801_exp",
                createdAt = now - 48 * 3600_000L,
                expiresAt = now - 3_600_000L,
            )
        )
        seed.writableDatabase.execSQL("ALTER TABLE app_metadata RENAME TO app_metadata_offline_m1801")
        seed.close()
        val container = AppContainer(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += scope
        try {
            assertTrue(
                "expired idempotency row must survive before epoch confirmation",
                container.db.loadMcpIdempotencyRecords().any { it.key == "K_m1801_exp" },
            )
            val liveBefore = container.db.getLiveSession("live_m1801")
                ?: error("live session must not be recovered before epoch confirmation")
            assertEquals(TaskStatus.RUNNING, liveBefore.status)
            assertNull(container.taskEngine.loadedDataEpoch())
            assertNotNull(container.taskEngine.dataEpochUnavailable())
            assertTrue(container.taskEngine.submitMcp("代次不可用提交", queueIfBusy = false) is McpSubmitResult.Error)

            val snapshots = UiDataSnapshots(container.db, container.taskEngine, scope)
            val initial = snapshots.state.value
            assertNotNull("initial UI state must expose epoch unavailable", initial.readFailure?.epochError)
            assertTrue(initial.workflows.workflows.isEmpty())
            assertTrue(initial.history.items.isEmpty())
            assertEquals(
                UiListAvailability.UNAVAILABLE,
                workflowListAvailability(initial.workflows, initial.readFailure),
            )
            runBlocking { snapshots.refresh().join() }
            val unavailable = snapshots.state.value
            assertNotNull("refresh must publish epoch failure", unavailable.readFailure?.epochError)
            assertTrue("unavailable refresh must not show cached workflows", unavailable.workflows.workflows.isEmpty())
            assertTrue("unavailable refresh must not show cached history", unavailable.history.items.isEmpty())
            assertEquals(
                UiListAvailability.UNAVAILABLE,
                workflowListAvailability(unavailable.workflows, unavailable.readFailure),
            )
            assertEquals(
                UiListAvailability.UNAVAILABLE,
                historyListAvailability(unavailable.history, unavailable.readFailure),
            )

            container.db.writableDatabase.execSQL("ALTER TABLE app_metadata_offline_m1801 RENAME TO app_metadata")
            assertNull("repaired epoch must unblock startup recovery", container.taskEngine.startupRecoveryUnavailable())
            assertEquals(1L, container.taskEngine.currentDataEpoch())
            assertTrue(
                "expired idempotency row pruned once epoch confirmed",
                container.db.loadMcpIdempotencyRecords().none { it.key == "K_m1801_exp" },
            )
            assertNull(
                "orphan live session recovered once epoch confirmed",
                container.db.getLiveSession("live_m1801"),
            )
            runBlocking { snapshots.retry().join() }
            val recovered = snapshots.state.value
            assertNull(recovered.readFailure)
            assertEquals(1L, recovered.epoch)
            assertEquals(UiListAvailability.OK, workflowListAvailability(recovered.workflows, recovered.readFailure))
            assertTrue(recovered.workflows.workflows.any { it.id == "wf_m1801" })
            assertTrue(recovered.history.items.any { it.id == "task_m1801" })
        } finally {
            runCatching { container.db.close() }
        }
    }

    @Test
    fun m1802RepeatedStopTaskReturnsFastWhileOtherCompensationBlocksWriteLock() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val now = System.currentTimeMillis()
        val seed = AppDatabase(context)
        seed.saveTask(
            TaskRecord(
                id = "r_m1802_x",
                source = TaskSource.MCP.wire,
                instruction = "待决补偿X",
                status = TaskStatus.CANCELLED,
                cancelReason = "mcp_stop",
                createdAt = 1L,
                startedAt = 1L,
                finishedAt = 2L,
                resultSummary = "终止",
            )
        )
        seed.saveMcpIdempotencyRecord(
            McpIdempotencyRecord(
                key = "K_m1802_x",
                taskId = "t_m1802_x",
                internalId = "r_m1802_x",
                createdAt = now,
                expiresAt = now + 24 * 3600_000L,
            )
        )
        seed.writableDatabase.execSQL(
            "CREATE TRIGGER fail_comp_m1802 BEFORE INSERT ON task_compensations " +
                "BEGIN SELECT RAISE(ABORT, 'intent fail'); END",
        )
        seed.close()
        val backing = SharedPrefsCancelMarkerJournal(context)
        backing.put(DurableCancelMarker(taskId = "r_m1802_x", source = "mcp_stop", externalId = "t_m1802_x", dataEpoch = 0L))
        val releaseA = CountDownLatch(1)
        val provider = ScriptedProvider(listOf({
            if (!releaseA.await(5, TimeUnit.SECONDS)) error("A provider timeout")
            finishDecision("完成")
        }))
        val h = harness(provider, database = AppDatabase(context), cancelMarkerJournal = backing)
        var firstStop: Thread? = null
        var submitThread: Thread? = null
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            assertTrue("X pending compensation missing", h.taskEngine.isCompensationPendingFor("t_m1802_x"))
            submitThread = submitInBackground("submit-m1802-a") {
                h.taskEngine.submitMcp("并发行进行中停止", queueIfBusy = false, preferredTaskId = "t_m1802")
            }
            waitUntil(3_000L) {
                val c = h.taskEngine.current.value
                c != null && c.id == "t_m1802" && c.isActive
            }
            h.taskEngine.beforeActiveCancelPersistHook = {
                if (Thread.currentThread().name == "stop-first-m1802") {
                    paused.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) error("first stop pause timeout")
                }
            }
            firstStop = Thread({
                runCatching { h.mcpServer.stopTaskForTest("t_m1802") }
            }, "stop-first-m1802").apply { isDaemon = true; start() }
            assertTrue("first stop must pause inside write lock", paused.await(3, TimeUnit.SECONDS))
            val startedAt = System.nanoTime()
            val second = mcpPayload(h.mcpServer.stopTaskForTest("t_m1802"))
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue("second stop_task must return promptly, elapsed=${elapsedMs}ms", elapsedMs < 1_000L)
            assertEquals("false", second["cancel_accepted"]?.jsonPrimitive?.contentOrNull)
            assertEquals("false", second["terminal"]?.jsonPrimitive?.contentOrNull)
            assertTrue(
                "second stop receipt must stay in-progress: $second",
                second["status"]?.jsonPrimitive?.contentOrNull != "cancelled",
            )
            release.countDown()
            firstStop.join(5_000)
            assertFalse("first stop must finish", firstStop.isAlive)
        } finally {
            h.taskEngine.beforeActiveCancelPersistHook = null
            release.countDown()
            releaseA.countDown()
            firstStop?.join(2_000)
            submitThread?.join(2_000)
            runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_comp_m1802") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun m1804VoiceCancelPillAutoSettlesAndHandlesFinalPersistenceFailure() {
        // Success path: automatic production watcher settles the pill without manual refresh.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val entered = CountDownLatch(1)
            val releaseTask = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                entered.countDown()
                if (!releaseTask.await(5, TimeUnit.SECONDS)) error("voice provider timeout")
                finishDecision("完成")
            }))
            val h = harness(provider)
            val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
            voice.prepareLiveSessionForTest()
            var submitThread: Thread? = null
            val finalizePaused = CountDownLatch(1)
            val releaseFinalize = CountDownLatch(1)
            try {
                submitThread = submitInBackground("submit-m1804-a") {
                    h.taskEngine.submit(
                        "实时取消胶囊任务",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("实时取消胶囊任务", "instruction"),
                    )
                }
                assertTrue("voice provider must start", entered.await(3, TimeUnit.SECONDS))
                val once = AtomicBoolean(false)
                h.taskEngine.beforeFinalizePublishHook = {
                    if (once.compareAndSet(false, true)) {
                        finalizePaused.countDown()
                        if (!releaseFinalize.await(5, TimeUnit.SECONDS)) error("finalize pause timeout")
                    }
                }
                voice.stopTaskFromUi("app_stop")
                assertEquals("requested", voice.state.value.cancelState)
                releaseTask.countDown()
                assertTrue("finalize must pause before publish", finalizePaused.await(3, TimeUnit.SECONDS))
                Thread.sleep(140)
                assertEquals("watcher must not settle before persisted terminal", "requested", voice.state.value.cancelState)
                releaseFinalize.countDown()
                // No manual updateTaskBackedStatus call: production watcher must update StateFlow.
                waitUntil(5_000L) {
                    voice.state.value.cancelState == "cancelled" && voice.state.value.ended
                }
                assertTrue(
                    "pill label must settle automatically: ${voice.state.value.statusLabel}",
                    voice.state.value.statusLabel.contains("已终止"),
                )
            } finally {
                h.taskEngine.beforeFinalizePublishHook = null
                releaseFinalize.countDown()
                releaseTask.countDown()
                submitThread?.join(2_000)
                runCatching { h.db.close() }
            }
        }
        // Final save failure: automatic watcher transitions requested -> persistence_pending.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val entered = CountDownLatch(1)
            val releaseTask = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                entered.countDown()
                if (!releaseTask.await(5, TimeUnit.SECONDS)) error("voice failure timeout")
                finishDecision("完成")
            }))
            val h = harness(provider)
            val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
            voice.prepareLiveSessionForTest()
            var submitThread: Thread? = null
            try {
                submitThread = submitInBackground("submit-m1804-fail") {
                    h.taskEngine.submit(
                        "实时取消失败任务",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("实时取消失败任务", "instruction"),
                    )
                }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                voice.stopTaskFromUi("app_stop")
                assertEquals("requested", voice.state.value.cancelState)
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_task_update_m1804 BEFORE UPDATE ON tasks " +
                        "BEGIN SELECT RAISE(ABORT, 'final save failed'); END",
                )
                releaseTask.countDown()
                waitUntil(5_000L) { voice.state.value.cancelState == "persistence_pending" }
                val failed = voice.state.value
                assertFalse("failed cancel must not claim ended", failed.ended)
                assertFalse(failed.statusLabel.contains("已终止"))
                assertTrue(
                    "failure detail must be surfaced: ${failed.cancelMessage}",
                    !failed.cancelMessage.isNullOrBlank(),
                )
            } finally {
                releaseTask.countDown()
                submitThread?.join(2_000)
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_update_m1804") }
                runCatching { h.db.close() }
            }
        }
    }

    // ------------------------------------------------------------------
    // M18-03/M18-05/M18-06: stop targets, scheduler, stale cache safety
    // ------------------------------------------------------------------

    @Test
    fun m1803VoiceNotificationAndWebStopBindFrozenTargets() {
        // Voice UI stop frozen on A: A ends and B starts before cancel -> B untouched.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseA = CountDownLatch(1)
            val releaseB = CountDownLatch(1)
            val provider = ScriptedProvider(listOf(
                {
                    if (!releaseA.await(5, TimeUnit.SECONDS)) error("A timeout")
                    finishDecision("A 完成")
                },
                {
                    if (!releaseB.await(5, TimeUnit.SECONDS)) error("B timeout")
                    finishDecision("B 完成")
                },
            ))
            val h = harness(provider)
            val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
            voice.prepareLiveSessionForTest()
            var submitA: Thread? = null
            var submitB: Thread? = null
            var stopThread: Thread? = null
            val paused = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                submitA = submitInBackground("submit-m1803-a") {
                    h.taskEngine.submit(
                        "语音A",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("语音A", "instruction"),
                    )
                }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                val idA = h.taskEngine.current.value?.id ?: error("A id missing")
                voice.beforeUiStopCancelHook = {
                    paused.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) error("ui stop pause timeout")
                }
                stopThread = Thread({ voice.stopTaskFromUi("app_stop") }, "ui-stop-m1803").apply {
                    isDaemon = true; start()
                }
                assertTrue("UI stop must pause after freezing A", paused.await(3, TimeUnit.SECONDS))
                releaseA.countDown()
                waitUntil(5_000L) { !h.taskEngine.isBusy && !h.gate.isHeld() }
                submitB = submitInBackground("submit-m1803-b") {
                    h.taskEngine.submit(
                        "语音B",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("语音B", "instruction"),
                    )
                }
                waitUntil(3_000L) {
                    val c = h.taskEngine.current.value
                    c != null && c.id != idA && c.isActive
                }
                val idB = h.taskEngine.current.value?.id ?: error("B id missing")
                release.countDown()
                stopThread.join(5_000)
                assertFalse("UI stop must finish", stopThread.isAlive)
                val activeB = h.taskEngine.current.value ?: error("B disappeared")
                assertEquals("frozen UI stop must not cancel successor B", idB, activeB.id)
                assertTrue("B must remain active", activeB.isActive)
                assertTrue("B transcript must not receive A stop line", activeB.voiceTranscripts.none { it.kind == "stop" })
                releaseB.countDown()
                waitUntil(5_000L) { h.taskEngine.statusFor(idB)?.terminal == true }
                val rowB = h.db.getTask(idB) ?: error("B row missing")
                assertTrue(
                    "B persisted history must not contain A stop line",
                    rowB.voiceTranscripts.none { it.kind == "stop" || it.text.contains("终止操作") },
                )
            } finally {
                voice.beforeUiStopCancelHook = null
                releaseA.countDown()
                releaseB.countDown()
                release.countDown()
                stopThread?.join(2_000)
                submitA?.join(2_000)
                submitB?.join(2_000)
                runCatching { h.db.close() }
            }
        }
        // Voice retry bound to failed A never writes A's stop phrase into successor B history.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseA = CountDownLatch(1)
            val releaseB = CountDownLatch(1)
            val provider = ScriptedProvider(listOf(
                {
                    if (!releaseA.await(5, TimeUnit.SECONDS)) error("retry A timeout")
                    finishDecision("A 完成")
                },
                {
                    if (!releaseB.await(5, TimeUnit.SECONDS)) error("retry B timeout")
                    finishDecision("B 完成")
                },
            ))
            val backing = SharedPrefsCancelMarkerJournal(context)
            val failPut = AtomicBoolean(true)
            val journal = failingJournal(backing, failPut, AtomicBoolean(false))
            val h = harness(provider, cancelMarkerJournal = journal)
            val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
            voice.prepareLiveSessionForTest()
            var submitA: Thread? = null
            var submitB: Thread? = null
            try {
                submitA = submitInBackground("submit-m1803-retry-a") {
                    h.taskEngine.submit(
                        "语音A重试",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("语音A重试", "instruction"),
                    )
                }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                val idA = h.taskEngine.current.value?.id ?: error("retry A id missing")
                h.db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_task_update_m1803 BEFORE UPDATE ON tasks " +
                        "BEGIN SELECT RAISE(ABORT, 'update failed'); END",
                )
                voice.stopTaskFromUi("app_stop")
                assertEquals("persistence_pending", voice.state.value.cancelState)
                assertEquals(idA, voice.state.value.lastCancelReceipt?.taskId)
                releaseA.countDown()
                waitUntil(5_000L) { !h.gate.isHeld() }
                h.db.writableDatabase.execSQL("DROP TRIGGER fail_task_update_m1803")
                failPut.set(false)
                submitB = submitInBackground("submit-m1803-retry-b") {
                    h.taskEngine.submit(
                        "语音B重试",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("语音B重试", "instruction"),
                    )
                }
                waitUntil(3_000L) {
                    val c = h.taskEngine.current.value
                    c != null && c.id != idA && c.isActive
                }
                val idB = h.taskEngine.current.value?.id ?: error("retry B id missing")
                // Retry A while B is active: B stays active and receives no A stop phrase.
                voice.stopTaskFromUi("app_stop")
                val currentB = h.taskEngine.current.value
                assertEquals("retry A must not cancel B", idB, currentB?.id)
                assertTrue("B must remain active after retry A", currentB?.isActive == true)
                assertTrue(
                    "B live transcript must not get A stop line",
                    currentB!!.voiceTranscripts.none { it.kind == "stop" },
                )
                releaseB.countDown()
                waitUntil(5_000L) { h.taskEngine.statusFor(idB)?.terminal == true }
                val rowB = h.db.getTask(idB) ?: error("retry B row missing")
                assertTrue(
                    "B persisted history must not contain A stop line: ${rowB.voiceTranscripts}",
                    rowB.voiceTranscripts.none { it.kind == "stop" || it.text.contains("终止操作") },
                )
                waitUntil(5_000L) { h.taskEngine.statusFor(idA)?.terminal == true }
                assertEquals("cancelled", h.taskEngine.statusFor(idA)?.status)
                assertEquals("app_stop", h.db.getTask(idA)?.cancelReason)
            } finally {
                releaseA.countDown()
                releaseB.countDown()
                failPut.set(false)
                submitA?.join(2_000)
                submitB?.join(2_000)
                runCatching { h.db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_update_m1803") }
                runCatching { h.db.close() }
            }
        }
        // Notification stop chooses ONE frozen execution owner; successor automation B survives.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseA = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                if (!releaseA.await(5, TimeUnit.SECONDS)) error("notify A timeout")
                finishDecision("A 完成")
            }))
            val h = harness(provider)
            val voice = VoiceManager(context, h.taskEngine, h.settings, SpeechModelManager(context))
            var submitA: Thread? = null
            var notifyThread: Thread? = null
            val resolvePaused = CountDownLatch(1)
            val releaseResolve = CountDownLatch(1)
            try {
                installConfirmTapElement()
                val wf = workflowConfirmTap("wf_m1803_notify", "通知单所有者流程")
                h.db.saveWorkflow(wf)
                submitA = submitInBackground("submit-m1803-notify-a") {
                    h.taskEngine.submit(
                        "通知任务A",
                        TaskSource.VOICE,
                        voiceLine = VoiceLine("通知任务A", "instruction"),
                    )
                }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                dev.droidcue.app.service.ControlReceiver.beforeVoiceStopRunnerResolveHook = {
                    resolvePaused.countDown()
                    if (!releaseResolve.await(5, TimeUnit.SECONDS)) error("notify resolve pause timeout")
                }
                notifyThread = Thread({
                    dev.droidcue.app.service.ControlReceiver().handleVoiceStopAction(
                        voice,
                        h.taskEngine,
                        h.runner,
                    )
                }, "notify-m1803").apply { isDaemon = true; start() }
                assertTrue("notification owner freeze hook must fire", resolvePaused.await(3, TimeUnit.SECONDS))
                releaseA.countDown()
                waitUntil(5_000L) { !h.taskEngine.isBusy && !h.gate.isHeld() }
                val bStart = h.taskEngine.submitMcp(
                    "执行 ${wf.name}",
                    queueIfBusy = false,
                    preferredTaskId = "t_m1803_b",
                )
                assertTrue("successor automation B must start: $bStart", bStart is McpSubmitResult.Started)
                val deadlineConfirm = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadlineConfirm &&
                    (h.confirmation.pending.value == null || h.runner.current.value?.isActive != true)
                ) {
                    Thread.sleep(10)
                }
                val runB = h.runner.current.value ?: error("automation B run missing")
                assertTrue("automation B must be active", runB.isActive)
                val reqB = h.confirmation.pending.value ?: error("automation B confirmation missing")
                releaseResolve.countDown()
                notifyThread.join(5_000)
                assertFalse("notification thread must finish", notifyThread.isAlive)
                val afterB = h.runner.current.value ?: error("automation B disappeared")
                assertEquals("notification must not cancel successor B", runB.id, afterB.id)
                assertTrue("automation B must remain active", afterB.isActive)
                assertNotNull("automation B confirmation must remain pending", h.confirmation.pending.value)
                h.confirmation.takeOver(instanceId = reqB.instanceId)
                waitUntil(5_000L) { h.runner.current.value?.isActive != true && !h.gate.isHeld() }
            } finally {
                dev.droidcue.app.service.ControlReceiver.beforeVoiceStopRunnerResolveHook = null
                releaseA.countDown()
                releaseResolve.countDown()
                notifyThread?.join(2_000)
                submitA?.join(2_000)
                runCatching { h.db.close() }
            }
        }
        // Web stop binds the released sessionId; a regular Web submission is never cancelled.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val releaseB = CountDownLatch(1)
            val provider = ScriptedProvider(listOf({
                if (!releaseB.await(5, TimeUnit.SECONDS)) error("web B timeout")
                finishDecision("普通网页完成")
            }))
            val h = harness(provider)
            val session = WebLiveSession(
                taskEngine = h.taskEngine,
                recordingController = RecordingController(SegmentSink {}),
                confirmationManager = h.confirmation,
            )
            var stopThread: Thread? = null
            var submitThread: Thread? = null
            val paused = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                assertTrue(session.start().ok)
                session.afterStopOwnershipReleaseHook = {
                    paused.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) error("web stop pause timeout")
                }
                val stopResult = AtomicReference<LiveStopResult?>()
                stopThread = Thread({
                    stopResult.set(session.stop())
                }, "web-stop-m1803").apply { isDaemon = true; start() }
                assertTrue("web stop must pause after ownership release", paused.await(3, TimeUnit.SECONDS))
                submitThread = submitInBackground("submit-m1803-web") {
                    h.taskEngine.submit("普通网页提交", TaskSource.WEB)
                }
                waitUntil(3_000L) { h.taskEngine.current.value?.isActive == true }
                val idB = h.taskEngine.current.value?.id ?: error("web B id missing")
                release.countDown()
                stopThread.join(5_000)
                assertFalse("web stop must finish", stopThread.isAlive)
                val stopped = stopResult.get() ?: error("web stop result missing")
                assertTrue("web stop must succeed: $stopped", stopped.ok)
                assertFalse("web stop must not claim cancelled foreign task", stopped.cancelledTask)
                val activeB = h.taskEngine.current.value ?: error("regular web task disappeared")
                assertEquals(idB, activeB.id)
                assertTrue("regular web submission must remain active", activeB.isActive)
                releaseB.countDown()
                waitUntil(5_000L) { h.taskEngine.statusFor(idB)?.terminal == true }
                assertTrue(
                    "regular web task must finish normally: ${h.taskEngine.statusFor(idB)}",
                    h.taskEngine.statusFor(idB)?.status in listOf("succeeded", "done_unverified"),
                )
            } finally {
                session.afterStopOwnershipReleaseHook = null
                releaseB.countDown()
                release.countDown()
                stopThread?.join(2_000)
                submitThread?.join(2_000)
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun m1805SchedulerPatrolValidatesInstancesAndClearRevokesInstallFailures() {
        // Stale instance must never be rearmed by patrol.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            try {
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                val now = System.currentTimeMillis()
                val wf = workflow("wf_m1805_stale", "过期重装", enabled = true, atMillis = now + 3_600_000L)
                h.db.saveWorkflow(wf)
                scheduler.armHook = { throw IllegalStateException("initial install fail") }
                assertFalse(scheduler.schedule(wf, now = now))
                assertTrue(scheduler.alarmInstallPending(wf.id))
                val armCalls = AtomicInteger(0)
                scheduler.armHook = {
                    armCalls.incrementAndGet()
                    throw IllegalStateException("stale arm must not run")
                }
                val edited = wf.copy(name = "已修改流程", version = wf.version + 1, updatedAt = wf.updatedAt + 100L)
                h.db.saveWorkflow(edited)
                scheduler.checkMissedRuns(now = now + 1_000L)
                assertEquals("patrol must not rearm stale instance", 0, armCalls.get())
                assertNull("stale plan must be removed", scheduler.scheduledAt(wf.id))
                assertFalse("stale install failure must be revoked with plan", scheduler.alarmInstallPending(wf.id))
                assertNull(scheduler.alarmInstallError())
            } finally {
                runCatching { h.db.close() }
            }
        }
        // Explicit retry distinguishes read errors from real deletion and stale plans.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            try {
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                val now = System.currentTimeMillis()
                val wf = workflow("wf_m1805_read", "读取异常保留失败", enabled = true, atMillis = now + 3_600_000L)
                h.db.saveWorkflow(wf)
                scheduler.armHook = { throw IllegalStateException("install fail") }
                assertFalse(scheduler.schedule(wf, now = now))
                assertTrue(scheduler.alarmInstallPending(wf.id))
                val persistedAt = scheduler.scheduledAt(wf.id)
                scheduler.armHook = null
                h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_offline_m1805")
                try {
                    assertFalse("read error must not report success", scheduler.retryPendingAlarmInstalls())
                    assertTrue("read error must preserve failure registration", scheduler.alarmInstallPending(wf.id))
                    assertNotNull(scheduler.alarmInstallError())
                } finally {
                    h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_m1805 RENAME TO workflows")
                }
                assertTrue("retry after recovery succeeds", scheduler.retryPendingAlarmInstalls())
                assertFalse(scheduler.alarmInstallPending(wf.id))
                assertNull(scheduler.alarmInstallError())
                assertEquals("reinstall keeps original scheduledAt", persistedAt, scheduler.scheduledAt(wf.id))
            } finally {
                runCatching { h.db.close() }
            }
        }
        // Next-fire install failure is retried by patrol; missed-run advance failure too.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            try {
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                val now = System.currentTimeMillis()
                val wf = WorkflowDefinition(
                    id = "wf_m1805_interval",
                    name = "间隔流程",
                    enabled = true,
                    trigger = Trigger(type = "schedule", kind = "interval", intervalMinutes = 60),
                    steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
                )
                h.db.saveWorkflow(wf)
                assertTrue(scheduler.schedule(wf, now = now))
                val persisted = SharedPrefsScheduledTriggerPersistence(context).snapshot()[wf.id]
                    ?: error("persisted instance missing")
                scheduler.armHook = { throw IllegalStateException("next arm fail") }
                val fire = scheduler.onScheduledFire(
                    wf.id,
                    persisted.scheduledAt,
                    persisted.token,
                    now = persisted.scheduledAt + 1_000L,
                )
                assertTrue("normal fire must consume due instance: $fire", fire is ScheduledFireResult.Due)
                assertTrue("next install failure must be recorded", scheduler.alarmInstallPending(wf.id))
                scheduler.armHook = null
                scheduler.checkMissedRuns(now = persisted.scheduledAt + 2_000L)
                assertFalse("patrol must clear valid instance install failure", scheduler.alarmInstallPending(wf.id))
                val alarmShadow = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java) as AlarmManager)
                assertTrue(
                    "patrol must install the retried alarm: ${alarmShadow.scheduledAlarms}",
                    alarmShadow.scheduledAlarms.isNotEmpty(),
                )

                // Missed-run advance arm failure also stays retryable.
                val wfMissed = wf.copy(id = "wf_m1805_missed", name = "漏跑推进失败流程")
                h.db.saveWorkflow(wfMissed)
                val staleAt = now - 60 * 60_000L
                SharedPrefsScheduledTriggerPersistence(context).write(
                    ScheduledTriggerInstance(
                        workflowId = wfMissed.id,
                        scheduledAt = staleAt,
                        token = "trg_m1805_old",
                        workflowVersion = wfMissed.version,
                        workflowUpdatedAt = wfMissed.updatedAt,
                    )
                )
                scheduler.armHook = { throw IllegalStateException("missed next arm fail") }
                scheduler.checkMissedRuns(now = now)
                assertTrue("missed advance arm failure must be recorded", scheduler.alarmInstallPending(wfMissed.id))
                val advancedAt = scheduler.scheduledAt(wfMissed.id) ?: error("missed next instance missing")
                assertTrue("missed instance must advance", advancedAt > now)
                scheduler.armHook = null
                scheduler.checkMissedRuns(now = now + 1_000L)
                assertFalse("patrol must retry missed-advanced instance", scheduler.alarmInstallPending(wfMissed.id))
            } finally {
                runCatching { h.db.close() }
            }
        }
        // Clear-all-data revokes old-generation alarm install failure state.
        run {
            val context = app()
            context.deleteDatabase("droidcue.db")
            clearAllTestPrefs(context)
            val h = harness()
            try {
                val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
                val now = System.currentTimeMillis()
                val wf = workflow("wf_m1805_clear", "清除安装失败", enabled = true, atMillis = now + 3_600_000L)
                h.db.saveWorkflow(wf)
                scheduler.armHook = { throw IllegalStateException("clear install fail") }
                assertFalse(scheduler.schedule(wf, now = now))
                assertTrue(scheduler.alarmInstallPending(wf.id))
                h.taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }
                val receipt = h.taskEngine.resetAfterDataCleared()
                assertTrue("clear must succeed: ${receipt.error}", receipt.cleared)
                assertFalse("clear must revoke old alarm install failure", scheduler.alarmInstallPending(wf.id))
                assertNull(scheduler.alarmInstallError())
            } finally {
                runCatching { h.db.close() }
            }
        }
    }

    @Test
    fun m1806StaleCacheMutationsFailSafelyAndSuccessSideStillWorks() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        clearAllTestPrefs(context)
        val h = harness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        createdScopes += scope
        val snapshots = UiDataSnapshots(h.db, h.taskEngine, scope)
        val scheduler = WorkflowScheduler(context, h.db, dataBarrier = h.taskEngine)
        try {
            val wf = workflow("wf_m1806", "缓存安全流程")
            h.db.saveWorkflow(wf)
            h.db.saveTask(
                TaskRecord(
                    id = "task_m1806",
                    source = TaskSource.APP.wire,
                    instruction = "历史记录",
                    status = TaskStatus.SUCCEEDED,
                    createdAt = 1L,
                    startedAt = 1L,
                    finishedAt = 2L,
                    resultSummary = "完成",
                )
            )
            runBlocking { snapshots.refresh().join() }
            val epoch = snapshots.state.value.epoch
            assertEquals(
                UiListAvailability.OK,
                workflowListAvailability(snapshots.workflows.value, snapshots.readFailure.value),
            )
            h.db.writableDatabase.execSQL("ALTER TABLE workflows RENAME TO workflows_offline_m1806")
            try {
                runBlocking { snapshots.refresh().join() }
                val failure = snapshots.readFailure.value ?: error("workflow failure missing")
                assertEquals(
                    UiListAvailability.STALE_CACHE,
                    workflowListAvailability(snapshots.workflows.value, failure),
                )
                val outcome = WorkflowUiActions.saveWorkflow(
                    barrier = h.taskEngine,
                    db = h.db,
                    scheduler = scheduler,
                    workflow = wf.copy(name = "不应写入", updatedAt = wf.updatedAt + 1L),
                    epoch = epoch,
                    schedule = false,
                )
                assertFalse("stale-cache save must fail safely instead of throwing", outcome.saved)
                assertNotNull(outcome.error)
                assertFalse(
                    "stale-cache delete must fail safely instead of throwing",
                    WorkflowUiActions.deleteWorkflow(h.taskEngine, h.db, scheduler, wf.id, epoch),
                )
            } finally {
                h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_m1806 RENAME TO workflows")
            }
            h.db.writableDatabase.execSQL("ALTER TABLE tasks RENAME TO tasks_offline_m1806")
            try {
                runBlocking { snapshots.refresh().join() }
                val failure = snapshots.readFailure.value ?: error("history failure missing")
                assertEquals(
                    UiListAvailability.STALE_CACHE,
                    historyListAvailability(snapshots.history.value, failure),
                )
                assertFalse(
                    "stale-cache history delete must fail safely instead of throwing",
                    WorkflowUiActions.deleteHistoryRecord(
                        h.taskEngine, h.db, RecordKind.TASK, "task_m1806", epoch,
                    ),
                )
            } finally {
                h.db.writableDatabase.execSQL("ALTER TABLE tasks_offline_m1806 RENAME TO tasks")
            }
            runBlocking { snapshots.retry().join() }
            assertNull("restored storage refresh must clear read failure", snapshots.readFailure.value)
            val saved = WorkflowUiActions.saveWorkflow(
                barrier = h.taskEngine,
                db = h.db,
                scheduler = scheduler,
                workflow = wf.copy(name = "正常保存", updatedAt = wf.updatedAt + 2L),
                epoch = epoch,
                schedule = false,
            )
            assertTrue("healthy save must still work: ${saved.error}", saved.saved)
            assertEquals("正常保存", h.db.getWorkflow(wf.id)?.name)
            assertTrue(
                "healthy history delete must still work",
                WorkflowUiActions.deleteHistoryRecord(
                    h.taskEngine, h.db, RecordKind.TASK, "task_m1806", epoch,
                ),
            )
            assertNull(h.db.getTask("task_m1806"))
        } finally {
            runCatching { h.db.writableDatabase.execSQL("ALTER TABLE workflows_offline_m1806 RENAME TO workflows") }
            runCatching { h.db.writableDatabase.execSQL("ALTER TABLE tasks_offline_m1806 RENAME TO tasks") }
            runCatching { h.db.close() }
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
            // JVM HTTPS tests later in the same worker use the production JDK provider path.
            java.security.Security.getProviders()
                .map { it.name }
                .filter { it !in securityProviderNames }
                .forEach { java.security.Security.removeProvider(it) }
        }
    }
}
