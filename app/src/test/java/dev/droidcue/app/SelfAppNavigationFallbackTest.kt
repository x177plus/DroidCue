package dev.droidcue.app

import android.app.Application
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression for self-app navigation fallback:
 * - runTextPlan on CODE_SELF_APP hands off to the visual loop instead of failing immediately.
 * - The visual loop SELF snapshot prompt explicitly tells the model to navigate away with
 *   launch_app/open_url/press_key(home/back).
 * - Pressing home/back from the synthetic SELF snapshot is allowed without reading the self UI,
 *   while tap/input on the self snapshot remains blocked by the self-app guard.
 * - Staying on the self screen after a navigation key returns another SELF snapshot instead of
 *   ending the task, bounded by LoopGuard/budget.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SelfAppNavigationFallbackTest {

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

    private class FakeSelfService : DroidCueAccessibilityService() {
        @Volatile var leftSelf = false
        @Volatile var leaveOnHome = true
        @Volatile var leaveOnBack = true
        @Volatile var incompleteScreen = false
        val keys = CopyOnWriteArrayList<String>()
        val tapAttempts = AtomicInteger(0)
        val captureAttempts = AtomicInteger(0)

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String =
            if (leftSelf) "com.android.settings" else packageName

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult {
            captureAttempts.incrementAndGet()
            if (incompleteScreen) {
                return CaptureResult.Ok(
                    UiSnapshot(
                        id = "s_incomplete",
                        packageName = "com.huawei.contacts",
                        windowPackages = listOf("com.huawei.contacts"),
                        width = 1080,
                        height = 2280,
                        rotation = 0,
                        timestamp = 1L,
                        elements = emptyList(),
                        pageText = "联系人",
                        fingerprint = "fp-incomplete",
                        busy = false,
                        hasSensitiveField = false,
                        sensitiveScanIncomplete = true,
                        windowIdentity = "incomplete",
                    ),
                )
            }
            if (leftSelf) return CaptureResult.Ok(settingsSnapshot())
            return CaptureResult.Blocked(
                packageName,
                ScreenAccessPolicy.CODE_SELF_APP,
                "DroidCue 自身界面不会被采集或操作；请返回目标应用后继续",
            )
        }

        private fun settingsSnapshot(): UiSnapshot = UiSnapshot(
            id = "s_after_self",
            packageName = "com.android.settings",
            windowPackages = listOf("com.android.settings"),
            width = 1000,
            height = 1000,
            rotation = 0,
            timestamp = 1L,
            elements = emptyList(),
            pageText = "设置",
            fingerprint = "fp-after-self",
            busy = false,
            hasSensitiveField = false,
            secureProbed = true,
            windowIdentity = "id=1|title=Settings|class=Settings",
            windowVersion = 1L,
            contentVersion = 1L,
        )

        override suspend fun performGlobalAction(
            key: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            keys += key
            if (key == "home" && leaveOnHome) leftSelf = true
            if (key == "back" && leaveOnBack) leftSelf = true
            return ActionResult.Success("已执行按键 $key", dispatched = true)
        }

        override suspend fun launchApp(
            packageName: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            leftSelf = true
            return ActionResult.Success("已启动 $packageName", dispatched = true)
        }

        override suspend fun performTapAt(
            x: Float,
            y: Float,
            guard: ActionDispatchGuard?,
            approvedTargets: List<ElementTargetSpec>?,
            requireUnidentifiedPoint: Boolean,
            secureState: dev.droidcue.app.safety.SecureScreenState,
        ): ActionResult {
            tapAttempts.incrementAndGet()
            return ActionResult.Success("已点击", dispatched = true)
        }
    }

    private class ScriptedProvider(
        private val plan: String? = null,
        private val decisions: List<ModelDecision>,
    ) : ModelProvider {
        override val displayName: String = "scripted"
        private val decideIndex = AtomicInteger(0)
        private val planDelivered = AtomicInteger(0)
        val decideTurns = CopyOnWriteArrayList<ModelTurn>()
        val completePrompts = CopyOnWriteArrayList<String>()

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            decideTurns += turn
            val i = decideIndex.getAndIncrement()
            return decisions.getOrElse(i) { ModelDecision(null, emptyList()) }
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String {
            completePrompts += userPrompt
            planDelivered.incrementAndGet()
            return plan ?: error("unexpected text plan call")
        }
    }

    private fun callbacks(): AgentCallbacks = AgentCallbacks(
        isCancelled = { false },
        awaitConfirmation = { _: ConfirmationRequest -> ConfirmationChoice.APPROVED },
        consumeExtraInstruction = { null },
        onStep = {},
        onProgress = {},
        onAudit = { _, _, _, _, _ -> },
    )

    private fun finish(summary: String, evidence: String): ModelDecision =
        ModelDecision(
            null,
            listOf(
                ModelToolCall(
                    "finish_1",
                    "finish",
                    buildJsonObject {
                        put("summary", summary)
                        put("evidence", evidence)
                    },
                )
            ),
        )

    private fun pressKey(key: String): ModelDecision =
        ModelDecision(
            null,
            listOf(
                ModelToolCall(
                    "key_$key",
                    "press_key",
                    buildJsonObject {
                        put("snapshotId", "SELF")
                        put("key", key)
                    },
                )
            ),
        )

    private fun buildEngine(provider: ModelProvider): Pair<AgentEngine, FakeSelfService> {
        val app = RuntimeEnvironment.getApplication()
        val settings = SettingsStore(app)
        val secure = SecureStore(app)
        val service = Robolectric.buildService(FakeSelfService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val agent = AgentEngine(settings, secure, SafetyGate(), factory, null, elapsedClock = { System.nanoTime() / 1_000_000L })
        return agent to service
    }

    @Test
    fun fastHomeCommandBypassesSelfAppCaptureAndModel() = runBlocking {
        val provider = ScriptedProvider(decisions = emptyList())
        val (agent, service) = buildEngine(provider)

        val outcome = agent.run("返回桌面", callbacks())

        assertTrue("fast home must succeed on self UI, got: $outcome", outcome is AgentOutcome.Success)
        assertEquals("已返回桌面", (outcome as AgentOutcome.Success).summary)
        assertEquals(listOf("home"), service.keys.toList())
        assertEquals("home navigation must not read the self UI", 0, service.captureAttempts.get())
        assertEquals("fast home must not call the model", 0, provider.decideTurns.size)
    }

    @Test
    fun fastHomeCommandBypassesIncompleteScreenScan() = runBlocking {
        val provider = ScriptedProvider(decisions = emptyList())
        val (agent, service) = buildEngine(provider)
        service.incompleteScreen = true

        val outcome = agent.run("返回手机桌面", callbacks())

        assertTrue("fast home must succeed even when the screen scan is incomplete, got: $outcome", outcome is AgentOutcome.Success)
        assertEquals(listOf("home"), service.keys.toList())
        assertEquals("home navigation must not trigger a screen capture/scan", 0, service.captureAttempts.get())
        assertEquals("fast home must not call the model", 0, provider.decideTurns.size)
    }

    @Test
    fun textPlanSelfAppBlockFallsBackToVisualSelfPromptAndNavigatesHome() = runBlocking {
        val provider = ScriptedProvider(
            plan = """{"needs_vision":false,"reason":"","steps":[{"action":"tap","target":"搜索","role":"button"}]}""",
            decisions = listOf(
                pressKey("home"),
                finish("已回到可用界面", "设置"),
            ),
        )
        val (agent, service) = buildEngine(provider)

        val outcome = agent.run("搜索示例游戏", callbacks())

        assertTrue("self-app text plan must fall back and finish, got: $outcome", outcome is AgentOutcome.Success)
        assertEquals(1, service.keys.size)
        assertEquals("home", service.keys.first())
        assertEquals(0, service.tapAttempts.get())
        assertTrue("visual loop must have been entered after text plan SELF_APP fallback",
            provider.decideTurns.isNotEmpty())
        val first = provider.decideTurns.first()
        assertTrue("fallback note must name DroidCue self UI safety",
            first.instruction.contains("DroidCue 自身界面"))
        assertTrue("SELF snapshot prompt must tell the model to navigate away",
            first.hostState.orEmpty().contains("DroidCue 自身界面") &&
                first.hostState.orEmpty().contains("press_key") &&
                first.hostState.orEmpty().contains("launch_app"))
        assertEquals("SELF", first.snapshotPrompt
            .lineSequence()
            .firstOrNull { it.contains("snapshot_id=") }
            ?.substringAfter("snapshot_id="))
    }

    @Test
    fun selfSnapshotStillRejectsTapOnDroidCueOwnUi() = runBlocking {
        val provider = ScriptedProvider(
            plan = """{"needs_vision":false,"reason":"","steps":[{"action":"tap","target":"搜索","role":"button"}]}""",
            decisions = listOf(
                ModelDecision(
                    null,
                    listOf(
                        ModelToolCall(
                            "tap_1",
                            "tap",
                            buildJsonObject {
                                put("snapshotId", "SELF")
                                put("x", 500)
                                put("y", 500)
                            },
                        )
                    ),
                ),
            ),
        )
        val (agent, service) = buildEngine(provider)

        val outcome = agent.run("搜索示例游戏", callbacks())

        assertTrue("tap on self UI must fail closed", outcome is AgentOutcome.Failed)
        assertEquals(ScreenAccessPolicy.CODE_SELF_APP, (outcome as AgentOutcome.Failed).code)
        assertEquals("no real tap may be dispatched on the self UI", 0, service.tapAttempts.get())
    }

    @Test
    fun stayingOnSelfAfterBackReturnsSelfSnapshotThenHomeLeaves() = runBlocking {
        val provider = ScriptedProvider(
            decisions = listOf(
                pressKey("back"),
                pressKey("home"),
                finish("已回到可用界面", "设置"),
            ),
        )
        val (agent, service) = buildEngine(provider)
        service.leaveOnBack = false

        val outcome = agent.run("看看屏幕上有什么", callbacks())

        assertTrue("navigation must continue after self back, got: $outcome", outcome is AgentOutcome.Success)
        assertEquals(listOf("back", "home"), service.keys.toList())
        assertEquals(3, provider.decideTurns.size)
        assertTrue("second decision must still see the SELF hint",
            provider.decideTurns[1].hostState.orEmpty().contains("DroidCue 自身界面"))
        assertTrue(provider.decideTurns[1].hostState.orEmpty().contains("press_key"))
        assertTrue(provider.decideTurns[0].snapshotPrompt.contains("snapshot_id=SELF"))
        assertTrue(provider.decideTurns[1].snapshotPrompt.contains("snapshot_id=SELF"))
        assertFalse("self UI was never read as a normal screen",
            provider.decideTurns[0].snapshotPrompt.contains("com.android.settings"))
        assertFalse("self UI was never read as a normal screen",
            provider.decideTurns[1].snapshotPrompt.contains("com.android.settings"))
    }
}
