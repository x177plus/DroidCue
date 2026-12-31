package dev.droidcue.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.Base64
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

/**
 * Motion stability plan:
 * - stable observations keep the ordinary fast path (no moved-target flag),
 * - an unsettled element tap allows unique live-node re-resolution,
 * - an unsettled coordinate tap takes one fresh capture and refines against it,
 * - a page switch during that fresh capture fails stale without dispatching old coordinates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MotionStabilityDispatchTest {
    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
    }

    private class ScriptedProvider(private val decisions: List<ModelDecision>) : ModelProvider {
        val calls = AtomicInteger(0)
        val refineTurns = CopyOnWriteArrayList<ModelTurn>()

        override val displayName: String = "scripted-motion"

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            val index = calls.getAndIncrement()
            if (index > 0) refineTurns += turn
            return decisions.getOrElse(index) {
                ModelDecision(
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
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = """{"needs_vision":true,"reason":"需要观察屏幕"}"""
    }

    private class MotionService : DroidCueAccessibilityService() {
        var frames: List<UiSnapshot> = emptyList()
        var closed: UiSnapshot = UiSnapshot(
            id = "C0",
            packageName = PACKAGE,
            windowPackages = listOf(PACKAGE),
            width = 1000,
            height = 1000,
            rotation = 0,
            timestamp = 0L,
            elements = emptyList(),
            pageText = "",
            fingerprint = "closed",
            busy = false,
            hasSensitiveField = false,
        )
        @Volatile var probeEnabled: Boolean = true
        val captureCalls = AtomicInteger(0)
        val guards = CopyOnWriteArrayList<ActionDispatchGuard?>()
        val taps = CopyOnWriteArrayList<Pair<Float, Float>>()
        val tappedLabels = CopyOnWriteArrayList<String>()
        private val dispatched = AtomicInteger(0)
        @Volatile private var current: UiSnapshot = closed

        override fun shouldProbeMotion(snapshot: UiSnapshot): Boolean =
            probeEnabled && super.shouldProbeMotion(snapshot)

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
            val index = captureCalls.getAndIncrement()
            val snapshot = if (dispatched.get() > 0 && !skipScreenshot) {
                closed
            } else {
                frames.getOrElse(index) { closed }
            }
            if (!skipScreenshot) current = snapshot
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
            guards += guard
            dispatched.incrementAndGet()
            return ActionResult.Success("已点击 ${element.readableName}", dispatched = true)
        }

        override suspend fun performTapAt(
            x: Float,
            y: Float,
            guard: ActionDispatchGuard?,
            approvedTargets: List<ElementTargetSpec>?,
            requireUnidentifiedPoint: Boolean,
            secureState: SecureScreenState,
        ): ActionResult {
            taps += x to y
            guards += guard
            dispatched.incrementAndGet()
            return ActionResult.Success("已点击", dispatched = true)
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

    private fun buildEngine(provider: ModelProvider, service: MotionService): AgentEngine {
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

    private fun screenshot(width: Int = 200, height: Int = 200): String {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(24, 32, 48))
        val out = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        bitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun element(id: Int, bounds: Rect): ScreenElement = ScreenElement(
        id = id,
        text = "打开",
        description = "",
        hint = "",
        labelHint = "打开",
        viewId = "button_$id",
        className = "android.widget.Button",
        packageName = PACKAGE,
        bounds = bounds,
        checked = false,
        enabled = true,
        clickable = true,
        longClickable = false,
        scrollable = false,
        editable = false,
        checkable = false,
        windowIdentity = WINDOW_IDENTITY,
    )

    private fun baseSnapshot(
        id: String,
        elements: List<ScreenElement> = emptyList(),
        unsettled: Boolean = false,
        pkg: String = PACKAGE,
        withShot: Boolean = false,
    ): UiSnapshot = UiSnapshot(
        id = id,
        packageName = pkg,
        windowPackages = listOf(pkg),
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = elements,
        pageText = elements.joinToString("\n") { it.label },
        fingerprint = if (elements.isEmpty()) "fp-$id" else fingerprintOf(pkg, elements),
        busy = false,
        hasSensitiveField = false,
        screenshotBase64 = if (withShot) screenshot() else null,
        screenshotWidth = if (withShot) 200 else 0,
        screenshotHeight = if (withShot) 200 else 0,
        secureProbed = true,
        windowIdentity = WINDOW_IDENTITY,
        windowVersion = 1L,
        contentVersion = 1L,
        unsettled = unsettled,
    )

    private fun tapCall(snapshotId: String, elementId: Int? = null, x: Int? = null, y: Int? = null) =
        ModelToolCall(
            id = "tap_target",
            name = "tap",
            arguments = buildJsonObject {
                put("snapshotId", snapshotId)
                if (elementId != null) put("elementId", elementId)
                if (x != null) put("x", x)
                if (y != null) put("y", y)
            },
        )

    private fun finishCall() = ModelDecision(
        null,
        listOf(
            ModelToolCall(
                id = "finish",
                name = "finish",
                arguments = buildJsonObject { put("summary", "已完成") },
            ),
        ),
    )

    @Test
    fun motionProbeThatSeesSamePageClearsUnsettledFastElementTap() = runBlocking {
        val initial = baseSnapshot("A1", listOf(element(0, Rect(80, 200, 400, 300))), unsettled = true)
        val probe = initial.copy(id = "P1")
        val service = Robolectric.buildService(MotionService::class.java).create().get().apply {
            frames = listOf(initial, probe, baseSnapshot("C1"))
            closed = baseSnapshot("C1")
        }
        val provider = ScriptedProvider(listOf(ModelDecision(null, listOf(tapCall("A1", elementId = 0))), finishCall()))
        val outcome = buildEngine(provider, service).run("点击打开", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(listOf("打开"), service.tappedLabels)
        assertEquals(3, service.captureCalls.get())
        assertEquals(false, service.guards.single()?.allowMovedTarget)
    }

    @Test
    fun unsettledElementTapAllowsMovedTargetWhenProbeStillDiffers() = runBlocking {
        val initial = baseSnapshot("A1", listOf(element(0, Rect(80, 200, 400, 300))), unsettled = true)
        val moved = initial.copy(
            id = "P1",
            elements = listOf(element(0, Rect(80, 240, 400, 340))),
        ).let { it.copy(fingerprint = fingerprintOf(PACKAGE, it.elements)) }
        val service = Robolectric.buildService(MotionService::class.java).create().get().apply {
            frames = listOf(initial, moved, baseSnapshot("C1"))
            closed = baseSnapshot("C1")
        }
        val provider = ScriptedProvider(listOf(ModelDecision(null, listOf(tapCall("A1", elementId = 0))), finishCall()))
        val outcome = buildEngine(provider, service).run("点击打开", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(listOf("打开"), service.tappedLabels)
        assertEquals(true, service.guards.single()?.allowMovedTarget)
    }

    @Test
    fun unsettledCoordinateTapRefinesAgainstFreshCapture() = runBlocking {
        val initial = baseSnapshot("A1", unsettled = true, withShot = true)
        val fresh = baseSnapshot("B1", unsettled = false, withShot = true)
        val service = Robolectric.buildService(MotionService::class.java).create().get().apply {
            probeEnabled = false
            frames = listOf(initial, fresh, baseSnapshot("C1"))
            closed = baseSnapshot("C1")
        }
        val refineTap = ModelDecision(
            null,
            listOf(
                ModelToolCall(
                    id = "refined",
                    name = "tap",
                    arguments = buildJsonObject {
                        put("x", 500)
                        put("y", 500)
                    },
                ),
            ),
        )
        val provider = ScriptedProvider(listOf(ModelDecision(null, listOf(tapCall("A1", x = 800, y = 100))), refineTap, finishCall()))
        val outcome = buildEngine(provider, service).run("点击屏幕上的图案", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(1, service.taps.size)
        val (x, y) = service.taps.single()
        // Same crop geometry as the existing coordinate refine test: coarse (800,100) -> refined (800,170).
        assertEquals(800f, x, 0.5f)
        assertEquals(170f, y, 0.5f)
        assertEquals(3, service.captureCalls.get())
        assertEquals(3, provider.calls.get())
    }

    @Test
    fun unsettledCoordinateTapPageSwitchFailsStaleWithoutDispatch() = runBlocking {
        val initial = baseSnapshot("A1", unsettled = true, withShot = true)
        val switched = baseSnapshot("B1", pkg = "com.example.other", unsettled = false, withShot = true)
        val service = Robolectric.buildService(MotionService::class.java).create().get().apply {
            probeEnabled = false
            frames = listOf(initial, switched, baseSnapshot("C1"))
            closed = baseSnapshot("C1")
        }
        val provider = ScriptedProvider(listOf(ModelDecision(null, listOf(tapCall("A1", x = 800, y = 100))), finishCall()))
        val outcome = buildEngine(provider, service).run("点击屏幕上的图案", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertTrue("old coordinates must not dispatch after page switch", service.taps.isEmpty())
        assertTrue("fresh capture must run before deciding stale: ${service.captureCalls.get()}", service.captureCalls.get() >= 2)
    }

    companion object {
        private const val PACKAGE = "com.example.app"
        private const val WINDOW_IDENTITY = "id=1|title=Main|class=MainActivity"
    }
}
