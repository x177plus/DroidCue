package dev.droidcue.app

import android.app.Application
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
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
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
 * Confirmation scope for ordinary input flow: focusing an editable field and typing into it are
 * not send/pay decisions, even when the field label/placeholder says "发送消息". The actual send
 * button tap still goes through the normal SEND confirmation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class InputConfirmationRegressionTest {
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

    private class FakeChatService : DroidCueAccessibilityService() {
        val actions = CopyOnWriteArrayList<String>()
        private val initialElements = listOf(
            ScreenElement(
                id = 1, text = "", description = "", hint = "发送消息", viewId = "et_msg",
                className = "android.widget.EditText", bounds = Rect(0, 0, 700, 100),
                clickable = true, longClickable = false, scrollable = false, editable = true,
                checkable = false, checked = false, enabled = true, packageName = PACKAGE,
                labelHint = "发送消息",
            ),
            ScreenElement(
                id = 3, text = "聊天输入区", description = "", hint = "", viewId = "input_row",
                className = "android.view.ViewGroup", bounds = Rect(0, 0, 800, 120),
                clickable = true, longClickable = false, scrollable = false, editable = false,
                checkable = false, checked = false, enabled = true, packageName = PACKAGE,
            ),
            ScreenElement(
                id = 2, text = "发送", description = "", hint = "", viewId = "btn_send",
                className = "android.widget.Button", bounds = Rect(800, 0, 1000, 100),
                clickable = true, longClickable = false, scrollable = false, editable = false,
                checkable = false, checked = false, enabled = true, packageName = PACKAGE,
            ),
            ScreenElement(
                id = 4, text = "聊天", description = "", hint = "", viewId = "tv_status",
                className = "android.widget.TextView", bounds = Rect(0, 200, 500, 260),
                clickable = false, longClickable = false, scrollable = false, editable = false,
                checkable = false, checked = false, enabled = true, packageName = PACKAGE,
            ),
        )
        @Volatile var current = snapshot("fp1", "聊天")
        @Volatile var seq = 1

        private fun snapshot(fingerprint: String, pageText: String) = UiSnapshot(
            id = "s1", packageName = PACKAGE, windowPackages = listOf(PACKAGE),
            width = 1000, height = 1000, rotation = 0, timestamp = 1L,
            elements = initialElements, pageText = pageText, fingerprint = fingerprint,
            busy = false, hasSensitiveField = false, secureProbed = true,
            windowIdentity = "id=1|title=Chat|class=ChatActivity", windowVersion = 1L, contentVersion = 1L,
        )

        private fun advance(pageText: String) {
            seq++
            current = current.copy(
                id = "s$seq",
                fingerprint = "fp$seq",
                pageText = pageText,
                elements = current.elements.map { if (it.id == 4) it.copy(text = pageText) else it },
            )
        }

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String = PACKAGE
        override fun visibleWindowPackages(): List<String> = listOf(PACKAGE)
        override fun readVisibleWindowPackages(): dev.droidcue.app.accessibility.VisibleWindowPackages =
            dev.droidcue.app.accessibility.VisibleWindowPackages(true, listOf(PACKAGE))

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
            actions += "tap:${element.id}"
            advance(if (element.id == 2) "聊天 已发送" else "聊天 输入中")
            return ActionResult.Success("已点击", dispatched = true)
        }

        override suspend fun performTypeText(
            element: ScreenElement,
            text: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            actions += "type:${element.id}:$text"
            advance("聊天 $text")
            return ActionResult.Success("已输入文本", dispatched = true)
        }

        companion object {
            const val PACKAGE = "com.example.chat"
        }
    }

    private fun finishDecision() = ModelDecision(
        null,
        listOf(
            ModelToolCall(
                "finish_1",
                "finish",
                buildJsonObject { put("summary", "已发送消息") },
            ),
        ),
    )

    @Test
    fun inputFocusAndTypingSkipConfirmationButSendButtonStillConfirms() = runBlocking {
        // Scripted decisions use the actual snapshot ids after each action.
        val dynamic = object : ModelProvider {
            override val displayName: String = "dynamic-scripted"
            private val step = AtomicInteger(0)
            override suspend fun decide(
                systemPrompt: String,
                turn: ModelTurn,
                tools: List<ToolSpec>,
                maxOutputTokens: Int?,
                onDelta: ((String) -> Unit)?,
            ): ModelDecision {
                val sid = turn.snapshotPrompt.lineSequence()
                    .firstOrNull { it.contains("snapshot_id=") }
                    ?.substringAfter("snapshot_id=")
                    ?.substringBefore(' ')
                    .orEmpty()
                return when (step.getAndIncrement()) {
                    0 -> ModelDecision(
                        null,
                        listOf(
                            ModelToolCall(
                                "c_tap_input", "tap",
                                buildJsonObject { put("snapshotId", sid); put("elementId", 1) },
                            ),
                        ),
                    )
                    1 -> ModelDecision(
                        null,
                        listOf(
                            ModelToolCall(
                                "c_type", "type",
                                buildJsonObject {
                                    put("snapshotId", sid); put("elementId", 1); put("text", "你好")
                                },
                            ),
                        ),
                    )
                    2 -> ModelDecision(
                        null,
                        listOf(
                            ModelToolCall(
                                "c_tap_send", "tap",
                                buildJsonObject { put("snapshotId", sid); put("elementId", 2) },
                            ),
                        ),
                    )
                    else -> finishDecision()
                }
            }

            override suspend fun complete(
                systemPrompt: String,
                userPrompt: String,
                screenshotBase64: String?,
                maxOutputTokens: Int?,
                onDelta: ((String) -> Unit)?,
            ): String = error("unexpected text plan call")
        }

        val app = RuntimeEnvironment.getApplication()
        val settings = SettingsStore(app)
        settings.update { AppSettings(confirmSend = true, confirmMoney = true, confirmDelete = true) }
        val secure = SecureStore(app)
        val service = Robolectric.buildService(FakeChatService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = dynamic
        }
        val agent = AgentEngine(settings, secure, SafetyGate(), factory, null, elapsedClock = { System.nanoTime() / 1_000_000L })
        var confirmations = 0
        val callbacks = AgentCallbacks(
            isCancelled = { false },
            awaitConfirmation = { _: ConfirmationRequest ->
                confirmations++
                ConfirmationChoice.APPROVED
            },
            consumeExtraInstruction = { null },
            onStep = {},
            onProgress = {},
            onAudit = { _, _, _, _, _ -> },
        )

        val outcome = agent.run("和好友聊天", callbacks)
        assertTrue("expected success, got $outcome", outcome is AgentOutcome.Success)
        assertEquals("only the send button may ask for confirmation", 1, confirmations)
        assertEquals(listOf("tap:1", "type:1:你好", "tap:2"), service.actions)
    }
}
