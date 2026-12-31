package dev.droidcue.app

import android.app.Application
import android.graphics.Rect
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.PageContextEvidence
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.VisibleWindowPackages
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.context.ContextInjector
import dev.droidcue.app.context.ContextInstructionResolver
import dev.droidcue.app.context.ContextRouteKind
import dev.droidcue.app.context.ContextScreenBridge
import dev.droidcue.app.context.ContextScreenSnapshot
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.record.SegmentSink
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.service.TaskForegroundService
import dev.droidcue.app.task.ActiveTaskState
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationChannel
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.LiveInstructionClassifier
import dev.droidcue.app.task.LiveInstructionRouter
import dev.droidcue.app.task.LiveRouteResult
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.voice.SpeechModelManager
import dev.droidcue.app.voice.VoiceManager
import dev.droidcue.app.web.WebLiveSession
import dev.droidcue.app.web.WebLiveTextPolicy
import dev.droidcue.app.web.WebLiveTextPreRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * End-to-end pause/resume/cancel semantics on the real TaskEngine + AgentEngine + router chain,
 * plus the phone voice, web live and overlay-source entry paths.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PauseResumeIntegrationTest {
    private val createdScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
        createdScopes.forEach { runCatching { it.cancel() } }
        createdScopes.clear()
        TaskForegroundService.resetStateForTest()
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) error("condition timeout after ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }

    private fun finishDecision(summary: String = "完成") = ModelDecision(
        null,
        listOf(ModelToolCall("finish_1", "finish", buildJsonObject { put("summary", summary) })),
    )

    private fun waitCall(ms: Int, id: String = "wait_1") = ModelDecision(
        null,
        listOf(ModelToolCall(id, "wait", buildJsonObject { put("ms", ms) })),
    )

    private fun tapCall(elementId: Int, id: String = "tap_1") = ModelDecision(
        null,
        listOf(
            ModelToolCall(
                id,
                "tap",
                buildJsonObject { put("snapshotId", "s1"); put("elementId", elementId) },
            )
        ),
    )

    private class TestProvider(
        private val completeHandler: suspend () -> String = { "append" },
        private val decideHandler: suspend (ModelTurn, Int) -> ModelDecision,
    ) : ModelProvider {
        override val displayName: String = "pause-test"
        val decideCalls = AtomicInteger(0)
        val instructions = CopyOnWriteArrayList<String>()

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            instructions += turn.instruction
            return decideHandler(turn, decideCalls.getAndIncrement())
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = completeHandler()
    }

    private class PauseService : DroidCueAccessibilityService() {
        val taps = CopyOnWriteArrayList<Int>()
        val launched = CopyOnWriteArrayList<String>()
        @Volatile var foregroundHistory: List<String> = listOf(PACKAGE)
        @Volatile var beforeTapHook: (() -> Unit)? = null
        @Volatile private var seq = 0
        @Volatile private var pageText = "聊天"

        private val baseElements = listOf(
            ScreenElement(
                id = 4, text = "聊天", description = "", hint = "", viewId = "tv_status",
                className = "android.widget.TextView", bounds = Rect(0, 200, 500, 260),
                clickable = false, longClickable = false, scrollable = false, editable = false,
                checkable = false, checked = false, enabled = true, packageName = PACKAGE,
            ),
            ScreenElement(
                id = 2, text = "发送", description = "", hint = "", viewId = "btn_send",
                className = "android.widget.Button", bounds = Rect(800, 0, 1000, 100),
                clickable = true, longClickable = false, scrollable = false, editable = false,
                checkable = false, checked = false, enabled = true, packageName = PACKAGE,
            ),
        )

        private fun snapshot(): UiSnapshot = UiSnapshot(
            id = "s1",
            packageName = PACKAGE,
            windowPackages = listOf(PACKAGE),
            width = 1000,
            height = 1000,
            rotation = 0,
            timestamp = 1L,
            elements = baseElements.map { if (it.id == 4) it.copy(text = pageText) else it },
            pageText = pageText,
            fingerprint = "fp-$seq",
            busy = false,
            hasSensitiveField = false,
            secureProbed = true,
            windowIdentity = "id=1|title=Chat|class=ChatActivity",
            windowVersion = 1L,
            contentVersion = (seq + 1).toLong(),
        )

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String = PACKAGE
        override fun lastForegroundPackage(): String = PACKAGE
        override fun recentForegroundPackages(): List<String> = foregroundHistory
        override fun visibleWindowPackages(): List<String> = listOf(PACKAGE)
        override fun readVisibleWindowPackages(): VisibleWindowPackages =
            VisibleWindowPackages(true, listOf(PACKAGE))

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult = CaptureResult.Ok(snapshot())

        override suspend fun returnToForeground(
            packageName: String,
            timeoutMs: Long,
            guard: ActionDispatchGuard?,
            deadlineElapsedMs: Long?,
        ): Boolean = true

        override suspend fun observePageContextEvidence(
            expectedPackage: String,
            target: ElementTargetSpec?,
        ): PageContextEvidence = PageContextEvidence(
            fingerprint = "ctx-$pageText",
            hasSemanticEvidence = true,
            complete = true,
        )

        override suspend fun performTapElement(
            element: ScreenElement,
            preferGesture: Boolean,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            if (guard?.isCancelled?.invoke() == true) return ActionResult.Failure("cancelled", cancelled = true)
            if (guard?.isBudgetExpired?.invoke() == true) return ActionResult.Failure("任务超时")
            beforeTapHook?.invoke()
            taps += element.id
            seq++
            pageText = if (element.id == 2) "已发送" else "聊天"
            return ActionResult.Success("已点击", dispatched = true)
        }

        override suspend fun launchApp(
            packageName: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            launched += packageName
            return ActionResult.Success("已启动", dispatched = true)
        }

        companion object {
            const val PACKAGE = "com.example.chat"
        }
    }

    /** Monotonic clock advancing with real time plus a test-controlled offset (simulated long pauses). */
    private class TestClock {
        private val startNanos = System.nanoTime()
        private val offsetMs = AtomicLong(0L)
        fun now(): Long = (System.nanoTime() - startNanos) / 1_000_000L + offsetMs.get()
        fun advance(ms: Long) {
            offsetMs.addAndGet(ms)
        }
    }

    private data class Harness(
        val context: Application,
        val db: AppDatabase,
        val settings: SettingsStore,
        val secure: SecureStore,
        val confirmation: ConfirmationManager,
        val gate: ExecutionGate,
        val provider: TestProvider,
        val service: PauseService,
        val taskEngine: TaskEngine,
        val clock: TestClock,
        val scope: CoroutineScope,
        val resolver: ContextInstructionResolver,
        val router: LiveInstructionRouter,
    )

    private fun harness(
        provider: TestProvider,
        clock: TestClock = TestClock(),
        appSettings: AppSettings? = null,
    ): Harness {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("droidcue.db")
        val db = AppDatabase(context)
        val settings = SettingsStore(context)
        if (appSettings != null) settings.update { appSettings }
        val secure = SecureStore(context)
        val confirmation = ConfirmationManager(clock = { clock.now() })
        val gate = ExecutionGate()
        val service = Robolectric.buildService(PauseService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val agent = AgentEngine(
            settings, secure, SafetyGate(), factory, null,
            elapsedClock = { clock.now() },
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
            pauseGateClock = { clock.now() },
        )
        val resolver = ContextInstructionResolver(
            stateProvider = { taskEngine.contextState.current() },
            epochProvider = { taskEngine.currentDataEpoch() },
            screenProvider = { ContextScreenBridge.current() },
        )
        val router = LiveInstructionRouter(taskEngine, null, resolver)
        return Harness(context, db, settings, secure, confirmation, gate, provider, service, taskEngine, clock, scope, resolver, router)
    }

    private fun submitAndWaitActive(h: Harness, instruction: String, source: TaskSource = TaskSource.VOICE): String {
        val submitted = h.taskEngine.submit(instruction, source)
        assertTrue("task must start: $submitted", submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        waitUntil(3_000L) { h.taskEngine.current.value?.id == id && h.taskEngine.current.value?.isActive == true }
        return id
    }

    @Test
    fun pauseWordsSuspendSameTaskAndCancelWordsStillTerminate() = runBlocking {
        val gate = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { turn, _ ->
            if (turn.instruction.startsWith("看看页面")) gate.await() else finishDecision()
        }
        val h = harness(provider)
        try {
            val taskId = submitAndWaitActive(h, "看看页面")
            waitUntil(3_000L) { provider.decideCalls.get() >= 1 }
            // Every short pause word pauses (never cancels/appends/new task) and "继续" resumes it.
            for (pauseWord in listOf("停下", "停", "停一下", "暂停", "等一下", "先别动", "慢着")) {
                val active = h.taskEngine.current.value ?: error("active missing")
                val paused = h.router.routeActive(active, pauseWord, TaskSource.VOICE)
                assertTrue("expected Paused for $pauseWord, got=$paused", paused is LiveRouteResult.Paused)
                assertTrue("task must stay paused for $pauseWord", h.taskEngine.isTaskPaused(taskId))
                val cur = h.taskEngine.current.value ?: error("current missing")
                assertTrue("paused task must remain active (holds execution lock)", cur.isActive && cur.paused)
                assertTrue("busy must stay true while paused", h.taskEngine.isBusy && h.gate.isHeld())
                assertEquals(TaskEngine.PAUSED_PROGRESS, cur.progress)
                val status = h.taskEngine.statusFor(taskId) ?: error("status missing")
                assertEquals(TaskEngine.PAUSED_WIRE_STATUS, status.status)
                assertFalse("paused status is not terminal", status.terminal)
                val resumed = h.router.routeActive(cur, "继续", TaskSource.VOICE)
                assertTrue("expected Resumed, got=$resumed", resumed is LiveRouteResult.Resumed)
                assertFalse(h.taskEngine.isTaskPaused(taskId))
                assertNotEquals(TaskEngine.PAUSED_PROGRESS, h.taskEngine.current.value?.progress)
            }
            // Cancel words terminate the paused task immediately (waking the pause gate).
            val pausedAgain = h.router.routeActive(h.taskEngine.current.value!!, "暂停", TaskSource.VOICE)
            assertTrue(pausedAgain is LiveRouteResult.Paused)
            val cancelled = h.router.routeActive(h.taskEngine.current.value!!, "取消任务", TaskSource.VOICE)
            assertTrue("expected Stopped, got=$cancelled", cancelled is LiveRouteResult.Stopped)
            waitUntil(3_000L) { h.taskEngine.statusFor(taskId)?.terminal == true }
            waitUntil(3_000L) { !h.taskEngine.isBusy && !h.gate.isHeld() }
            assertEquals("cancelled", h.taskEngine.statusFor(taskId)?.status)
            assertEquals("voice_stop", h.taskEngine.statusFor(taskId)?.cancelReason)
            assertEquals("pause/resume must never create a new task", 1, h.db.listTasks().size)
            assertEquals("pause/resume words must never reach the model as new instructions", 1, provider.instructions.size)
        } finally {
            gate.complete(finishDecision())
            runCatching { h.db.close() }
        }
    }

    @Test
    fun resumeWordsResumePausedTaskAndNonPausedContinueKeepsContextContinue() = runBlocking {
        val secondGate = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { _, index ->
            when (index) {
                0 -> waitCall(30)
                1 -> secondGate.await()
                else -> finishDecision()
            }
        }
        val h = harness(provider)
        try {
            val taskId = submitAndWaitActive(h, "看看当前页面")
            // First wait step is recorded/fused; second model call blocks so the task stays alive.
            waitUntil(3_000L) { provider.decideCalls.get() >= 2 }
            waitUntil(3_000L) { h.taskEngine.current.value?.steps?.isNotEmpty() == true }
            val stepsBefore = h.taskEngine.current.value?.steps?.size ?: error("steps missing")
            assertEquals(taskId, h.taskEngine.contextState.current()?.taskId)
            // Each pure resume word resumes the SAME paused task without cancelling/creating a new task.
            for (resumeWord in listOf("继续", "接着来", "好了")) {
                assertTrue(h.router.routeActive(h.taskEngine.current.value!!, "停下", TaskSource.VOICE) is LiveRouteResult.Paused)
                val paused = h.taskEngine.current.value ?: error("paused state missing")
                assertEquals("steps must be preserved while paused", stepsBefore, paused.steps.size)
                assertEquals("context snapshot must stay bound to the paused task", taskId, h.taskEngine.contextState.current()?.taskId)
                val resumed = h.router.routeActive(paused, resumeWord, TaskSource.VOICE)
                assertTrue("expected Resumed for $resumeWord, got=$resumed", resumed is LiveRouteResult.Resumed)
                val active = h.taskEngine.current.value ?: error("resumed state missing")
                assertEquals(taskId, active.id)
                assertEquals("steps must be preserved across resume", stepsBefore, active.steps.size)
                assertFalse(h.taskEngine.isTaskPaused(taskId))
            }
            secondGate.complete(finishDecision())
            waitUntil(5_000L) { h.taskEngine.statusFor(taskId)?.terminal == true }
            assertTrue(
                "resumed task must succeed, got=${h.taskEngine.statusFor(taskId)?.status}",
                h.taskEngine.statusFor(taskId)?.status in setOf("succeeded", "done_unverified"),
            )
            assertTrue("recorded steps must survive resume", (h.taskEngine.current.value?.steps?.size ?: 0) >= stepsBefore)
            waitUntil(3_000L) { !h.taskEngine.isBusy }
            assertEquals("same task only, no new tasks", 1, h.db.listTasks().size)
            waitUntil(3_000L) {
                val state = h.taskEngine.contextState.current()
                state != null && state.taskId == taskId && state.isFresh(System.currentTimeMillis())
            }
            // Non-paused / ended state: "继续" keeps the context CONTINUE semantics (new continuation task).
            val staleActive = ActiveTaskState(
                id = taskId,
                instruction = "看看当前页面",
                source = TaskSource.VOICE,
                status = TaskStatus.SUCCEEDED,
                dataEpoch = h.taskEngine.currentDataEpoch(),
            )
            val continuation = h.router.routeActive(staleActive, "继续", TaskSource.VOICE)
            assertTrue("expected Started continuation, got=$continuation", continuation is LiveRouteResult.Started)
            continuation as LiveRouteResult.Started
            assertNotEquals(taskId, continuation.taskId)
            assertEquals("接续上次任务", continuation.reason)
            assertEquals(taskId, h.db.getTask(continuation.taskId)?.continuedFromTaskId)
            waitUntil(5_000L) { h.taskEngine.statusFor(continuation.taskId)?.terminal == true }
            waitUntil(3_000L) { provider.instructions.size >= 2 }
            val injected = provider.instructions.last()
            assertTrue("context block missing: $injected", injected.contains(ContextInjector.HEADER))
            assertTrue("continue label missing: $injected", injected.contains("接续上次任务"))
        } finally {
            secondGate.complete(finishDecision())
            runCatching { h.db.close() }
        }
    }

    @Test
    fun newRelativeInstructionWhilePausedStopsPausedTaskAndContinuesContextWithAnchors() = runBlocking {
        val oldTaskBlock = CompletableDeferred<ModelDecision>()
        var oldTaskInstruction = ""
        val provider = TestProvider { turn, index ->
            when {
                turn.instruction.startsWith("看看页面") && index == 0 -> waitCall(40)
                turn.instruction.startsWith("看看页面") -> oldTaskBlock.await()
                turn.instruction.startsWith("向下移一点") -> {
                    oldTaskInstruction = turn.instruction
                    finishDecision("继续完成")
                }
                else -> finishDecision()
            }
        }
        val h = harness(provider)
        try {
            val oldId = submitAndWaitActive(h, "看看页面")
            // Step 1 (wait) is recorded/fused, then the second model call blocks so the task stays alive.
            waitUntil(3_000L) { provider.decideCalls.get() >= 2 }
            waitUntil(3_000L) { h.taskEngine.current.value?.steps?.isNotEmpty() == true }
            assertTrue(h.router.routeActive(h.taskEngine.current.value!!, "暂停", TaskSource.VOICE) is LiveRouteResult.Paused)

            val started = h.router.routeActive(
                h.taskEngine.current.value!!,
                "向下移一点再滑动一次",
                TaskSource.VOICE,
            )
            assertTrue("expected new contextual task, got=$started", started is LiveRouteResult.Started)
            started as LiveRouteResult.Started
            assertNotEquals("paused task is terminated and replaced by a new task", oldId, started.taskId)

            val oldStatus = h.taskEngine.statusFor(oldId) ?: error("old status missing")
            assertEquals("cancelled", oldStatus.status)
            assertEquals(TaskEngine.PAUSED_SUPERSEDED_REASON, oldStatus.cancelReason)
            val oldRow = h.db.getTask(oldId) ?: error("old row missing")
            assertEquals(TaskStatus.CANCELLED, oldRow.status)
            assertEquals(TaskEngine.PAUSED_SUPERSEDED_REASON, oldRow.cancelReason)

            val newRow = h.db.getTask(started.taskId) ?: error("new row missing")
            assertEquals(oldId, newRow.continuedFromTaskId)
            assertNotNull(newRow.status)
            assertEquals("调整上一步", started.reason)

            waitUntil(5_000L) { h.taskEngine.statusFor(started.taskId)?.terminal == true }
            waitUntil(3_000L) { oldTaskInstruction.isNotBlank() }
            assertTrue("context header missing: $oldTaskInstruction", oldTaskInstruction.contains(ContextInjector.HEADER))
            assertTrue("adjust label missing: $oldTaskInstruction", oldTaskInstruction.contains("调整上一步"))
            assertTrue("previous action anchor missing: $oldTaskInstruction", oldTaskInstruction.contains("上一动作"))
            assertTrue("wait action anchor missing: $oldTaskInstruction", oldTaskInstruction.contains("wait"))
            // The stopped paused task's context is preserved for the follow-up task.
            val context = h.taskEngine.contextState.current()
            assertEquals(started.taskId, context?.taskId)
        } finally {
            oldTaskBlock.cancel()
            runCatching { h.db.close() }
        }
    }

    @Test
    fun newStandaloneInstructionWhilePausedStopsPausedTaskAndStartsFreshTask() = runBlocking {
        val oldBlock = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { turn, _ ->
            if (turn.instruction.startsWith("看看页面")) oldBlock.await() else finishDecision()
        }
        val h = harness(provider)
        try {
            val oldId = submitAndWaitActive(h, "看看页面")
            waitUntil(3_000L) { provider.decideCalls.get() >= 1 }
            assertTrue(h.router.routeActive(h.taskEngine.current.value!!, "停下", TaskSource.VOICE) is LiveRouteResult.Paused)
            val result = h.router.routeActive(h.taskEngine.current.value!!, "打开设置", TaskSource.VOICE)
            assertTrue("expected Started for standalone new task, got=$result", result is LiveRouteResult.Started)
            result as LiveRouteResult.Started
            assertNotEquals(oldId, result.taskId)
            assertEquals(TaskEngine.PAUSED_SUPERSEDED_REASON, h.taskEngine.statusFor(oldId)?.cancelReason)
            assertEquals("cancelled", h.taskEngine.statusFor(oldId)?.status)
            val newRow = h.db.getTask(result.taskId) ?: error("new row missing")
            assertEquals("打开设置", newRow.instruction)
            assertNull("standalone command is not a context continuation", newRow.continuedFromTaskId)
            waitUntil(5_000L) { h.taskEngine.statusFor(result.taskId)?.terminal == true }
        } finally {
            oldBlock.cancel()
            runCatching { h.db.close() }
        }
    }

    @Test
    fun budgetClockFreezesAcrossPauseLongerThanTheWholeTaskLimit() = runBlocking {
        val decideGate = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { _, _ -> decideGate.await() }
        val h = harness(provider)
        try {
            val taskId = submitAndWaitActive(h, "看看当前页面")
            waitUntil(3_000L) { provider.decideCalls.get() >= 1 }
            assertTrue(h.router.routeActive(h.taskEngine.current.value!!, "暂停", TaskSource.VOICE) is LiveRouteResult.Paused)
            // Pause for 20 minutes: far beyond the default 10-minute task budget.
            h.clock.advance(20 * 60 * 1000L)
            val pausedStatus = h.taskEngine.statusFor(taskId) ?: error("paused status missing")
            assertEquals(TaskEngine.PAUSED_WIRE_STATUS, pausedStatus.status)
            assertFalse("paused task must not time out", pausedStatus.terminal)
            assertTrue(h.taskEngine.isTaskPaused(taskId))
            val resumed = h.router.routeActive(h.taskEngine.current.value!!, "继续", TaskSource.VOICE)
            assertTrue("expected Resumed, got=$resumed", resumed is LiveRouteResult.Resumed)
            decideGate.complete(finishDecision())
            waitUntil(5_000L) { h.taskEngine.statusFor(taskId)?.terminal == true }
            val status = h.taskEngine.statusFor(taskId) ?: error("terminal status missing")
            assertTrue(
                "task must finish normally after a long pause (no timeout): status=${status.status} error=${status.error}",
                status.status in setOf("succeeded", "done_unverified"),
            )
        } finally {
            decideGate.complete(finishDecision())
            runCatching { h.db.close() }
        }
    }

    @Test
    fun confirmationDuringPauseIsNotAutoAnsweredAndHoldsDispatchUntilResume() = runBlocking {
        val provider = TestProvider { _, index ->
            if (index == 0) tapCall(elementId = 2) else finishDecision()
        }
        val h = harness(
            provider,
            appSettings = AppSettings(confirmSend = true, confirmMoney = true, confirmDelete = true),
        )
        try {
            val taskId = submitAndWaitActive(h, "和好友聊天")
            waitUntil(3_000L) { h.confirmation.pending.value != null }
            val pending = h.confirmation.pending.value ?: error("pending confirmation missing")
            // Pause does not answer or clear the already-shown confirmation dialog.
            val paused = h.router.routeActive(h.taskEngine.current.value!!, "暂停", TaskSource.VOICE)
            assertTrue(paused is LiveRouteResult.Paused)
            assertTrue(h.taskEngine.isTaskPaused(taskId))
            val stillPending = h.confirmation.pending.value
            assertNotNull("pause must not auto-resolve the confirmation dialog", stillPending)
            assertEquals(pending.instanceId, stillPending?.instanceId)
            // Explicit approval while paused resolves the dialog, but dispatch waits for resume.
            assertTrue(
                h.confirmation.approve(
                    ConfirmationChannel.PHONE_DIALOG,
                    pending.instanceId,
                    pending.requestId,
                    pending.sessionId,
                )
            )
            Thread.sleep(200)
            assertTrue("no action may be dispatched while paused", h.service.taps.isEmpty())
            assertTrue(h.taskEngine.isTaskPaused(taskId))
            // Resume continues the original approved flow and dispatches exactly once.
            val resumed = h.router.routeActive(h.taskEngine.current.value!!, "继续", TaskSource.VOICE)
            assertTrue("expected Resumed, got=$resumed", resumed is LiveRouteResult.Resumed)
            waitUntil(5_000L) { h.service.taps.contains(2) }
            waitUntil(5_000L) { h.taskEngine.statusFor(taskId)?.terminal == true }
            assertEquals(listOf(2), h.service.taps.toList())
            assertTrue(
                "approved action task must finish successfully: ${h.taskEngine.statusFor(taskId)}",
                h.taskEngine.statusFor(taskId)?.status in setOf("succeeded", "done_unverified"),
            )
        } finally {
            runCatching { h.db.close() }
        }
    }

    @Test
    fun cancelWhilePausedWithPendingConfirmationWakesGateAndClearsDialog() = runBlocking {
        val provider = TestProvider { _, index ->
            if (index == 0) tapCall(elementId = 2) else finishDecision()
        }
        val h = harness(
            provider,
            appSettings = AppSettings(confirmSend = true, confirmMoney = true, confirmDelete = true),
        )
        try {
            val taskId = submitAndWaitActive(h, "和好友聊天")
            waitUntil(3_000L) { h.confirmation.pending.value != null }
            assertTrue(h.router.routeActive(h.taskEngine.current.value!!, "停", TaskSource.VOICE) is LiveRouteResult.Paused)
            val stopped = h.router.routeActive(h.taskEngine.current.value!!, "终止操作", TaskSource.VOICE)
            assertTrue("expected Stopped, got=$stopped", stopped is LiveRouteResult.Stopped)
            waitUntil(3_000L) { h.taskEngine.statusFor(taskId)?.terminal == true }
            assertEquals("cancelled", h.taskEngine.statusFor(taskId)?.status)
            assertNull("cancelling the task must clear its pending confirmation", h.confirmation.pending.value)
            assertTrue("no action may be dispatched after cancellation", h.service.taps.isEmpty())
        } finally {
            runCatching { h.db.close() }
        }
    }

    @Test
    fun overlaySourceRouteActiveSupportsPauseResumeAndSupersede() = runBlocking {
        assertEquals(
            OverlayCommandTarget.ACTIVE_TASK,
            OverlayCommandPolicy.target(
                realtimeActive = false,
                webLiveActive = false,
                phoneLive = false,
                taskActive = true,
            ),
        )
        val oldBlock = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { turn, _ ->
            if (turn.instruction.startsWith("看看页面")) oldBlock.await() else finishDecision()
        }
        val h = harness(provider)
        try {
            val oldId = submitAndWaitActive(h, "看看页面", TaskSource.APP)
            waitUntil(3_000L) { provider.decideCalls.get() >= 1 }
            // OverlayCommandDispatcher routes typed overlay text to LiveInstructionRouter with TaskSource.APP.
            assertTrue(h.router.routeActive(h.taskEngine.current.value!!, "停下", TaskSource.APP) is LiveRouteResult.Paused)
            assertTrue(h.taskEngine.isTaskPaused(oldId))
            assertTrue(h.router.routeActive(h.taskEngine.current.value!!, "继续", TaskSource.APP) is LiveRouteResult.Resumed)
            assertFalse(h.taskEngine.isTaskPaused(oldId))
            assertTrue(h.router.routeActive(h.taskEngine.current.value!!, "暂停", TaskSource.APP) is LiveRouteResult.Paused)
            val started = h.router.routeActive(h.taskEngine.current.value!!, "打开设置", TaskSource.APP)
            assertTrue("expected Started from overlay new instruction, got=$started", started is LiveRouteResult.Started)
            started as LiveRouteResult.Started
            assertNotEquals(oldId, started.taskId)
            assertEquals(TaskEngine.PAUSED_SUPERSEDED_REASON, h.taskEngine.statusFor(oldId)?.cancelReason)
            waitUntil(5_000L) { h.taskEngine.statusFor(started.taskId)?.terminal == true }
        } finally {
            oldBlock.cancel()
            runCatching { h.db.close() }
        }
    }

    @Test
    fun voiceManagerPauseResumeAndCancelWordsControlTheActiveTask() {
        val gate = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { turn, _ ->
            if (turn.instruction.startsWith("看看页面")) gate.await() else finishDecision()
        }
        val h = harness(provider)
        val voice = VoiceManager(
            context = h.context,
            taskEngine = h.taskEngine,
            settingsStore = h.settings,
            speechModelManager = SpeechModelManager(h.context),
            scope = h.scope,
            confirmationManager = h.confirmation,
            contextResolver = h.resolver,
        )
        try {
            val taskId = submitAndWaitActive(h, "看看页面", TaskSource.APP)
            waitUntil(3_000L) { provider.decideCalls.get() >= 1 }
            voice.prepareLiveSessionForTest()
            voice.handleFinal("停下")
            waitUntil(3_000L) { h.taskEngine.isTaskPaused(taskId) }
            waitUntil(1_000L) { voice.state.value.statusLabel == TaskEngine.PAUSED_PROGRESS }
            waitUntil(1_000L) { voice.state.value.lines.lastOrNull()?.kind == "pause" }

            voice.handleFinal("继续")
            waitUntil(3_000L) { !h.taskEngine.isTaskPaused(taskId) }
            assertEquals(taskId, h.taskEngine.current.value?.id)
            waitUntil(1_000L) { voice.state.value.lines.lastOrNull()?.kind == "resume" }
            waitUntil(1_000L) { voice.state.value.statusLabel == "正在执行" }

            voice.handleFinal("取消任务")
            waitUntil(3_000L) { h.taskEngine.statusFor(taskId)?.terminal == true }
            assertEquals("cancelled", h.taskEngine.statusFor(taskId)?.status)
            assertEquals("voice_stop", h.taskEngine.statusFor(taskId)?.cancelReason)
            waitUntil(3_000L) { !h.taskEngine.isBusy }

            // Pause word with no active task must not start a task named "暂停".
            voice.handleFinal("暂停")
            waitUntil(1_000L) { voice.state.value.statusLabel.contains("当前没有正在执行的任务") }
            assertNull(h.taskEngine.current.value?.takeIf { it.isActive })
            assertEquals(1, h.db.listTasks().size)
        } finally {
            gate.complete(finishDecision())
            runCatching { voice.resetAfterDataCleared() }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun webLiveSessionPauseResumeAndSupersedeEntryPoints() {
        val oldBlock = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { turn, index ->
            when {
                turn.instruction.startsWith("看看页面") && index == 0 -> oldBlock.await()
                else -> finishDecision()
            }
        }
        val h = harness(provider)
        val session = WebLiveSession(
            taskEngine = h.taskEngine,
            recordingController = RecordingController(SegmentSink {}),
            confirmationManager = h.confirmation,
            classifier = null,
            contextResolver = h.resolver,
        )
        try {
            assertTrue(session.start().ok)
            // Pause with no active task: rejected, never starts a task.
            val idle = session.submitText("暂停")
            assertEquals("rejected", idle.action)
            assertTrue(idle.message.contains("当前没有正在执行的任务"))
            assertTrue(session.state.value.lines.isEmpty())

            val first = session.submitText("看看页面")
            assertEquals("submitted", first.action)
            val oldId = first.taskId ?: error("task id missing")
            waitUntil(3_000L) { h.taskEngine.current.value?.id == oldId && provider.decideCalls.get() >= 1 }

            val paused = session.submitText("停一下")
            assertEquals("paused", paused.action)
            assertTrue(paused.message.contains("已暂停"))
            assertTrue(h.taskEngine.isTaskPaused(oldId))
            assertEquals("pause", session.state.value.lines.lastOrNull()?.kind)

            val resumed = session.submitText("继续")
            assertEquals("resumed", resumed.action)
            assertFalse(h.taskEngine.isTaskPaused(oldId))
            assertEquals("resume", session.state.value.lines.lastOrNull()?.kind)

            val pausedAgain = session.submitText("等一下")
            assertEquals("paused", pausedAgain.action)
            assertTrue(h.taskEngine.isTaskPaused(oldId))

            // New instruction while paused terminates the paused task and starts the new one.
            val replaced = session.submitText("打开设置")
            assertEquals("submitted", replaced.action)
            val newId = replaced.taskId ?: error("new task id missing")
            assertNotEquals(oldId, newId)
            assertEquals("cancelled", h.taskEngine.statusFor(oldId)?.status)
            assertEquals(TaskEngine.PAUSED_SUPERSEDED_REASON, h.taskEngine.statusFor(oldId)?.cancelReason)
            assertEquals("instruction", session.state.value.lines.lastOrNull()?.kind)
            waitUntil(5_000L) { h.taskEngine.statusFor(newId)?.terminal == true }

            // Pure policy: paused + "继续" resumes instead of approving a pending confirmation;
            // pause/cancel remain confirmation-independent task control commands.
            assertEquals(
                WebLiveTextPreRoute.ResumeCommand,
                WebLiveTextPolicy.preRoute("继续", hasPending = true, confirmInstanceId = "ci-1", taskPaused = true),
            )
            assertEquals(
                WebLiveTextPreRoute.Confirmation(dev.droidcue.app.task.ConfirmationPhraseAction.APPROVE, "ci-1"),
                WebLiveTextPolicy.preRoute("继续", hasPending = true, confirmInstanceId = "ci-1", taskPaused = false),
            )
            assertEquals(
                WebLiveTextPreRoute.PauseCommand,
                WebLiveTextPolicy.preRoute("等一下", hasPending = true, confirmInstanceId = null),
            )
            // H12: an instance-bound request stays confirmation-only; instance-less pause words
            // still pause the task without answering the dialog.
            assertEquals(
                WebLiveTextPreRoute.WaitingForConfirmation,
                WebLiveTextPolicy.preRoute("等一下", hasPending = true, confirmInstanceId = "ci-1"),
            )
            assertEquals(
                WebLiveTextPreRoute.StopCommand,
                WebLiveTextPolicy.preRoute("终止操作", hasPending = true, confirmInstanceId = null),
            )
            assertEquals(
                WebLiveTextPreRoute.WaitingForConfirmation,
                WebLiveTextPolicy.preRoute("终止操作", hasPending = true, confirmInstanceId = "ci-1"),
            )
        } finally {
            oldBlock.cancel()
            runCatching { session.stop() }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun activeTaskTapTextAndCancelAppendInsteadOfReplacing() = runBlocking {
        val gate = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { turn, _ ->
            if (turn.instruction.startsWith("看看页面")) gate.await() else finishDecision()
        }
        val h = harness(provider)
        try {
            val taskId = submitAndWaitActive(h, "看看页面")
            waitUntil(3_000L) { provider.decideCalls.get() >= 1 }
            for (utterance in listOf("点击登录", "点击发送", "点右上角那个", "取消")) {
                val active = h.taskEngine.current.value ?: error("active missing")
                val result = h.router.routeActive(active, utterance, TaskSource.VOICE)
                assertTrue("$utterance must append, got=$result", result is LiveRouteResult.Appended)
                assertEquals(taskId, h.taskEngine.current.value?.id)
                assertTrue(h.taskEngine.current.value?.isActive == true)
                assertFalse(h.taskEngine.isTaskPaused(taskId))
            }
            assertEquals("tap-like commands must not create new tasks", 1, h.db.listTasks().size)
        } finally {
            gate.complete(finishDecision())
            runCatching { h.taskEngine.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun newPauseWordsPauseAndUnknownShortWhilePausedNeverSupersedes() = runBlocking {
        val gate = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { turn, _ ->
            if (turn.instruction.startsWith("看看页面")) gate.await() else finishDecision()
        }
        val h = harness(provider)
        try {
            val taskId = submitAndWaitActive(h, "看看页面")
            waitUntil(3_000L) { provider.decideCalls.get() >= 1 }
            for (pauseWord in listOf("等等", "先别", "停止一下", "停下一下")) {
                val paused = h.router.routeActive(h.taskEngine.current.value!!, pauseWord, TaskSource.VOICE)
                assertTrue("expected Paused for $pauseWord, got=$paused", paused is LiveRouteResult.Paused)
                assertTrue(h.taskEngine.isTaskPaused(taskId))
                val resumed = h.router.routeActive(h.taskEngine.current.value!!, "恢复一下", TaskSource.VOICE)
                assertTrue("expected Resumed for 恢复一下, got=$resumed", resumed is LiveRouteResult.Resumed)
                assertFalse(h.taskEngine.isTaskPaused(taskId))
            }
            assertTrue(h.router.routeActive(h.taskEngine.current.value!!, "先别", TaskSource.VOICE) is LiveRouteResult.Paused)
            for (unknown in listOf("嗯", "那个", "好的", "取消")) {
                val result = h.router.routeActive(h.taskEngine.current.value!!, unknown, TaskSource.VOICE)
                assertTrue("unknown short while paused must not supersede: $result", result is LiveRouteResult.Error)
                assertTrue(h.taskEngine.isTaskPaused(taskId))
                assertTrue(h.taskEngine.current.value?.isActive == true)
                assertNotEquals("cancelled", h.taskEngine.statusFor(taskId)?.status)
            }
            val started = h.router.routeActive(h.taskEngine.current.value!!, "打开设置", TaskSource.VOICE)
            assertTrue("expected Started after supersede, got=$started", started is LiveRouteResult.Started)
            started as LiveRouteResult.Started
            assertNotEquals(taskId, started.taskId)
            assertEquals(TaskEngine.PAUSED_SUPERSEDED_REASON, h.taskEngine.statusFor(taskId)?.cancelReason)
            waitUntil(5_000L) { h.taskEngine.statusFor(started.taskId)?.terminal == true }
        } finally {
            gate.complete(finishDecision())
            runCatching { h.taskEngine.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun pausedSupersedeShowsChineseIntentLabel() = runBlocking {
        val gate = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { turn, index ->
            when {
                turn.instruction.startsWith("看看页面") && index == 0 -> waitCall(40)
                turn.instruction.startsWith("看看页面") -> gate.await()
                else -> finishDecision()
            }
        }
        val h = harness(provider)
        try {
            val oldId = submitAndWaitActive(h, "看看页面")
            waitUntil(3_000L) { provider.decideCalls.get() >= 2 }
            waitUntil(3_000L) { h.taskEngine.current.value?.steps?.isNotEmpty() == true }
            assertTrue(h.router.routeActive(h.taskEngine.current.value!!, "暂停", TaskSource.VOICE) is LiveRouteResult.Paused)
            val started = h.router.routeActive(
                h.taskEngine.current.value!!,
                "向下移一点再滑动一次",
                TaskSource.VOICE,
            )
            assertTrue("expected Started continuation, got=$started", started is LiveRouteResult.Started)
            started as LiveRouteResult.Started
            assertEquals("调整上一步", started.reason)
            assertEquals(
                "调整上一步",
                dev.droidcue.app.context.ContextIntentLabels.fromReason(started.reason),
            )
            assertEquals(TaskEngine.PAUSED_SUPERSEDED_REASON, h.taskEngine.statusFor(oldId)?.cancelReason)
            waitUntil(5_000L) { h.taskEngine.statusFor(started.taskId)?.terminal == true }
        } finally {
            gate.complete(finishDecision())
            runCatching { h.taskEngine.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun voicePauseIsImmediateWhileLiveClassifierIsBlocked() {
        val taskGate = CompletableDeferred<ModelDecision>()
        val classifierGate = CompletableDeferred<String>()
        val classifierStarted = CompletableDeferred<Unit>()
        val provider = TestProvider(
            decideHandler = { turn, _ ->
                if (turn.instruction.startsWith("看看页面")) taskGate.await() else finishDecision()
            },
            completeHandler = {
                classifierStarted.complete(Unit)
                classifierGate.await()
            },
        )
        val h = harness(provider)
        val factory = object : ProviderFactory(h.secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val voice = VoiceManager(
            context = h.context,
            taskEngine = h.taskEngine,
            settingsStore = h.settings,
            speechModelManager = SpeechModelManager(h.context),
            scope = h.scope,
            confirmationManager = h.confirmation,
            liveClassifier = LiveInstructionClassifier(factory, h.settings),
            contextResolver = h.resolver,
        )
        try {
            val taskId = submitAndWaitActive(h, "看看页面", TaskSource.APP)
            waitUntil(3_000L) { provider.decideCalls.get() >= 1 }
            voice.prepareLiveSessionForTest()
            // Ambiguous utterance blocks inside the live classifier while holding the decision mutex.
            voice.handleFinal("把亮度调到最高")
            waitUntil(2_000L) { classifierStarted.isCompleted }
            assertFalse(h.taskEngine.isTaskPaused(taskId))
            voice.handleFinal("停下")
            waitUntil(2_000L) { h.taskEngine.isTaskPaused(taskId) }
            assertTrue(h.taskEngine.isTaskPaused(taskId))
            assertTrue("no action may dispatch after immediate pause", h.service.taps.isEmpty())
            assertTrue(h.taskEngine.current.value?.isActive == true)
            assertEquals(taskId, h.taskEngine.current.value?.id)
            classifierGate.complete("append")
            waitUntil(2_000L) { voice.state.value.lines.any { it.kind == "append" } }
            assertTrue("classifier completion must not resume the paused task", h.taskEngine.isTaskPaused(taskId))
            assertEquals(1, h.db.listTasks().size)
        } finally {
            classifierGate.complete("append")
            taskGate.complete(finishDecision())
            runCatching { voice.resetAfterDataCleared() }
            runCatching { h.taskEngine.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun webLivePausedPendingConfirmationSubmitFinalResume() {
        val provider = TestProvider { _, index ->
            if (index == 0) tapCall(elementId = 2) else finishDecision()
        }
        val h = harness(
            provider,
            appSettings = AppSettings(confirmSend = true, confirmMoney = true, confirmDelete = true),
        )
        val session = WebLiveSession(
            taskEngine = h.taskEngine,
            recordingController = RecordingController(SegmentSink {}),
            confirmationManager = h.confirmation,
            contextResolver = h.resolver,
        )
        try {
            assertTrue(session.start().ok)
            val first = session.submitText("和好友聊天")
            assertEquals("submitted", first.action)
            val taskId = first.taskId ?: error("task id missing")
            waitUntil(3_000L) { h.confirmation.pending.value != null }
            val pendingInstance = h.confirmation.pending.value!!.instanceId
            val paused = session.submitText("暂停")
            assertEquals("paused", paused.action)
            assertTrue(h.taskEngine.isTaskPaused(taskId))
            val resumed = session.submitFinal("继续")
            assertEquals("resumed", resumed.action)
            assertFalse(h.taskEngine.isTaskPaused(taskId))
            assertNotNull("resume must not auto-answer the confirmation dialog", h.confirmation.pending.value)
            assertEquals(pendingInstance, h.confirmation.pending.value?.instanceId)
            val pending = h.confirmation.pending.value!!
            assertTrue(
                h.confirmation.approve(
                    ConfirmationChannel.PHONE_DIALOG,
                    pending.instanceId,
                    pending.requestId,
                    pending.sessionId,
                )
            )
            waitUntil(5_000L) { h.taskEngine.statusFor(taskId)?.terminal == true }
            assertTrue(h.taskEngine.statusFor(taskId)?.status in setOf("succeeded", "done_unverified"))
        } finally {
            runCatching { session.stop() }
            runCatching { h.taskEngine.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun webLiveCannotResumeOtherSourceOrOtherSessionPausedTask() = runBlocking {
        val gate = CompletableDeferred<ModelDecision>()
        val provider = TestProvider { turn, _ ->
            if (turn.instruction.startsWith("看看页面")) gate.await() else finishDecision()
        }
        val h = harness(provider)
        val session = WebLiveSession(
            taskEngine = h.taskEngine,
            recordingController = RecordingController(SegmentSink {}),
            confirmationManager = h.confirmation,
            contextResolver = h.resolver,
        )
        try {
            assertTrue(session.start().ok)
            val appTask = submitAndWaitActive(h, "看看页面", TaskSource.APP)
            waitUntil(3_000L) { provider.decideCalls.get() >= 1 }
            assertTrue(h.taskEngine.pauseActiveTask(appTask, "test_pause"))
            val rejected = session.submitText("继续")
            assertEquals("rejected", rejected.action)
            assertTrue(h.taskEngine.isTaskPaused(appTask))
            assertEquals(appTask, h.taskEngine.current.value?.id)
            assertTrue(h.taskEngine.cancel("test_cleanup"))
            waitUntil(3_000L) { !h.taskEngine.isBusy && !h.gate.isHeld() }

            val other = h.taskEngine.submit("看看页面", TaskSource.WEB, sessionId = "other-session")
            assertTrue("other-session task must start: $other", other is SubmitResult.Started)
            val otherId = (other as SubmitResult.Started).taskId
            waitUntil(3_000L) { provider.decideCalls.get() >= 2 }
            assertTrue(h.taskEngine.pauseActiveTask(otherId, "test_pause"))
            val rejectedOther = session.submitText("继续")
            assertEquals("rejected", rejectedOther.action)
            assertTrue(h.taskEngine.isTaskPaused(otherId))
            assertEquals(otherId, h.taskEngine.current.value?.id)
        } finally {
            gate.complete(finishDecision())
            runCatching { session.stop() }
            runCatching { h.taskEngine.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun pausedInFlightStepKeepsPausedNotificationTitle() {
        val tapEntered = CountDownLatch(1)
        val releaseTap = CountDownLatch(1)
        val provider = TestProvider { _, index ->
            kotlinx.coroutines.yield()
            if (index == 0) tapCall(elementId = 2) else finishDecision()
        }
        val h = harness(
            provider,
            appSettings = AppSettings(confirmSend = false, confirmMoney = false, confirmDelete = false),
        )
        h.service.beforeTapHook = {
            tapEntered.countDown()
            if (!releaseTap.await(3, TimeUnit.SECONDS)) error("tap release timeout")
        }
        try {
            val taskId = submitAndWaitActive(h, "和好友聊天")
            waitUntil(3_000L) { tapEntered.await(0, TimeUnit.MILLISECONDS) }
            assertTrue(h.taskEngine.pauseActiveTask(taskId, "test_pause"))
            val pausedText = TaskForegroundService.lastNotifiedText
            assertTrue("paused title text missing: $pausedText", pausedText?.contains("已暂停") == true)
            releaseTap.countDown()
            waitUntil(3_000L) { h.taskEngine.current.value?.steps?.isNotEmpty() == true }
            Thread.sleep(100)
            assertEquals("in-flight step must not overwrite paused notification", pausedText, TaskForegroundService.lastNotifiedText)
            assertTrue(h.taskEngine.isTaskPaused(taskId))
        } finally {
            releaseTap.countDown()
            h.service.beforeTapHook = null
            runCatching { h.taskEngine.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun concurrentRouteActiveCallsAreSerializedSingleFlight() = runBlocking {
        val taskGate = CompletableDeferred<ModelDecision>()
        val firstEntered = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val completeCalls = AtomicInteger(0)
        val provider = TestProvider(
            completeHandler = {
                when (completeCalls.incrementAndGet()) {
                    1 -> {
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                        "append"
                    }
                    else -> {
                        secondEntered.complete(Unit)
                        "append"
                    }
                }
            },
            decideHandler = { _, _ -> taskGate.await() },
        )
        val h = harness(provider)
        val factory = object : ProviderFactory(h.secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val router = LiveInstructionRouter(
            h.taskEngine,
            LiveInstructionClassifier(factory, h.settings),
            h.resolver,
        )
        // A second router instance (like VoiceManager/WebLiveSession) must share the process-wide
        // route lock with the first one.
        val secondRouter = LiveInstructionRouter(
            h.taskEngine,
            LiveInstructionClassifier(factory, h.settings),
            h.resolver,
        )
        try {
            submitAndWaitActive(h, "看看页面", TaskSource.APP)
            waitUntil(3_000L) { provider.decideCalls.get() >= 1 }
            val active = h.taskEngine.current.value ?: error("active missing")
            val first = h.scope.async { router.routeActive(active, "把亮度调到最高", TaskSource.APP) }
            waitUntil(2_000L) { firstEntered.isCompleted }
            val second = h.scope.async { secondRouter.routeActive(active, "把亮度调到最低", TaskSource.APP) }
            Thread.sleep(150)
            assertFalse("second route must wait behind the first", secondEntered.isCompleted)
            assertTrue(second.isActive)
            releaseFirst.complete(Unit)
            waitUntil(2_000L) { secondEntered.isCompleted }
            assertTrue(first.await() is LiveRouteResult.Appended)
            assertTrue(second.await() is LiveRouteResult.Appended)
            assertEquals(2, completeCalls.get())
        } finally {
            releaseFirst.complete(Unit)
            taskGate.complete(finishDecision())
            runCatching { h.taskEngine.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun supersedePausedTaskTimeoutReturnsExplicitErrorAndKeepsStateConsistent() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val provider = TestProvider { turn, _ ->
            if (turn.instruction.startsWith("看看页面")) {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
            finishDecision()
        }
        val h = harness(provider)
        try {
            val oldId = submitAndWaitActive(h, "看看页面")
            waitUntil(3_000L) { entered.isCompleted }
            h.taskEngine.pausedSupersedeWaitMs = 60L
            assertTrue(h.taskEngine.pauseActiveTask(oldId, "test_pause"))
            val result = h.router.routeActive(
                h.taskEngine.current.value ?: error("paused task missing"),
                "打开设置",
                TaskSource.VOICE,
            )
            assertTrue("expected explicit timeout error, got=$result", result is LiveRouteResult.Error)
            assertTrue(
                "timeout message missing: ${(result as LiveRouteResult.Error).message}",
                result.message.contains("正在结束暂停的任务"),
            )
            assertEquals("no new task may start while the old task still holds the gate", 1, h.db.listTasks().size)
            release.complete(Unit)
            waitUntil(3_000L) { h.taskEngine.statusFor(oldId)?.terminal == true }
            assertEquals("cancelled", h.taskEngine.statusFor(oldId)?.status)
            assertEquals(TaskEngine.PAUSED_SUPERSEDED_REASON, h.taskEngine.statusFor(oldId)?.cancelReason)
            waitUntil(3_000L) { !h.taskEngine.isBusy && !h.gate.isHeld() }
            assertEquals("timed-out instruction must not create a task later", 1, h.db.listTasks().size)
        } finally {
            release.complete(Unit)
            runCatching { h.taskEngine.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }

    @Test
    fun previousAppUsesContextStateAppStackWhenServiceHistoryEmpty() {
        val provider = TestProvider { _, _ -> finishDecision() }
        val h = harness(provider)
        val voice = VoiceManager(
            context = h.context,
            taskEngine = h.taskEngine,
            settingsStore = h.settings,
            speechModelManager = SpeechModelManager(h.context),
            scope = h.scope,
            confirmationManager = h.confirmation,
            contextResolver = h.resolver,
        )
        try {
            h.service.foregroundHistory = emptyList()
            h.taskEngine.contextState.beginTask(
                taskId = "t_prev",
                instruction = "打开聊天",
                source = "app",
                sessionId = null,
                epoch = h.taskEngine.currentDataEpoch(),
                continuation = false,
                intent = null,
                screen = ContextScreenSnapshot(
                    packageName = PauseService.PACKAGE,
                    pageKey = "page-1",
                    appStack = listOf(PauseService.PACKAGE, "com.example.prev"),
                    screenVersion = "1:1",
                ),
                now = System.currentTimeMillis(),
            )
            voice.prepareLiveSessionForTest()
            voice.handleFinal("返回上一个软件")
            waitUntil(5_000L) { h.service.launched.contains("com.example.prev") }
            assertEquals(listOf("com.example.prev"), h.service.launched.toList())
        } finally {
            runCatching { voice.resetAfterDataCleared() }
            runCatching { h.taskEngine.cancel("test_cleanup") }
            runCatching { h.db.close() }
        }
    }
}
