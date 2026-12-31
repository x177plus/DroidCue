package dev.droidcue.app

import android.app.Application
import android.content.Context
import android.os.SystemClock
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.context.ContextInjector
import dev.droidcue.app.context.ContextInstructionResolver
import dev.droidcue.app.context.ContextRouteKind
import dev.droidcue.app.context.ContextScreenBridge
import dev.droidcue.app.context.ContextStatus
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.record.SegmentSink
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.task.ActiveTaskState
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.LiveInstructionRouter
import dev.droidcue.app.task.LiveRouteResult
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.voice.SpeechModelManager
import dev.droidcue.app.voice.VoiceManager
import dev.droidcue.app.web.WebLiveSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ContextFusionIntegrationTest {
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        scopes.forEach { runCatching { it.cancel() } }
        scopes.clear()
        DroidCueAccessibilityService.setInstanceForTest(null)
    }

    private class RecordingProvider : ModelProvider {
        override val displayName: String = "context-recording"
        val instructions = CopyOnWriteArrayList<String>()
        val decideCalls = AtomicInteger(0)
        val completeCalls = AtomicInteger(0)

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            instructions += turn.instruction
            decideCalls.incrementAndGet()
            return ModelDecision(
                null,
                listOf(ModelToolCall("finish_1", "finish", buildJsonObject { put("summary", "完成") })),
            )
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String {
            completeCalls.incrementAndGet()
            error("complete not expected")
        }
    }

    private class TestService : DroidCueAccessibilityService() {
        var foreground = "com.example.app"
        var history = listOf("com.example.app", "com.example.prev")
        var pageKey = "page-1"
        var screenVersion = "1:1"

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun currentForegroundPackage(): String = foreground
        override fun lastForegroundPackage(): String = foreground
        override fun recentForegroundPackages(): List<String> = history
        override fun currentPageKey(): String = pageKey
        override fun currentScreenVersion(): String = screenVersion

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult = CaptureResult.Ok(
            UiSnapshot(
                id = "s1",
                packageName = foreground,
                windowPackages = listOf(foreground),
                width = 1000,
                height = 1000,
                rotation = 0,
                timestamp = 1L,
                elements = emptyList(),
                pageText = "示例页面",
                fingerprint = pageKey,
                busy = false,
                hasSensitiveField = false,
                secureProbed = true,
                windowIdentity = "id=1|title=Main|class=MainActivity",
                windowVersion = 1L,
                contentVersion = 1L,
            ),
        )
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) error("condition timeout after ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }

    @Test
    fun appendFailureFallsBackToIdleContextRetryAndInjectsBoundedContext() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("droidcue.db")
        val db = AppDatabase(context)
        val settings = SettingsStore(context)
        val secure = SecureStore(context)
        val confirmation = ConfirmationManager(clock = { SystemClock.elapsedRealtime() })
        val gate = ExecutionGate()
        val provider = RecordingProvider()
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val service = Robolectric.buildService(TestService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val agent = AgentEngine(settings, secure, SafetyGate(), factory, null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopes += scope
        val taskEngine = TaskEngine(
            context = context,
            db = db,
            settingsStore = settings,
            confirmationManager = confirmation,
            agentEngine = agent,
            executionGate = gate,
            scope = scope,
        )
        try {
            val first = taskEngine.submit("帮我看看当前页面", TaskSource.APP)
            assertTrue("first task must start: $first", first is SubmitResult.Started)
            val firstId = (first as SubmitResult.Started).taskId
            waitUntil(5_000L) { taskEngine.statusFor(firstId)?.terminal == true }
            waitUntil(5_000L) {
                val state = taskEngine.contextState.current()
                state != null && state.taskId == firstId && state.status != ContextStatus.RUNNING
            }
            waitUntil(3_000L) { !taskEngine.isBusy }
            val firstContext = taskEngine.contextState.current() ?: error("missing first context")
            assertEquals("帮我看看当前页面", firstContext.goal)
            assertEquals("帮我看看当前页面", firstContext.originGoal)
            assertEquals(firstId, firstContext.taskId)
            assertTrue(firstContext.status == ContextStatus.SUCCEEDED || firstContext.status == ContextStatus.DONE_UNVERIFIED)

            // First task is already terminal: append must fail and routeActive must re-resolve via idle
            // context ("再执行一次" -> RETRY_TASK) instead of dropping context with submitNew.
            val staleActive = ActiveTaskState(
                id = firstId,
                instruction = "帮我看看当前页面",
                source = TaskSource.APP,
                status = TaskStatus.SUCCEEDED,
                dataEpoch = taskEngine.currentDataEpoch(),
            )
            val resolver = ContextInstructionResolver(
                stateProvider = { taskEngine.contextState.current() },
                epochProvider = { taskEngine.currentDataEpoch() },
                screenProvider = { ContextScreenBridge.current() },
            )
            val router = LiveInstructionRouter(taskEngine, null, resolver)
            val routeResult = runBlocking {
                router.routeActive(staleActive, "再执行一次", TaskSource.APP, shouldContinue = { true })
            }
            assertTrue("expected Started from idle RETRY fallback, got=$routeResult", routeResult is LiveRouteResult.Started)
            routeResult as LiveRouteResult.Started
            assertEquals("重新执行", routeResult.reason)
            val secondId = routeResult.taskId
            assertTrue("continuation must create a new task id", secondId != firstId)

            waitUntil(5_000L) { taskEngine.statusFor(secondId)?.terminal == true }
            waitUntil(3_000L) { provider.instructions.size >= 2 }
            val injected = provider.instructions.last()
            assertTrue("context block header missing: $injected", injected.contains(ContextInjector.HEADER))
            assertTrue("fused goal missing: $injected", injected.contains("帮我看看当前页面"))
            assertTrue("intent label missing: $injected", injected.contains("重新执行"))
            assertTrue("untrusted reference guidance missing: $injected", injected.contains("禁止按旧坐标盲目回放"))
            assertFalse("snapshot ids must not be injected: $injected", injected.contains("S1"))
            assertFalse("snapshotId marker must not leak: $injected", injected.contains("snapshotId"))
            assertTrue("injected instruction must stay bounded", injected.length <= 1_400)

            val saved = db.getTask(secondId) ?: error("continuation row missing")
            assertEquals(firstId, saved.continuedFromTaskId)
            assertEquals("再执行一次", saved.instruction)
            val secondContext = taskEngine.contextState.current() ?: error("missing second context")
            assertEquals(secondId, secondContext.taskId)
            assertEquals("帮我看看当前页面", secondContext.originGoal)
            assertEquals("帮我看看当前页面", secondContext.goal)

            // Clear-all-data invalidates memory + DB context state and prevents continuation.
            val receipt = taskEngine.resetAfterDataCleared()
            assertTrue("clear must succeed", receipt.cleared)
            assertNull("memory context must be cleared", taskEngine.contextState.current())
            assertNull("persisted context row must be cleared", db.loadContextState())
            assertTrue("task rows must be cleared", db.listTasks().isEmpty())
            val postClear = runBlocking { resolver.resolveIdle("再执行一次") }
            assertEquals(ContextRouteKind.NEW_TASK, postClear.kind)
            assertNull(postClear.contextBlock)
        } finally {
            runCatching { db.close() }
        }
    }

    @Test
    fun voiceIdleContinuationUsesContextResolverAndShowsIntentLabel() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("droidcue.db")
        val db = AppDatabase(context)
        val settings = SettingsStore(context)
        val secure = SecureStore(context)
        val confirmation = ConfirmationManager(clock = { SystemClock.elapsedRealtime() })
        val gate = ExecutionGate()
        val provider = RecordingProvider()
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val service = Robolectric.buildService(TestService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val agent = AgentEngine(settings, secure, SafetyGate(), factory, null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopes += scope
        val taskEngine = TaskEngine(
            context = context,
            db = db,
            settingsStore = settings,
            confirmationManager = confirmation,
            agentEngine = agent,
            executionGate = gate,
            scope = scope,
        )
        val voice = VoiceManager(
            context = context,
            taskEngine = taskEngine,
            settingsStore = settings,
            speechModelManager = SpeechModelManager(context),
            scope = scope,
            contextResolver = ContextInstructionResolver(
                stateProvider = { taskEngine.contextState.current() },
                epochProvider = { taskEngine.currentDataEpoch() },
                screenProvider = { ContextScreenBridge.current() },
            ),
        )
        try {
            val first = taskEngine.submit("帮我看看当前页面", TaskSource.APP)
            val firstId = (first as SubmitResult.Started).taskId
            waitUntil(5_000L) { taskEngine.statusFor(firstId)?.terminal == true }
            waitUntil(5_000L) {
                val state = taskEngine.contextState.current()
                state != null && state.taskId == firstId && state.status != ContextStatus.RUNNING
            }
            waitUntil(3_000L) { !taskEngine.isBusy }

            voice.prepareLiveSessionForTest()
            voice.handleFinal("再执行一次")
            runCatching {
                waitUntil(3_000L) { taskEngine.current.value?.let { it.id != firstId } == true }
            }.onFailure {
                error(
                    "voice continuation did not start a task: state=${voice.state.value.statusLabel}/" +
                        "${voice.state.value.error} current=${taskEngine.current.value?.id}/" +
                        "${taskEngine.current.value?.status} tasks=${db.listTasks().map { it.id to it.instruction }}",
                )
            }
            val secondId = taskEngine.current.value?.id ?: error("voice continuation task missing")
            assertTrue("continuation must start a new task id", secondId != firstId)
            assertTrue(
                "voice status label should show the continuation intent: ${voice.state.value.statusLabel}",
                voice.state.value.statusLabel.contains("重新执行"),
            )
            waitUntil(5_000L) { taskEngine.statusFor(secondId)?.terminal == true }
            waitUntil(3_000L) { provider.instructions.size >= 2 }
            assertTrue(provider.instructions.last().contains(ContextInjector.HEADER))
            assertEquals(firstId, db.getTask(secondId)?.continuedFromTaskId)
            waitUntil(3_000L) {
                val state = taskEngine.contextState.current()
                state != null && state.taskId == secondId && state.status != ContextStatus.RUNNING
            }
            waitUntil(3_000L) { !taskEngine.isBusy }

            // Web live idle path also resolves T2 continuation and carries the label.
            val session = WebLiveSession(
                taskEngine = taskEngine,
                recordingController = RecordingController(SegmentSink {}),
                confirmationManager = confirmation,
                contextResolver = ContextInstructionResolver(
                    stateProvider = { taskEngine.contextState.current() },
                    epochProvider = { taskEngine.currentDataEpoch() },
                    screenProvider = { ContextScreenBridge.current() },
                ),
            )
            assertTrue(session.start().ok)
            try {
                val webResult = session.submitText("再执行一次")
                assertEquals("submitted", webResult.action)
                assertTrue(
                    "web live message should carry the continuation intent: ${webResult.message}",
                    webResult.message.contains("重新执行"),
                )
                val thirdId = webResult.taskId ?: error("web continuation task id missing")
                assertTrue(thirdId != secondId)
                assertEquals(secondId, db.getTask(thirdId)?.continuedFromTaskId)
                waitUntil(5_000L) { taskEngine.statusFor(thirdId)?.terminal == true }
            } finally {
                runCatching { session.stop() }
            }
        } finally {
            runCatching { voice.resetAfterDataCleared() }
            runCatching { db.close() }
        }
    }

    @Test
    fun t3ClassifiedAdjustSkipsTextPlannerAndUsesVisualLoop() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("droidcue.db")
        val db = AppDatabase(context)
        val settings = SettingsStore(context)
        val secure = SecureStore(context)
        val confirmation = ConfirmationManager(clock = { SystemClock.elapsedRealtime() })
        val gate = ExecutionGate()
        val provider = RecordingProvider()
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val service = Robolectric.buildService(TestService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val agent = AgentEngine(settings, secure, SafetyGate(), factory, null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopes += scope
        val taskEngine = TaskEngine(
            context = context,
            db = db,
            settingsStore = settings,
            confirmationManager = confirmation,
            agentEngine = agent,
            executionGate = gate,
            scope = scope,
        )
        try {
            val first = taskEngine.submit("帮我看看当前页面", TaskSource.APP)
            assertTrue("first task must start: $first", first is SubmitResult.Started)
            val firstId = (first as SubmitResult.Started).taskId
            waitUntil(5_000L) { taskEngine.statusFor(firstId)?.terminal == true }
            waitUntil(5_000L) {
                val state = taskEngine.contextState.current()
                state != null && state.taskId == firstId && state.status != ContextStatus.RUNNING
            }
            waitUntil(3_000L) { !taskEngine.isBusy }
            val classifier = dev.droidcue.app.context.ContextIntentClassifierApi { _, _ ->
                dev.droidcue.app.context.ContextIntent.ADJUST_ACTION
            }
            val resolver = ContextInstructionResolver(
                stateProvider = { taskEngine.contextState.current() },
                epochProvider = { taskEngine.currentDataEpoch() },
                screenProvider = { ContextScreenBridge.current() },
                classifier = classifier,
            )
            val stale = ActiveTaskState(
                id = firstId,
                instruction = "帮我看看当前页面",
                source = TaskSource.APP,
                status = TaskStatus.SUCCEEDED,
                dataEpoch = taskEngine.currentDataEpoch(),
            )
            val router = LiveInstructionRouter(taskEngine, null, resolver)
            val routed = runBlocking { router.routeActive(stale, "把亮度调到最高", TaskSource.APP) }
            assertTrue("expected Started T3 ADJUST, got=$routed", routed is LiveRouteResult.Started)
            val secondId = (routed as LiveRouteResult.Started).taskId
            waitUntil(5_000L) { taskEngine.statusFor(secondId)?.terminal == true }
            waitUntil(3_000L) { provider.decideCalls.get() >= 2 }
            assertEquals("T3 ADJUST must skip TextPlanner", 0, provider.completeCalls.get())
            val injected = provider.instructions.last()
            assertTrue("context header missing: $injected", injected.contains(ContextInjector.HEADER))
            assertTrue("adjust intent missing: $injected", injected.contains("调整上一步"))
        } finally {
            runCatching { taskEngine.cancel("test_cleanup") }
            runCatching { db.close() }
        }
    }

    @Test
    fun contextStateRowAndContinuationFieldRoundTripInDatabase() {
        val context: Context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("droidcue.db")
        val db = AppDatabase(context)
        try {
            val task = dev.droidcue.app.data.TaskRecord(
                id = "t_cont",
                source = TaskSource.APP.wire,
                instruction = "再执行一次",
                status = TaskStatus.SUCCEEDED,
                continuedFromTaskId = "t_prev",
            )
            db.saveTask(task)
            assertEquals("t_prev", db.getTask("t_cont")?.continuedFromTaskId)
            assertNull(db.getTask("t_cont")?.copy(continuedFromTaskId = null)?.continuedFromTaskId)

            val payload = """{"version":1,"turnId":2,"goal":"点击 A","originGoal":"点击 A"}"""
            db.saveContextState(payload, 1_234L)
            assertEquals(payload, db.loadContextState()?.first)
            assertEquals(1_234L, db.loadContextState()?.second)
            db.clearAllData()
            assertNull("clearAllData must delete context_state", db.loadContextState())
            assertNull(db.getTask("t_cont"))
        } finally {
            runCatching { db.close() }
        }
    }
}
