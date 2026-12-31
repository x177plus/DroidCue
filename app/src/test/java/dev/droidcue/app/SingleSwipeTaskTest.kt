package dev.droidcue.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.Base64
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.LiveTargetScope
import dev.droidcue.app.accessibility.PageContextEvidence
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.TargetLookupStatus
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.VisibleWindowPackages
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.CanvasVisualChange
import dev.droidcue.app.agent.PostActionSettlePolicy
import dev.droidcue.app.agent.SingleSwipeTaskPolicy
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
import dev.droidcue.app.safety.SwipeTargetIdentity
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
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class SingleSwipeTaskPolicyTest {
    @Test
    fun matchesSingleSwipeInstructions() {
        listOf(
            "左滑",
            "左滑一次",
            "左滑一下",
            "左滑游戏列表",
            "左滑一下游戏列表",
            "把游戏列表左滑一下",
            "游戏列表左滑",
            "向右滑动屏幕",
            "左滑 1 次",
            "请帮我左滑游戏列表",
            "上滑",
            "下滑列表",
            "swipe left",
            "swipe left once",
            "swipe the list left",
            "please swipe the game list to the left",
        ).forEach { instruction ->
            assertTrue("should match: $instruction", SingleSwipeTaskPolicy.isSingleSwipeInstruction(instruction))
        }
    }

    @Test
    fun rejectsMultiSwipeAndCompoundInstructions() {
        listOf(
            "关闭",
            "左滑两次",
            "左滑 2 次",
            "连续左滑",
            "左滑列表然后点击第一个",
            "左滑游戏列表找到航海王",
            "左滑到屏幕边缘",
            "把列表往左滑再打开",
            "左滑列表并选择第一个",
            "swipe left twice",
            "swipe left until the end",
            "swipe left then tap the first item",
            "打开列表",
            "上滑收起悬浮窗",
            "滑动一下",
        ).forEach { instruction ->
            assertFalse("should not match: $instruction", SingleSwipeTaskPolicy.isSingleSwipeInstruction(instruction))
        }
    }

    @Test
    fun completionUsesTreeOnSemanticPagesAndScreenshotOnCanvas() {
        // Semantic page: needs a real tree change.
        assertTrue(
            SingleSwipeTaskPolicy.shouldCompleteAfterSwipeAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = true,
                screenHasReadableSemantics = true,
                canvasVisualChange = null,
            ),
        )
        assertFalse(
            SingleSwipeTaskPolicy.shouldCompleteAfterSwipeAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                screenHasReadableSemantics = true,
                canvasVisualChange = null,
            ),
        )
        // Canvas page: judged by the confirmed screenshot change, not the tree.
        assertTrue(
            SingleSwipeTaskPolicy.shouldCompleteAfterSwipeAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                screenHasReadableSemantics = false,
                canvasVisualChange = CanvasVisualChange.CHANGED,
            ),
        )
        assertFalse(
            SingleSwipeTaskPolicy.shouldCompleteAfterSwipeAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                screenHasReadableSemantics = false,
                canvasVisualChange = CanvasVisualChange.NOT_CHANGED,
            ),
        )
        assertFalse(
            "animated canvas must not complete as a successful swipe",
            SingleSwipeTaskPolicy.shouldCompleteAfterSwipeAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                screenHasReadableSemantics = false,
                canvasVisualChange = CanvasVisualChange.ANIMATED_AMBIGUOUS,
            ),
        )
        assertFalse(
            SingleSwipeTaskPolicy.shouldCompleteAfterSwipeAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                screenHasReadableSemantics = false,
                canvasVisualChange = null,
            ),
        )
        // Failed or missing readback never reports completion.
        assertFalse(
            SingleSwipeTaskPolicy.shouldCompleteAfterSwipeAction(
                actionSucceeded = false,
                readbackMissing = false,
                screenChanged = true,
                screenHasReadableSemantics = true,
                canvasVisualChange = CanvasVisualChange.CHANGED,
            ),
        )
        assertFalse(
            SingleSwipeTaskPolicy.shouldCompleteAfterSwipeAction(
                actionSucceeded = true,
                readbackMissing = true,
                screenChanged = true,
                screenHasReadableSemantics = true,
                canvasVisualChange = CanvasVisualChange.CHANGED,
            ),
        )
    }

    @Test
    fun canvasSettleIsShorterThanSemanticMaxWait() {
        assertTrue(PostActionSettlePolicy.canvasWaitMs("swipe") < PostActionSettlePolicy.maxWaitMs("swipe"))
        assertTrue(PostActionSettlePolicy.canvasWaitMs("tap") < PostActionSettlePolicy.maxWaitMs("tap"))
        assertEquals(0L, PostActionSettlePolicy.maxWaitMs("wait"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SingleSwipeTaskEngineTest {
    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
    }

    private class SwipeService : DroidCueAccessibilityService() {
        val swipes = CopyOnWriteArrayList<String>()
        @Volatile var afterSwipe: UiSnapshot? = null
        @Volatile var current: UiSnapshot = gameSnapshot("s1", screenshot = canvasFrameBase64(withPopup = true))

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
        ): CaptureResult = CaptureResult.Ok(current)

        override suspend fun performSwipe(
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            durationMs: Long,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            expectedSwipeTargets: List<SwipeTargetIdentity>?,
            requireUnidentifiedPath: Boolean,
        ): ActionResult {
            swipes += "$x1,$y1,$x2,$y2"
            afterSwipe?.let { current = it }
            return ActionResult.Success("已滑动", dispatched = true)
        }

        override suspend fun observePageContextEvidence(
            expectedPackage: String,
            target: dev.droidcue.app.accessibility.ElementTargetSpec?,
        ): PageContextEvidence? = pageContextEvidence(
            current.packageName,
            current.elements,
            target,
            true,
        )

        override fun observeLiveWindowIdentity(expectedPackage: String): LiveWindowObservation? {
            if (expectedPackage.isNotBlank() && current.packageName != expectedPackage) return null
            return LiveWindowObservation(
                current.packageName,
                current.windowIdentity.ifBlank { "id=1|title=Game|class=MainActivity" },
            )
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

    private class AlwaysSwipeProvider(
        private val x1: Double = 800.0,
        private val x2: Double = 200.0,
    ) : ModelProvider {
        val decideCalls = AtomicInteger(0)
        override val displayName: String = "swipe-provider"

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            decideCalls.incrementAndGet()
            val snapshotId = Regex("snapshot_id=(\\S+)").find(turn.snapshotPrompt)
                ?.groupValues?.get(1) ?: "s1"
            return ModelDecision(
                null,
                listOf(
                    ModelToolCall(
                        id = "swipe_${decideCalls.get()}",
                        name = "swipe",
                        arguments = buildJsonObject {
                            put("snapshotId", snapshotId)
                            put("x1", x1)
                            put("y1", 500)
                            put("x2", x2)
                            put("y2", 500)
                        },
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

    private fun callbacks(): AgentCallbacks = AgentCallbacks(
        isCancelled = { false },
        awaitConfirmation = { _: ConfirmationRequest -> ConfirmationChoice.APPROVED },
        consumeExtraInstruction = { null },
        onStep = {},
        onProgress = {},
        onAudit = { _, _, _, _, _ -> },
    )

    private fun buildEngine(provider: ModelProvider, service: SwipeService): AgentEngine {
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

    @Test
    fun singleSwipeInstructionCompletesOnceOnCanvasWhenScreenshotChanges() = runBlocking {
        val provider = AlwaysSwipeProvider()
        val service = Robolectric.buildService(SwipeService::class.java).create().get()
        val before = gameSnapshot("s1", screenshot = canvasFrameBase64(withPopup = false))
        service.current = before
        val after = before.copy(
            id = "s2",
            screenshotBase64 = canvasFrameBase64(withPopup = true),
        )
        service.afterSwipe = after
        val engine = buildEngine(provider, service)

        val outcome = engine.run("左滑游戏列表", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("已滑动", (outcome as AgentOutcome.Success).summary)
        assertEquals("single swipe must stop after one swipe", 1, service.swipes.size)
        assertEquals("host completion must not ask the model again", 1, provider.decideCalls.get())
    }

    @Test
    fun singleSwipeInstructionDoesNotCompleteOnCanvasWhenScreenshotUnchanged() = runBlocking {
        val provider = AlwaysSwipeProvider()
        val service = Robolectric.buildService(SwipeService::class.java).create().get()
        val before = gameSnapshot("s1", screenshot = canvasFrameBase64(withPopup = true))
        service.current = before
        service.afterSwipe = before.copy(id = "s2")
        val engine = buildEngine(provider, service)

        val outcome = engine.run("左滑游戏列表", callbacks())

        assertTrue("unchanged canvas swipe must not report success: $outcome", outcome is AgentOutcome.Failed)
        assertEquals("unexpected outcome: $outcome", "loop_detected", (outcome as AgentOutcome.Failed).code)
        assertEquals("identical no-change swipe must stop on the second attempt", 2, service.swipes.size)
    }

    @Test
    fun singleSwipeInstructionOnSemanticPageCompletesAfterTreeChange() = runBlocking {
        val provider = AlwaysSwipeProvider()
        val service = Robolectric.buildService(SwipeService::class.java).create().get()
        val before = gameSnapshot(
            id = "s1",
            screenshot = null,
            pageText = "列表 1",
            elements = listOf(listItem("列表 1")),
        )
        service.current = before
        service.afterSwipe = before.copy(
            id = "s2",
            pageText = "列表 2",
            elements = listOf(listItem("列表 2")),
            fingerprint = "fp-list-2",
            contentVersion = 2L,
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("左滑列表", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("已滑动", (outcome as AgentOutcome.Success).summary)
        assertEquals(1, service.swipes.size)
        assertEquals(1, provider.decideCalls.get())
    }
}

private fun gameSnapshot(
    id: String,
    screenshot: String?,
    pageText: String = "",
    elements: List<ScreenElement> = emptyList(),
): UiSnapshot = UiSnapshot(
    id = id,
    packageName = "com.example.game",
    windowPackages = listOf("com.example.game"),
    width = 1000,
    height = 1000,
    rotation = 0,
    timestamp = 1L,
    elements = elements,
    pageText = pageText,
    fingerprint = "fp-$id",
    busy = false,
    hasSensitiveField = false,
    screenshotBase64 = screenshot,
    screenshotWidth = 200,
    screenshotHeight = 200,
    secureProbed = true,
    windowIdentity = "id=1|title=Game|class=MainActivity",
    windowVersion = 1L,
    contentVersion = 1L,
)

private fun listItem(text: String): ScreenElement = ScreenElement(
    id = 1,
    text = text,
    description = "",
    hint = "",
    viewId = "",
    className = "android.widget.TextView",
    bounds = Rect(0, 200, 1000, 400),
    clickable = true,
    longClickable = false,
    scrollable = false,
    editable = false,
    checkable = false,
    checked = false,
    enabled = true,
    packageName = "com.example.app",
)

private fun canvasFrameBase64(withPopup: Boolean): String {
    val bitmap = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(Color.rgb(20, 30, 45))
    if (withPopup) {
        val popup = IntArray(120 * 100) { Color.rgb(245, 225, 120) }
        bitmap.setPixels(popup, 0, 120, 40, 50, 120, 100)
    }
    val out = ByteArrayOutputStream()
    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
    bitmap.recycle()
    return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
}
