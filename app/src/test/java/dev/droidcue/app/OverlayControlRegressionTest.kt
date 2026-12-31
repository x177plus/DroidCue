package dev.droidcue.app

import android.app.Application
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.agent.OverlayControlPolicy
import dev.droidcue.app.agent.OverlayEdgeControl
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolArgumentValidator
import dev.droidcue.app.realtime.LiveActionExecutor
import dev.droidcue.app.realtime.LiveExecutionResult
import dev.droidcue.app.realtime.LiveToolBridge
import dev.droidcue.app.realtime.LiveToolContext
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.LiveToolSchema
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.service.TaskOverlayController
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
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

/**
 * Regression: DroidCue's own overlay cannot be moved by synthetic swipe/tap (it is a first-party
 * window and is suppressed during automation). Voice/web instructions such as "把本应用的悬浮窗
 * 上滑收起" must use the deterministic host overlay control instead of failing with tiny-swipe
 * validation errors or trying to leave the current screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OverlayControlRegressionTest {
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

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
    }

    private class FakeOverlayControl(private var accept: Boolean = true) : OverlayEdgeControl {
        val calls = mutableListOf<Boolean>()
        override suspend fun setEdgeCollapsed(collapse: Boolean): Boolean {
            calls += collapse
            return accept
        }
    }

    private class FakeOverlayService : DroidCueAccessibilityService() {
        var captureCalls = 0
        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult {
            captureCalls++
            error("overlay control must not capture or read the target screen")
        }
    }

    private fun callbacks(
        onStep: (TaskStepData) -> Unit = {},
        onAudit: (String, String, String, String, String) -> Unit = { _, _, _, _, _ -> },
    ) = AgentCallbacks(
        isCancelled = { false },
        awaitConfirmation = { _: ConfirmationRequest -> error("overlay control must not request confirmation") },
        consumeExtraInstruction = { null },
        onStep = onStep,
        onProgress = {},
        onAudit = onAudit,
    )

    @Test
    fun overlayToolSchemaIsExposedWithoutSnapshotAndRejectsInvalidAction() {
        val spec = AgentTools.specs.firstOrNull { it.name == OverlayControlPolicy.TOOL_NAME }
        assertNotNull("overlay_control must be exposed to the agent", spec)
        assertFalse(spec!!.parameters["properties"]!!.jsonObject.containsKey("snapshotId"))
        assertNull(
            ToolArgumentValidator.validate(
                OverlayControlPolicy.TOOL_NAME,
                AgentTools.specs,
                buildJsonObject { put("action", OverlayControlPolicy.ACTION_COLLAPSE) },
            ),
        )
        assertNotNull(
            ToolArgumentValidator.validate(
                OverlayControlPolicy.TOOL_NAME,
                AgentTools.specs,
                buildJsonObject { put("action", "slide") },
            ),
        )
        assertNull(LiveToolSchema.validate(OverlayControlPolicy.TOOL_NAME, buildJsonObject { put("action", "expand") }))
    }

    @Test
    fun directCollapseBudgetRequiresRoomForCollapseAndTap() {
        assertTrue(OverlayControlPolicy.canSpendCollapseAndTap(actionCount = 0, maxActions = 30))
        assertTrue(OverlayControlPolicy.canSpendCollapseAndTap(actionCount = 28, maxActions = 30))
        assertFalse(
            "collapse + tap need two remaining action slots",
            OverlayControlPolicy.canSpendCollapseAndTap(actionCount = 29, maxActions = 30),
        )
        assertFalse(OverlayControlPolicy.canSpendCollapseAndTap(actionCount = 30, maxActions = 30))
        assertFalse(OverlayControlPolicy.canSpendCollapseAndTap(actionCount = 0, maxActions = 1))
    }

    @Test
    fun localVoiceCommandCollapsesAndExpandsOverlayWithoutModelOrScreenCapture() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val settings = SettingsStore(app)
        val secure = SecureStore(app)
        val fakeOverlay = FakeOverlayControl()
        var modelCalls = 0
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider {
                modelCalls++
                error("local overlay command must not call the model")
            }
        }
        val service = Robolectric.buildService(FakeOverlayService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val agent = AgentEngine(
            settingsStore = settings,
            secureStore = secure,
            safetyGate = SafetyGate(),
            providerFactory = factory,
            snapshotOcr = null,
            elapsedClock = { System.nanoTime() / 1_000_000L },
            overlayEdgeControl = fakeOverlay,
        )
        val steps = mutableListOf<TaskStepData>()
        val collapse = agent.run("把本应用的悬浮窗上滑收起", callbacks(onStep = { steps += it }))
        assertTrue("expected success, got $collapse", collapse is AgentOutcome.Success)
        assertEquals(1, fakeOverlay.calls.size)
        assertTrue(fakeOverlay.calls.single())
        assertEquals(0, service.captureCalls)
        assertEquals(0, modelCalls)
        assertEquals(1, steps.size)
        assertEquals("fast", steps.single().actor)
        assertEquals("success", steps.single().result)
        assertTrue(collapse is AgentOutcome.Success && collapse.summary.contains("悬浮窗"))

        val expand = agent.run("把悬浮窗拉出来", callbacks())
        assertTrue("expected success, got $expand", expand is AgentOutcome.Success)
        assertEquals(listOf(true, false), fakeOverlay.calls)
        assertEquals(0, service.captureCalls)
        assertEquals(0, modelCalls)
    }

    @Test
    fun localCommandDefersToUserWhenConfirmationBarOwnsOverlay() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val settings = SettingsStore(app)
        val secure = SecureStore(app)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = error("unused")
        }
        val service = Robolectric.buildService(FakeOverlayService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val agent = AgentEngine(
            settingsStore = settings,
            secureStore = secure,
            safetyGate = SafetyGate(),
            providerFactory = factory,
            overlayEdgeControl = FakeOverlayControl(accept = false),
        )
        val outcome = agent.run("收起悬浮窗", callbacks())
        assertTrue(outcome is AgentOutcome.NeedsUser)
        assertEquals("overlay_confirm_pending", (outcome as AgentOutcome.NeedsUser).type)
        assertEquals(0, service.captureCalls)
    }

    @Test
    fun externalOverlayToolExecutesWithoutCapturingTargetScreen() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val settings = SettingsStore(app)
        val secure = SecureStore(app)
        val fakeOverlay = FakeOverlayControl()
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = error("unused")
        }
        val service = Robolectric.buildService(FakeOverlayService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val agent = AgentEngine(
            settingsStore = settings,
            secureStore = secure,
            safetyGate = SafetyGate(),
            providerFactory = factory,
            overlayEdgeControl = fakeOverlay,
        )
        val outcome = agent.executeExternalTool(
            ModelToolCall(
                "c1",
                OverlayControlPolicy.TOOL_NAME,
                buildJsonObject { put("action", OverlayControlPolicy.ACTION_COLLAPSE) },
            ),
            settings.state.value,
        )
        assertTrue("expected ok, got $outcome", outcome.ok)
        assertEquals(listOf(true), fakeOverlay.calls)
        assertEquals(0, service.captureCalls)
    }

    @Test
    fun liveBridgeRunsOverlayControlWithoutSnapshotOrConfirmation() = runBlocking {
        val executed = mutableListOf<Pair<RealtimeToolCall, Boolean>>()
        val executor = object : LiveActionExecutor {
            override suspend fun execute(
                call: RealtimeToolCall,
                context: LiveToolContext,
                approvedByUser: Boolean,
            ): LiveExecutionResult {
                executed += call to approvedByUser
                return LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "已把悬浮窗上滑收起并贴到屏幕顶部边缘")
            }
        }
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> error("overlay control must not request confirmation") },
            executor = executor,
        )
        val outcome = bridge.handle(
            RealtimeToolCall(
                "c1",
                OverlayControlPolicy.TOOL_NAME,
                buildJsonObject { put("action", OverlayControlPolicy.ACTION_COLLAPSE) },
            ),
            LiveToolContext(settings = AppSettings(), snapshot = null),
        )
        assertTrue(outcome.ok)
        assertEquals(1, executed.size)
        assertFalse(executed.single().second)
        assertEquals(OverlayControlPolicy.ACTION_COLLAPSE, executed.single().first.arguments["action"]?.toString()?.trim('"'))
    }

    @Test
    fun taskOverlayControllerTracksProgrammaticEdgeCollapse() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val controller = TaskOverlayController(app, ConfirmationManager())
        assertFalse(controller.edgeCollapsedForTest)
        assertTrue(controller.setEdgeCollapsed(true))
        assertTrue(controller.edgeCollapsedForTest)
        assertTrue(controller.setEdgeCollapsed(true))
        assertTrue(controller.edgeCollapsedForTest)
        assertTrue(controller.setEdgeCollapsed(false))
        assertFalse(controller.edgeCollapsedForTest)
    }
}
