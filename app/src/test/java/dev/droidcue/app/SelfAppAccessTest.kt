package dev.droidcue.app

import android.app.Application
import android.content.Context
import android.graphics.Rect
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.ScreenElement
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
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.safety.SelfAppSafetyPolicy
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/**
 * DroidCue's own UI is readable/operable now; only key/credential operations are refused, and
 * confirmation prompts are limited to absolutely dangerous actions (money/delete always, send by
 * default; security/change opt-in).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SelfAppAccessTest {
    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
    }

    @Test
    fun ownUiIsNotBlockedAsWholeButProtectedAndSensitiveAppsRemainBlocked() {
        assertNull(
            ScreenAccessPolicy.blockReason(
                deviceLocked = false,
                activePackage = "dev.droidcue.app",
                windowPackages = listOf("dev.droidcue.app"),
                selfPackage = "dev.droidcue.app",
            ),
        )
        assertEquals(
            ScreenAccessPolicy.CODE_PROTECTED,
            ScreenAccessPolicy.blockReason(false, "com.example", listOf("com.tencent.mm"))?.code,
        )
        assertEquals(
            ScreenAccessPolicy.CODE_SENSITIVE,
            ScreenAccessPolicy.blockReason(false, "com.eg.android.AlipayGphone", listOf("com.eg.android.AlipayGphone"))?.code,
        )
    }

    @Test
    fun secretElementsAndActionsAreClassified() {
        assertTrue(SelfAppSafetyPolicy.isSecretElement("API Key", null, null, null, "et_api_key", "EditText"))
        assertTrue(SelfAppSafetyPolicy.isSecretElement("Bearer Token", null, null, null, null, null))
        assertTrue(SelfAppSafetyPolicy.isSecretElement("6 位访问码", null, null, null, null, null))
        assertTrue(SelfAppSafetyPolicy.isSecretElement("显示", null, null, null, null, null))
        assertTrue(SelfAppSafetyPolicy.isSecretElement("复制", null, null, null, null, null))
        assertTrue(SelfAppSafetyPolicy.isSecretElement("sk-abcdefghijklmnopqrstuvwxyz123456", null, null, null, null, null))
        assertFalse(SelfAppSafetyPolicy.isSecretElement("设置", null, null, null, "btn_settings", "Button"))
        assertFalse(SelfAppSafetyPolicy.isSecretElement("返回桌面", null, null, null, null, null))

        assertTrue(SelfAppSafetyPolicy.isSecretOperation("tap", "刷新访问码", "点击「刷新访问码」"))
        assertTrue(SelfAppSafetyPolicy.isSecretOperation("tap", "显示", "点击「显示」", hasSecretControls = true))
        assertTrue(SelfAppSafetyPolicy.isSecretOperation("tap", "复制", "点击「复制」", hasSecretControls = true))
        assertTrue(SelfAppSafetyPolicy.isSecretOperation("type", "API Key", "输入文本到「API Key」"))
        assertFalse(SelfAppSafetyPolicy.isSecretOperation("tap", "设置", "点击「设置」", hasSecretControls = true))
        assertFalse(SelfAppSafetyPolicy.isSecretOperation("press_key", "API Key", "按下按键 home"))
    }

    @Test
    fun defaultConfirmationOnlyCoversMoneyDeleteAndSend() {
        val gate = SafetyGate()
        val defaults = AppSettings()
        assertFalse("security prompt is opt-in", defaults.confirmSecurity)
        assertFalse("change prompt is opt-in", defaults.confirmChange)
        assertTrue("send still confirms by default", defaults.confirmSend)

        val change = gate.assess("切换开关「勿扰模式」", "勿扰模式", "com.android.settings", defaults)
        assertEquals(RiskLevel.CHANGE, change.level)
        assertFalse(change.mustConfirm)

        val security = gate.assess("修改账号与权限设置", "账号权限", "com.example.app", defaults)
        assertEquals(RiskLevel.SECURITY, security.level)
        assertFalse(security.mustConfirm)

        val send = gate.assess("点击「发送」", "发送", "com.example.chat", defaults)
        assertEquals(RiskLevel.SEND, send.level)
        assertTrue(send.mustConfirm)

        val pay = gate.assess("确认支付 ¥39", "立即支付", "com.example.shop", defaults)
        assertEquals(RiskLevel.MONEY, pay.level)
        assertTrue(pay.mustConfirm)

        val clearAll = gate.assess("点击「清除所有本地数据」", "清除所有本地数据", "dev.droidcue.app", defaults)
        assertEquals(RiskLevel.DELETE, clearAll.level)
        assertTrue(clearAll.mustConfirm)

        val enabled = defaults.copy(confirmSecurity = true, confirmChange = true)
        assertTrue(gate.assess("切换开关「勿扰模式」", "勿扰模式", "com.android.settings", enabled).mustConfirm)
        assertTrue(gate.assess("修改账号与权限设置", "账号权限", "com.example.app", enabled).mustConfirm)
    }

    @Test
    fun settingsMigrationRelaxesOldStoredDefaultsOnceAndKeepsUserChoice() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("droidcue_settings", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("confirm_security", true).putBoolean("confirm_change", true).apply()

        val first = SettingsStore(app)
        assertFalse(first.state.value.confirmSecurity)
        assertFalse(first.state.value.confirmChange)
        assertTrue(first.state.value.confirmSend)

        first.update { it.copy(confirmChange = true) }
        val second = SettingsStore(app)
        assertTrue("explicit user choice must survive after migration", second.state.value.confirmChange)
        assertFalse(second.state.value.confirmSecurity)
    }

    private class FakeSelfService : DroidCueAccessibilityService() {
        val tapped = CopyOnWriteArrayList<Int>()
        lateinit var current: UiSnapshot

        fun buildSnapshot(seq: Int): UiSnapshot = UiSnapshot(
            id = "A$seq",
            packageName = packageName,
            windowPackages = listOf(packageName),
            width = 1000,
            height = 1000,
            rotation = 0,
            timestamp = 1L,
            elements = listOf(
                ScreenElement(
                    id = 0, text = "设置", description = "", hint = "", viewId = "tab_settings",
                    className = "android.widget.Button", bounds = Rect(0, 0, 300, 100),
                    clickable = true, longClickable = false, scrollable = false, editable = false,
                    checkable = false, checked = false, enabled = true, packageName = packageName,
                ),
                ScreenElement(
                    id = 1, text = "显示", description = "", hint = "", viewId = "btn_show_token",
                    className = "android.widget.Button", bounds = Rect(700, 0, 1000, 100),
                    clickable = true, longClickable = false, scrollable = false, editable = false,
                    checkable = false, checked = false, enabled = true, packageName = packageName,
                ),
            ),
            pageText = "设置\n显示",
            fingerprint = "fp-$seq",
            busy = false,
            hasSensitiveField = false,
            secureProbed = true,
            secureBlocked = false,
            windowIdentity = "id=1|title=DroidCue|class=MainActivity",
            windowVersion = 1L,
            contentVersion = seq.toLong(),
            hasSecretControls = true,
        )

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String = packageName
        override fun visibleWindowPackages(): List<String> = listOf(packageName)
        override fun readVisibleWindowPackages(): dev.droidcue.app.accessibility.VisibleWindowPackages =
            dev.droidcue.app.accessibility.VisibleWindowPackages(true, listOf(packageName))

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult = CaptureResult.Ok(current)

        override suspend fun performTapElement(
            element: ScreenElement,
            preferGesture: Boolean,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            tapped += element.id
            val seq = current.contentVersion.toInt() + 1
            current = buildSnapshot(seq)
            return ActionResult.Success("已点击", dispatched = true)
        }
    }

    private class ScriptedProvider(private val decisions: List<ModelDecision>) : ModelProvider {
        override val displayName: String = "scripted"
        private val index = AtomicInteger(0)
        val turns = CopyOnWriteArrayList<ModelTurn>()

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            turns += turn
            return decisions.getOrElse(index.getAndIncrement()) { ModelDecision(null, emptyList()) }
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = """{"needs_vision":true,"reason":"需要在界面中点击","steps":[]}"""
    }

    private fun callbacks(): AgentCallbacks = AgentCallbacks(
        isCancelled = { false },
        awaitConfirmation = { _: ConfirmationRequest -> ConfirmationChoice.APPROVED },
        consumeExtraInstruction = { null },
        onStep = {},
        onProgress = {},
        onAudit = { _, _, _, _, _ -> },
    )

    private fun buildEngine(provider: ModelProvider): Pair<AgentEngine, FakeSelfService> {
        val app = RuntimeEnvironment.getApplication()
        val settings = SettingsStore(app)
        val secure = SecureStore(app)
        val service = Robolectric.buildService(FakeSelfService::class.java).create().get()
        service.current = service.buildSnapshot(1)
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val agent = AgentEngine(
            settings, secure, SafetyGate(), factory, null,
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )
        return agent to service
    }

    @Test
    fun tappingOwnUiNormalControlDispatchesAndSecretRevealIsRefused() = runBlocking {
        val provider = ScriptedProvider(
            decisions = listOf(
                ModelDecision(
                    null,
                    listOf(
                        ModelToolCall(
                            "tap_settings", "tap",
                            buildJsonObject {
                                put("snapshotId", "A1")
                                put("elementId", 0)
                            },
                        ),
                    ),
                ),
                ModelDecision(
                    null,
                    listOf(
                        ModelToolCall(
                            "finish_1", "finish",
                            buildJsonObject { put("summary", "已点击设置") },
                        ),
                    ),
                ),
            ),
        )
        val (agent, service) = buildEngine(provider)
        val outcome = agent.run("帮我打开 DroidCue 的设置页", callbacks())
        assertTrue("own UI tap should succeed, got: $outcome", outcome is AgentOutcome.Success)
        assertEquals(listOf(0), service.tapped.toList())
    }

    @Test
    fun revealingSecretOnOwnUiIsRefusedBeforeDispatch() = runBlocking {
        val provider = ScriptedProvider(
            decisions = listOf(
                ModelDecision(
                    null,
                    listOf(
                        ModelToolCall(
                            "tap_show", "tap",
                            buildJsonObject {
                                put("snapshotId", "A1")
                                put("elementId", 1)
                            },
                        ),
                    ),
                ),
            ),
        )
        val (agent, service) = buildEngine(provider)
        val outcome = agent.run("帮我看看 DroidCue 里的 Token", callbacks())
        assertTrue("secret reveal must fail, got: $outcome", outcome is AgentOutcome.Failed)
        assertEquals(SelfAppSafetyPolicy.CODE_SECRET_OPERATION, (outcome as AgentOutcome.Failed).code)
        assertTrue("secret control must never be dispatched", service.tapped.isEmpty())
    }
}
