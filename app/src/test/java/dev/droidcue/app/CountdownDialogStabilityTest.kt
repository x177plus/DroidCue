package dev.droidcue.app

import android.app.Application
import android.graphics.Rect
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.LiveTargetScope
import dev.droidcue.app.accessibility.PageContextEvidence
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.TargetLookupStatus
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.VisibleWindowPackages
import dev.droidcue.app.accessibility.fingerprintOf
import dev.droidcue.app.accessibility.hasCountdownVolatileText
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.ScreenContinuityPolicy
import dev.droidcue.app.agent.ScreenContinuityResult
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
class CountdownDialogStabilityTest {
    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
    }

    @Test
    fun tickingCountdownTextDoesNotInvalidatePermissionDialogContinuity() {
        val expectedElements = dialogElements(7)
        val currentElements = dialogElements(6, countdownBoundsShift = true)
        val expected = dialogSnapshot("A1", expectedElements, contentVersion = 10)
        val current = dialogSnapshot("A2", currentElements, contentVersion = 11)
        val target = ElementTargetResolver.specOf(expectedElements[1])

        assertEquals(fingerprintOf(PKG, expectedElements), fingerprintOf(PKG, currentElements))
        val expectedContext = pageContextEvidence(PKG, expectedElements, target)
        val currentContext = pageContextEvidence(PKG, currentElements, target)
        assertEquals(expectedContext.fingerprint, currentContext.fingerprint)
        assertTrue(expected.hasCountdownVolatileText())
        assertTrue(
            ScreenContinuityPolicy.evaluate(expected, current, contextTarget = target) is ScreenContinuityResult.Same,
        )

        val changedPrompt = currentElements.mapIndexed { index, element ->
            if (index == 0) element.copy(description = "是否允许访问通讯录") else element
        }
        assertFalse(fingerprintOf(PKG, expectedElements) == fingerprintOf(PKG, changedPrompt))
        assertTrue(
            ScreenContinuityPolicy.evaluate(
                expected,
                current.copy(elements = changedPrompt, fingerprint = fingerprintOf(PKG, changedPrompt)),
                contextTarget = target,
            ) is ScreenContinuityResult.Stale,
        )
    }

    @Test
    fun permissionDialogTapProceedsWhenCountdownTicksBetweenObservationAndDispatch() = runBlocking {
        val provider = OneTapProvider(elementId = 1)
        val service = Robolectric.buildService(CountdownDialogService::class.java).create().get()
        service.current = dialogSnapshot("A1", dialogElements(7), contentVersion = 10)
        val engine = buildEngine(provider, service)

        val outcome = engine.run("允许权限", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("允许", service.tappedLabels.single())
        val guard = service.dispatchGuards.single()
        assertNotNull(guard)
        // The dialog's countdown bumps contentVersion every second; dispatch binds normalized
        // fingerprints/context instead of the ticking version.
        assertNull(guard?.expectedContentVersion)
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
                        id = "tap_allow",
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
                        arguments = buildJsonObject { put("summary", "已允许") },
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

    private class CountdownDialogService : DroidCueAccessibilityService() {
        @Volatile var current: UiSnapshot = dialogSnapshot("A1", dialogElements(7), contentVersion = 10)
        private val captures = AtomicInteger(0)
        private val dispatched = AtomicInteger(0)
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
            if (dispatched.get() > 0) {
                val closed = UiSnapshot(
                    id = "A${captures.incrementAndGet()}",
                    packageName = "com.example.after",
                    windowPackages = listOf("com.example.after"),
                    width = 1080,
                    height = 2400,
                    rotation = 0,
                    timestamp = System.currentTimeMillis(),
                    elements = emptyList(),
                    pageText = "已允许",
                    fingerprint = "after-allow",
                    busy = false,
                    hasSensitiveField = false,
                    windowIdentity = "id=1|title=Test|class=TestActivity",
                    windowVersion = 55L,
                    contentVersion = 20L,
                )
                current = closed
                return CaptureResult.Ok(closed)
            }
            val tick = captures.getAndIncrement()
            val seconds = (7 - tick).coerceAtLeast(1)
            val snapshot = dialogSnapshot(
                id = "A${tick + 1}",
                elements = dialogElements(seconds, countdownBoundsShift = tick % 2 == 1),
                contentVersion = 10L + tick,
            )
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

    private fun buildEngine(provider: ModelProvider, service: CountdownDialogService): AgentEngine {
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
        private const val PKG = "com.vivo.frameworkui"

        private fun dialogElements(seconds: Int, countdownBoundsShift: Boolean = false): List<ScreenElement> {
            val countdownText = "禁止（${seconds}s）"
            val right = if (countdownBoundsShift) 1321 else 1320
            return listOf(
                element(
                    id = 0,
                    text = "是否允许 DroidCue 访问此设备？",
                    viewId = "android:id/message",
                    className = "android.widget.TextView",
                    bounds = Rect(200, 300, 2200, 600),
                ),
                element(
                    id = 1,
                    text = "",
                    description = "允许",
                    viewId = "android:id/button1",
                    className = "android.widget.Button",
                    bounds = Rect(870, 690, 1530, 828),
                ),
                element(
                    id = 2,
                    text = "",
                    description = countdownText,
                    labelHint = countdownText,
                    viewId = "android:id/button2",
                    className = "android.widget.Button",
                    bounds = Rect(1079, 879, right, 1000),
                ),
            )
        }

        private fun element(
            id: Int,
            text: String,
            description: String = "",
            labelHint: String = "",
            viewId: String,
            className: String,
            bounds: Rect,
        ): ScreenElement = ScreenElement(
            id = id,
            text = text,
            description = description,
            hint = "",
            viewId = viewId,
            className = className,
            bounds = bounds,
            clickable = className.endsWith("Button"),
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = PKG,
            labelHint = labelHint,
        )

        private fun dialogSnapshot(
            id: String,
            elements: List<ScreenElement>,
            contentVersion: Long,
        ): UiSnapshot = UiSnapshot(
            id = id,
            packageName = PKG,
            windowPackages = listOf(PKG),
            width = 1080,
            height = 2400,
            rotation = 0,
            timestamp = System.currentTimeMillis(),
            elements = elements,
            pageText = elements.joinToString("\n") { it.completeTextContext() },
            fingerprint = fingerprintOf(PKG, elements),
            busy = false,
            hasSensitiveField = false,
            windowIdentity = "id=54|title=Permission|class=Dialog",
            windowVersion = 54L,
            contentVersion = contentVersion,
            secureProbed = true,
        )
    }
}
