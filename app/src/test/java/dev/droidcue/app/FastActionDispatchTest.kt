package dev.droidcue.app

import android.app.Application
import android.graphics.Rect
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.LiveTargetScope
import dev.droidcue.app.accessibility.PageContextEvidence
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.TargetLookupStatus
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.VisibleWindowPackages
import dev.droidcue.app.accessibility.fingerprintOf
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.FastActionPolicy
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.LiveWindowObservation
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
class FastActionDispatchTest {
    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
    }

    @Test
    fun ordinaryActionsUseFastDispatchButSecurityDialogsDoNot() {
        assertTrue(FastActionPolicy.canFastDispatch(feedSnapshot("F1", feedElements("消息 1", "打开"), 10)))
        assertFalse(FastActionPolicy.canFastDispatch(dialogSnapshot("D1", dialogElements("是否允许访问相机？", "5s"))))
    }

    @Test
    fun ordinaryTapSkipsPreDispatchCaptureAndUsesLightweightGuard() = runBlocking {
        val initial = feedSnapshot("A1", feedElements("消息 1", "打开"), 10)
        val service = Robolectric.buildService(ScriptedService::class.java).create().get().apply {
            frames = listOf(initial, feedSnapshot("A2", feedElements("消息 2", "打开"), 11))
            closed = feedSnapshot("C1", feedElements("已打开", "打开"), 30)
        }
        val engine = buildEngine(OneTapProvider(1), service)

        val outcome = engine.run("点击打开", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("打开", service.tappedLabels.single())
        // One model-observation capture + one post-action readback; no pre-dispatch re-capture.
        assertEquals(2, service.captureCount.get())
        val guard = service.dispatchGuards.single()
        assertNotNull(guard)
        assertEquals(FEED_PACKAGE, guard?.expectedPackage)
        assertNull(guard?.expectedContentVersion)
        assertNull(guard?.expectedFingerprint)
        assertNull(guard?.expectedContextFingerprint)
        assertNull(guard?.expectedDynamicTokens)
    }

    @Test
    fun confirmedSendActionStillVerifiesAndSkipsClickWhenFeedChanges() = runBlocking {
        val initial = feedSnapshot("A1", feedElements("消息 1", "发送"), 10)
        val service = Robolectric.buildService(ScriptedService::class.java).create().get().apply {
            frames = listOf(
                initial,
                feedSnapshot("A2", feedElements("消息 2", "发送"), 11),
            )
            closed = feedSnapshot("C1", feedElements("已发送", "发送"), 30)
        }
        val engine = buildEngine(OneTapProvider(1), service)

        val outcome = engine.run("点击画面中的发送", callbacks())

        assertTrue("confirmed high-risk action must not fast-dispatch: outcome=$outcome", service.tappedLabels.isEmpty())
        assertTrue("pre-dispatch verification must run: captures=${service.captureCount.get()}", service.captureCount.get() >= 2)
    }

    @Test
    fun securityDialogChangesStillGetPreDispatchVerification() = runBlocking {
        val initial = dialogSnapshot("D1", dialogElements("是否允许访问相机？", "5s"))
        val service = Robolectric.buildService(ScriptedService::class.java).create().get().apply {
            frames = listOf(
                initial,
                dialogSnapshot("D2", dialogElements("是否允许访问通讯录？", "4s")),
            )
            closed = dialogSnapshot("C1", dialogElements("已允许", "0s"))
        }
        val engine = buildEngine(OneTapProvider(1), service)

        val outcome = engine.run("点击画面中的允许", callbacks())

        assertTrue("changed permission prompt must not be auto-clicked: outcome=$outcome", service.tappedLabels.isEmpty())
        assertEquals(2, service.captureCount.get())
    }

    private class OneTapProvider(private val elementId: Int) : ModelProvider {
        private val calls = AtomicInteger(0)
        override val displayName: String = "one-tap"

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision = when (calls.getAndIncrement()) {
            0 -> ModelDecision(
                null,
                listOf(
                    ModelToolCall(
                        id = "tap_target",
                        name = "tap",
                        arguments = buildJsonObject {
                            put("snapshotId", "A1")
                            put("elementId", elementId)
                        },
                    ),
                ),
            )
            else -> ModelDecision(
                null,
                listOf(
                    ModelToolCall(
                        id = "finish",
                        name = "finish",
                        arguments = buildJsonObject { put("summary", "已完成") },
                    ),
                ),
            )
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = """{"needs_vision":true,"reason":"需要观察屏幕"}"""
    }

    private class ScriptedService : DroidCueAccessibilityService() {
        var frames: List<UiSnapshot> = emptyList()
        var closed: UiSnapshot = feedSnapshot("C0", feedElements("完成", "打开"), 30)
        private val captureCalls = AtomicInteger(0)
        private val dispatched = AtomicInteger(0)
        private val view = AtomicInteger(0)
        @Volatile private var current: UiSnapshot = frames.firstOrNull() ?: closed
        val captureCount: AtomicInteger get() = captureCalls
        val tappedLabels = CopyOnWriteArrayList<String>()
        val dispatchGuards = CopyOnWriteArrayList<ActionDispatchGuard?>()

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String = current.packageName
        override fun visibleWindowPackages(): List<String> = current.windowPackages
        override fun readVisibleWindowPackages(): VisibleWindowPackages =
            VisibleWindowPackages(true, current.windowPackages)

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult {
            captureCalls.incrementAndGet()
            val snapshot = if (dispatched.get() > 0) {
                closed
            } else {
                val index = view.getAndIncrement().coerceAtMost(frames.lastIndex.coerceAtLeast(0))
                frames.getOrElse(index) { closed }
            }
            current = snapshot
            return CaptureResult.Ok(snapshot)
        }

        override suspend fun performTapElement(
            element: ScreenElement,
            preferGesture: Boolean,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            tappedLabels += element.readableName
            dispatchGuards += guard
            dispatched.incrementAndGet()
            return ActionResult.Success("已点击 ${element.readableName}", dispatched = true)
        }

        override suspend fun observePageContextEvidence(
            expectedPackage: String,
            target: ElementTargetSpec?,
        ): PageContextEvidence? {
            if (expectedPackage.isNotBlank() && current.packageName != expectedPackage) return null
            return pageContextEvidence(current.packageName, current.elements, target, true)
        }

        override suspend fun returnToForeground(
            packageName: String,
            timeoutMs: Long,
            guard: ActionDispatchGuard?,
            deadlineElapsedMs: Long?,
        ): Boolean = true

        override fun observeLiveWindowIdentity(expectedPackage: String): LiveWindowObservation? {
            if (expectedPackage.isNotBlank() && current.packageName != expectedPackage) return null
            return LiveWindowObservation(current.packageName, current.windowIdentity)
        }

        override suspend fun resolveLiveTargetScope(selector: dev.droidcue.app.data.Selector?): LiveTargetScope {
            val target = selector?.let { current.find(it) }
            return LiveTargetScope(
                status = if (target != null) TargetLookupStatus.FOUND else TargetLookupStatus.NOT_FOUND,
                target = target,
                elements = current.elements,
                packageName = current.packageName,
                windowVersion = current.windowVersion,
                contentVersion = current.contentVersion,
                windowIdentity = current.windowIdentity,
            )
        }
    }

    private fun buildEngine(provider: ModelProvider, service: ScriptedService): AgentEngine {
        val app = RuntimeEnvironment.getApplication() as Application
        val settings = SettingsStore(app)
        val secure = SecureStore(app)
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        return AgentEngine(
            settings,
            secure,
            SafetyGate(),
            factory,
            null,
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )
    }

    private fun callbacks(): AgentCallbacks = AgentCallbacks(
        isCancelled = { false },
        awaitConfirmation = { _: ConfirmationRequest -> ConfirmationChoice.APPROVED },
        consumeExtraInstruction = { null },
        onStep = {},
        onProgress = {},
        onAudit = { _, _, _, _, _ -> },
    )

    companion object {
        private const val FEED_PACKAGE = "com.example.feed"
        private const val DIALOG_PACKAGE = "com.vivo.frameworkui"

        private fun feedElements(feedText: String, buttonLabel: String): List<ScreenElement> = listOf(
            screenElement(
                id = 0,
                text = feedText,
                viewId = "feed_title",
                className = "android.widget.TextView",
                bounds = Rect(80, 200, 1000, 300),
                packageName = FEED_PACKAGE,
            ),
            screenElement(
                id = 1,
                text = buttonLabel,
                viewId = "btn_action",
                className = "android.widget.Button",
                bounds = Rect(100, 1200, 500, 1360),
                clickable = true,
                packageName = FEED_PACKAGE,
            ),
        )

        private fun dialogElements(prompt: String, countdown: String): List<ScreenElement> = listOf(
            screenElement(
                id = 0,
                text = prompt,
                viewId = "android:id/message",
                className = "android.widget.TextView",
                bounds = Rect(120, 500, 2160, 900),
                packageName = DIALOG_PACKAGE,
            ),
            screenElement(
                id = 1,
                text = "允许",
                viewId = "android:id/button1",
                className = "android.widget.Button",
                bounds = Rect(870, 1500, 1500, 1680),
                clickable = true,
                packageName = DIALOG_PACKAGE,
            ),
            screenElement(
                id = 2,
                text = "禁止（$countdown）",
                viewId = "android:id/button2",
                className = "android.widget.Button",
                bounds = Rect(1600, 1500, 2200, 1680),
                clickable = true,
                packageName = DIALOG_PACKAGE,
            ),
        )

        private fun screenElement(
            id: Int,
            text: String,
            viewId: String,
            className: String,
            bounds: Rect,
            packageName: String,
            clickable: Boolean = false,
        ): ScreenElement = ScreenElement(
            id = id,
            text = text,
            description = "",
            hint = "",
            viewId = viewId,
            className = className,
            bounds = bounds,
            clickable = clickable,
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = packageName,
        )

        private fun feedSnapshot(
            id: String,
            elements: List<ScreenElement>,
            contentVersion: Long,
        ): UiSnapshot = UiSnapshot(
            id = id,
            packageName = FEED_PACKAGE,
            windowPackages = listOf(FEED_PACKAGE),
            width = 1080,
            height = 2400,
            rotation = 0,
            timestamp = System.currentTimeMillis(),
            elements = elements,
            pageText = elements.joinToString("\n") { it.text },
            fingerprint = fingerprintOf(FEED_PACKAGE, elements),
            busy = false,
            hasSensitiveField = false,
            windowIdentity = "id=10|title=Feed|class=FeedActivity",
            windowVersion = 10L,
            contentVersion = contentVersion,
            secureProbed = true,
        )

        private fun dialogSnapshot(id: String, elements: List<ScreenElement>): UiSnapshot = UiSnapshot(
            id = id,
            packageName = DIALOG_PACKAGE,
            windowPackages = listOf(DIALOG_PACKAGE),
            width = 1080,
            height = 2400,
            rotation = 0,
            timestamp = System.currentTimeMillis(),
            elements = elements,
            pageText = elements.joinToString("\n") { it.text },
            fingerprint = fingerprintOf(DIALOG_PACKAGE, elements),
            busy = false,
            hasSensitiveField = false,
            windowIdentity = "id=20|title=Permission|class=Dialog",
            windowVersion = 20L,
            contentVersion = 20L,
            secureProbed = true,
        )
    }
}
