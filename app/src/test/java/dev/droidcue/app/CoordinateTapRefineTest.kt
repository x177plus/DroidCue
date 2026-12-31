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
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.CanvasGridPolicy
import dev.droidcue.app.agent.OverlayControlPolicy
import dev.droidcue.app.agent.OverlayEdgeControl
import dev.droidcue.app.agent.RefineCropPolicy
import dev.droidcue.app.agent.SingleCloseTaskPolicy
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
import dev.droidcue.app.service.OverlayRect
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Main-loop coordinate taps use a 768px full-screen screenshot where a small icon is only a few
 * pixels tall. They must be refined on a magnified local crop, while a failed/timed-out refine
 * must fall back to the primary coordinates instead of failing the task.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CoordinateTapRefineTest {

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
    }

    private class RecordingService : DroidCueAccessibilityService() {
        val taps = CopyOnWriteArrayList<Pair<Float, Float>>()
        val elementTaps = CopyOnWriteArrayList<String>()
        val keys = CopyOnWriteArrayList<String>()
        val captureCalls = AtomicInteger(0)
        val captureMaxSides = CopyOnWriteArrayList<Int>()
        val afterTapSequence = CopyOnWriteArrayList<UiSnapshot>()
        val captureQueue = CopyOnWriteArrayList<UiSnapshot>()
        @Volatile var failNextCapture: Boolean = false
        @Volatile var afterTap: UiSnapshot? = null
        @Volatile var afterKey: UiSnapshot? = null
        @Volatile var current: UiSnapshot = UiSnapshot(
            id = "boot",
            packageName = "com.example.boot",
            windowPackages = listOf("com.example.boot"),
            width = 1000,
            height = 1000,
            rotation = 0,
            timestamp = 0L,
            elements = emptyList(),
            pageText = "",
            fingerprint = "boot",
            busy = false,
            hasSensitiveField = false,
        )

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
            captureMaxSides += screenshotMaxSide
            if (failNextCapture) {
                failNextCapture = false
                return CaptureResult.Error("capture failed by test")
            }
            if (captureQueue.isNotEmpty()) {
                return CaptureResult.Ok(captureQueue.removeAt(0))
            }
            return CaptureResult.Ok(current)
        }

        override suspend fun performTapElement(
            element: ScreenElement,
            preferGesture: Boolean,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            elementTaps += element.readableName
            if (afterTapSequence.isNotEmpty()) {
                current = afterTapSequence.removeAt(0)
            } else {
                afterTap?.let { current = it }
            }
            return ActionResult.Success("已点击 ${element.readableName}", dispatched = true)
        }

        override suspend fun performGlobalAction(
            key: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            keys += key
            afterKey?.let { current = it }
            return ActionResult.Success("已执行按键 $key", dispatched = true)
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
            if (afterTapSequence.isNotEmpty()) {
                current = afterTapSequence.removeAt(0)
            } else {
                afterTap?.let { current = it }
            }
            return ActionResult.Success("已点击", dispatched = true)
        }

        override suspend fun observePageContextEvidence(
            expectedPackage: String,
            target: ElementTargetSpec?,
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

    private class ScriptedModel(
        private val refineDecision: ModelDecision?,
    ) : ModelProvider {
        val decideCalls = AtomicInteger(0)
        val completeCalls = AtomicInteger(0)
        val allTurns = CopyOnWriteArrayList<ModelTurn>()
        val refineTurns = CopyOnWriteArrayList<ModelTurn>()
        val refineSystemPrompts = CopyOnWriteArrayList<String>()

        override val displayName: String = "scripted"

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            allTurns += turn
            return when (decideCalls.getAndIncrement()) {
                0 -> ModelDecision(
                    null,
                    listOf(
                        ModelToolCall(
                            id = "coarse_tap",
                            name = "tap",
                            arguments = buildJsonObject {
                                put("snapshotId", "s1")
                                put("x", 800)
                                put("y", 100)
                            },
                        ),
                    ),
                )
                1 -> {
                    refineTurns += turn
                    if (systemPrompt.contains("精确定位器")) refineSystemPrompts += systemPrompt
                    refineDecision ?: finish("无法精确定位")
                }
                else -> finish("已完成")
            }
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String {
            completeCalls.incrementAndGet()
            return """{"needs_vision":true,"reason":"需要观察屏幕"}"""
        }
    }

    private fun callbacks(
        isCancelled: () -> Boolean = { false },
        onAudit: (String, String, String, String, String) -> Unit = { _, _, _, _, _ -> },
        onStep: (dev.droidcue.app.data.TaskStepData) -> Unit = {},
    ): AgentCallbacks = AgentCallbacks(
        isCancelled = isCancelled,
        awaitConfirmation = { _: ConfirmationRequest -> ConfirmationChoice.APPROVED },
        consumeExtraInstruction = { null },
        onStep = onStep,
        onProgress = {},
        onAudit = onAudit,
    )

    private fun screenshotBase64(width: Int = 200, height: Int = 200): String {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(24, 32, 48))
        val out = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        bitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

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

    /** Small localized square near the click point for local_compact / moving-blob frames. */
    private fun canvasLocalizedFrameBase64(
        left: Int,
        top: Int,
        size: Int = 20,
        shade: Int = 235,
    ): String {
        val bitmap = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(20, 30, 45))
        val blob = IntArray(size * size) { Color.rgb(shade, shade, shade) }
        bitmap.setPixels(blob, 0, size, left, top, size, size)
        val out = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        bitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** High-amplitude scattered noise frame: isolated changed cells stay diffuse/animated. */
    private fun noisyCanvasFrameBase64(): String {
        val w = 128
        val h = 72
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val v = if ((x + y) % 2 == 0) 240 else 35
                pixels[y * w + x] = Color.rgb(v, v, v)
            }
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        val out = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        bitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun screenEl(
        id: Int,
        text: String,
        bounds: Rect,
        clickable: Boolean = false,
        className: String = "android.widget.TextView",
        description: String = "",
    ): ScreenElement = ScreenElement(
        id = id,
        text = text,
        description = description,
        hint = "",
        viewId = "",
        className = className,
        bounds = bounds,
        clickable = clickable,
        longClickable = false,
        scrollable = false,
        editable = false,
        checkable = false,
        checked = false,
        enabled = true,
        packageName = "com.example.game",
    )

    private fun snapshot(): UiSnapshot = UiSnapshot(
        id = "s1",
        packageName = "com.example.game",
        windowPackages = listOf("com.example.game"),
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = emptyList(),
        pageText = "游戏界面",
        fingerprint = "fp-game",
        busy = false,
        hasSensitiveField = false,
        screenshotBase64 = screenshotBase64(),
        screenshotWidth = 200,
        screenshotHeight = 200,
        secureProbed = true,
        windowIdentity = "id=1|title=Game|class=MainActivity",
        windowVersion = 1L,
        contentVersion = 1L,
    )

    private fun buildEngine(
        provider: ModelProvider,
        service: RecordingService,
        overlay: OverlayEdgeControl? = null,
        elapsedClock: () -> Long = { System.nanoTime() / 1_000_000L },
        pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    ): AgentEngine {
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
            elapsedClock = elapsedClock,
            pause = pause,
            overlayEdgeControl = overlay,
        )
    }

    @Test
    fun mainLoopCoordinateTapUsesLocalCropRefinedCoordinates() = runBlocking {
        val provider = ScriptedModel(
            refineDecision = ModelDecision(
                null,
                listOf(
                    ModelToolCall(
                        id = "refined_tap",
                        name = "tap",
                        arguments = buildJsonObject {
                            put("x", 500)
                            put("y", 500)
                        },
                    ),
                ),
            ),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot()
        val engine = buildEngine(provider, service)

        val outcome = engine.run("点击屏幕上的图标", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        // P1: the 1280px grid screenshot is dispatched first; only the unchanged canvas drives
        // one feedback crop refine (crosshair + grid) and one geometric retry.
        assertEquals("first coarse tap plus one feedback retry", 2, service.taps.size)
        val (coarseX, coarseY) = service.taps[0]
        assertEquals(800f, coarseX, 0.5f)
        assertEquals(100f, coarseY, 0.5f)
        val (x, y) = service.taps[1]
        // Crop around coarse (800,100) on 200x200 starts at left=126, top=0 with 68x68 size.
        // Local refine center (500,500) maps to pixel (160,34) = normalized (800,170).
        assertEquals(800f, x, 0.5f)
        assertEquals(170f, y, 0.5f)
        assertEquals(3, provider.decideCalls.get())
        assertEquals(1, provider.refineTurns.size)
        val refineTurn = provider.refineTurns.single()
        assertTrue(refineTurn.instruction.contains("第一轮粗定位点附近"))
        // Grid overlay adds no padding: the refine image size equals the crop output content size.
        val geometry = RefineCropPolicy.geometry(200, 200, 800.0, 100.0)!!
        val (outW, outH) = RefineCropPolicy.outputSize(geometry.cropWidth, geometry.cropHeight)
        assertEquals("refine turn width must equal crop content width", outW, refineTurn.screenshotWidth)
        assertEquals("refine turn height must equal crop content height", outH, refineTurn.screenshotHeight)
        assertEquals(outW, CanvasGridPolicy.spec(outW, outH).width)
        assertEquals(outH, CanvasGridPolicy.spec(outW, outH).height)
        assertFalse("refine grid prompt must not mention ruler bands", refineTurn.snapshotPrompt.contains("刻度带"))
        assertFalse("refine grid prompt must not claim padded image", refineTurn.snapshotPrompt.contains("整张图片不是全屏图像"))
        assertTrue("crosshair prompt missing: ${refineTurn.snapshotPrompt}",
            refineTurn.snapshotPrompt.contains("准星"))
        assertTrue(refineTurn.snapshotPrompt.contains("不要切换"))
        assertTrue(refineTurn.snapshotPrompt.contains("相对本裁剪图的 0-1000"))
        assertTrue(refineTurn.snapshotPrompt.contains("网格"))
        assertTrue(refineTurn.snapshotPrompt.contains("使用网格刻度"))
        assertTrue(refineTurn.snapshotPrompt.contains("图标目标取图标本身中心"))
        assertTrue(refineTurn.snapshotPrompt.contains("用户原话：点击屏幕上的图标"))
        assertTrue(refineTurn.snapshotPrompt.contains("目标：点击屏幕上的图标"))
        assertTrue(provider.refineSystemPrompts.single().contains("准星"))
        val mainTurn = provider.allTurns.first()
        assertNotNull(mainTurn.screenshotBase64)
        assertTrue("canvas main snapshot prompt needs grid guidance: ${mainTurn.snapshotPrompt}",
            mainTurn.snapshotPrompt.contains("10×10 坐标网格"))
        assertTrue(mainTurn.snapshotPrompt.contains("不要读错格"))
    }

    @Test
    fun fullscreenClickableCanvasElementStillRefinesCoordinateTap() = runBlocking {
        val provider = ScriptedModel(
            refineDecision = ModelDecision(
                null,
                listOf(
                    ModelToolCall(
                        id = "refined_tap",
                        name = "tap",
                        arguments = buildJsonObject {
                            put("x", 500)
                            put("y", 500)
                        },
                    ),
                ),
            ),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(
            elements = listOf(
                ScreenElement(
                    id = 1,
                    text = "",
                    description = "",
                    hint = "",
                    viewId = "",
                    className = "android.view.View",
                    bounds = Rect(0, 0, 1000, 1000),
                    clickable = true,
                    longClickable = false,
                    scrollable = false,
                    editable = false,
                    checkable = false,
                    checked = false,
                    enabled = true,
                    packageName = "com.example.game",
                ),
            ),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("点击屏幕上的图标", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(2, service.taps.size)
        assertEquals(800f, service.taps[0].first, 0.5f)
        assertEquals(100f, service.taps[0].second, 0.5f)
        assertEquals("feedback retry uses the refined crop point", 170f, service.taps[1].second, 0.5f)
        assertEquals("single full-screen canvas root still refines via feedback", 1, provider.refineSystemPrompts.size)
        assertEquals(1, provider.refineTurns.size)
    }

    @Test
    fun coordinateTapLandingOnKnownElementSkipsRefine() = runBlocking {
        val provider = ScriptedModel(refineDecision = null)
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(
            pageText = "列表 1",
            elements = listOf(
                ScreenElement(
                    id = 1,
                    text = "按钮",
                    description = "",
                    hint = "",
                    viewId = "",
                    className = "android.widget.Button",
                    bounds = Rect(700, 50, 900, 150),
                    clickable = true,
                    longClickable = false,
                    scrollable = false,
                    editable = false,
                    checkable = false,
                    checked = false,
                    enabled = true,
                    packageName = "com.example.game",
                ),
            ),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("点击屏幕上的按钮", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(1, service.taps.size)
        val (x, y) = service.taps.single()
        assertEquals(800f, x, 0.5f)
        assertEquals(100f, y, 0.5f)
        assertEquals(
            "known-element coarse tap must not call the refine model",
            0,
            provider.refineSystemPrompts.size,
        )
        assertEquals(2, provider.decideCalls.get())
    }

    @Test
    fun semanticPageNotFoundRefineFallsBackToCoarseCoordinatesWithoutFailingTask() = runBlocking {
        val provider = ScriptedModel(refineDecision = finish("裁剪图中找不到目标"))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(
            pageText = "设置列表",
            elements = listOf(
                ScreenElement(
                    id = 1,
                    text = "设置",
                    description = "",
                    hint = "",
                    viewId = "",
                    className = "android.widget.TextView",
                    bounds = Rect(0, 0, 200, 100),
                    clickable = false,
                    longClickable = false,
                    scrollable = false,
                    editable = false,
                    checkable = false,
                    checked = false,
                    enabled = true,
                    packageName = "com.example.game",
                ),
            ),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("点击屏幕上的图案", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(1, service.taps.size)
        val (x, y) = service.taps.single()
        assertEquals(800f, x, 0.5f)
        assertEquals(100f, y, 0.5f)
        assertEquals(3, provider.decideCalls.get())
    }

    @Test
    fun canvasNotFoundFeedbackRefineDoesNotRetryAndReportsMiss() = runBlocking {
        val provider = ScriptedModel(refineDecision = finish("裁剪图中找不到目标"))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot()
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("点击屏幕上的图标", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("canvas coarse point dispatches once; NotFound feedback must not retry", 1, service.taps.size)
        assertEquals(800f, service.taps.single().first, 0.5f)
        assertEquals(100f, service.taps.single().second, 0.5f)
        val tapStep = steps.firstOrNull { it.result == "success" && it.actionSummary.contains("坐标") }
        assertNotNull("tap step missing: $steps", tapStep)
        assertTrue("miss wording missing in summary: ${tapStep?.actionSummary}",
            tapStep!!.actionSummary.contains("画面未变化，可能未命中"))
        assertTrue("miss wording missing in postcheck: ${tapStep.postcheck}",
            tapStep.postcheck.contains("画面未变化，可能未命中"))
        assertTrue("no feedback refine failure abort expected: $steps", steps.none { it.result == "failed" })
        assertEquals(3, provider.decideCalls.get())
    }

    @Test
    fun closePopupOnCanvasSkipsTextPlannerAndUsesCloseVisualPrompt() = runBlocking {
        val provider = ScriptedModel(
            refineDecision = ModelDecision(
                null,
                listOf(
                    ModelToolCall(
                        id = "refined_tap",
                        name = "tap",
                        arguments = buildJsonObject {
                            put("x", 500)
                            put("y", 500)
                        },
                    ),
                ),
            ),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(pageText = "", elements = emptyList())
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭弹窗", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("coarse canvas tap plus one feedback retry", 2, service.taps.size)
        assertEquals(800f, service.taps[0].first, 0.5f)
        assertEquals(100f, service.taps[0].second, 0.5f)
        assertEquals(800f, service.taps[1].first, 0.5f)
        assertEquals(170f, service.taps[1].second, 0.5f)
        assertTrue("unchanged canvas must report possible miss: ${(outcome as AgentOutcome.Success).summary}",
            outcome.summary.contains("画面未变化，可能未命中"))
        assertEquals("close popup must skip TextPlanner", 0, provider.completeCalls.get())
        val visionPrompt = provider.allTurns.first().instruction
        assertTrue("close-icon visual branch missing: $visionPrompt",
            visionPrompt.contains("位置/图标/关闭目标"))
        assertTrue(visionPrompt.contains("关闭按钮"))
        assertTrue("canvas full-screen grid prompt missing: $visionPrompt",
            visionPrompt.contains("10×10 坐标网格"))
        assertEquals("one feedback refine call on miss", 1, provider.refineTurns.size)
        assertEquals(2, provider.decideCalls.get())
    }

    @Test
    fun tapOnDroidCueOverlayAreaIsRejectedWithoutDispatching() = runBlocking {
        val provider = SparseScriptedModel(tapX = 500.0, tapY = 125.0)
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(screenshotBase64 = null, screenshotWidth = 0, screenshotHeight = 0)
        val overlay = object : OverlayEdgeControl {
            override suspend fun setEdgeCollapsed(collapse: Boolean): Boolean = true
            override fun overlayBoundsOnScreen(): OverlayRect = OverlayRect(300, 50, 700, 200)
        }
        val engine = buildEngine(provider, service, overlay)

        val outcome = engine.run("点击屏幕上的图案", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertTrue("overlay-area coordinate must not dispatch: ${service.taps}", service.taps.isEmpty())
        assertEquals(2, provider.decideCalls.get())
    }

    @Test
    fun singleCloseCoordinateTapWithoutCloseEvidenceDoesNotClaimClosed() = runBlocking {
        // Bare "关闭" + coordinate tap cannot prove the tap hit a close icon (it could be an ad or
        // any other control), so the host must not report "已关闭"/verified=true.
        val provider = SparseScriptedModel(tapX = 800.0, tapY = 100.0)
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(
            id = "s2",
            screenshotBase64 = canvasFrameBase64(withPopup = false),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertTrue(
            "coordinate tap without close evidence must not report 已关闭: ${(outcome as AgentOutcome.Success).summary}",
            outcome.summary != "已关闭",
        )
        assertEquals("single close coordinate tap still dispatches once", 1, service.taps.size)
        // Main decision + fallback finish decision (no auto "已关闭" terminal).
        assertEquals(2, provider.decideCalls.get())
        assertEquals("bare close must skip TextPlanner", 0, provider.completeCalls.get())
    }

    @Test
    fun singleCloseInstructionDoesNotCompleteOnCanvasWhenScreenshotIsUnchanged() = runBlocking {
        val provider = SparseScriptedModel(tapX = 800.0, tapY = 100.0)
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2")
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("关闭", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("完成", (outcome as AgentOutcome.Success).summary)
        assertEquals("unchanged screenshot must not report 已关闭", 2, service.taps.size)
        assertEquals("feedback retry uses refined point", 170f, service.taps[1].second, 0.5f)
        // Main decision + one feedback crop-refine + post-close model fallback; at most one retry.
        assertEquals(3, provider.decideCalls.get())
        assertEquals("bare close must skip TextPlanner", 0, provider.completeCalls.get())
        assertTrue("first tap must note the planned feedback retry: $steps",
            steps.any { it.postcheck.contains("首次点击画面未变化") })
        assertTrue("retry miss must be reported: $steps",
            steps.any { it.actionSummary.contains("画面未变化，可能未命中") })
    }

    @Test
    fun singleCloseInstructionCompletesAfterOneSuccessfulCloseElementTap() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapElementDecision(1)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val closeElement = ScreenElement(
            id = 1,
            text = "关闭",
            description = "",
            hint = "",
            viewId = "",
            className = "android.widget.Button",
            bounds = Rect(700, 50, 900, 150),
            clickable = true,
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = "com.example.game",
        )
        val before = snapshot().copy(
            screenshotBase64 = null,
            screenshotWidth = 0,
            screenshotHeight = 0,
            pageText = "弹窗",
            elements = listOf(closeElement),
        )
        service.current = before
        service.afterTap = before.copy(
            id = "s2",
            pageText = "弹窗已关闭",
            fingerprint = "fp-closed",
            contentVersion = 2L,
            elements = emptyList(),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("已关闭", (outcome as AgentOutcome.Success).summary)
        assertEquals(1, service.elementTaps.size)
        assertTrue("host completion must stop after one verified close action", provider.decideCalls.get() == 1)
    }

    @Test
    fun singleCloseAdTapOrBackNavigationDoesNotClaimClosed() = runBlocking {
        val adElement = ScreenElement(
            id = 1,
            text = "广告",
            description = "",
            hint = "",
            viewId = "",
            className = "android.widget.Button",
            bounds = Rect(700, 50, 900, 150),
            clickable = true,
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = "com.example.game",
        )
        val before = snapshot().copy(
            screenshotBase64 = null,
            screenshotWidth = 0,
            screenshotHeight = 0,
            pageText = "弹窗 广告",
            elements = listOf(adElement),
        )
        // Tapping an ad/link changes the page; it must not be reported as "已关闭".
        run {
            val provider = ScriptedQueueModel(listOf(tapElementDecision(1)))
            val service = Robolectric.buildService(RecordingService::class.java).create().get()
            service.current = before
            service.afterTap = before.copy(
                id = "s2",
                pageText = "广告落地页",
                fingerprint = "fp-ad",
                contentVersion = 2L,
                elements = emptyList(),
            )
            val engine = buildEngine(provider, service)
            val outcome = engine.run("关闭", callbacks())
            assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
            assertTrue(
                "ad tap must not claim 已关闭: ${(outcome as AgentOutcome.Success).summary}",
                outcome.summary != "已关闭",
            )
            assertEquals(1, service.elementTaps.size)
        }
        // Back key changing the page must not be reported as a verified close either.
        run {
            val provider = ScriptedQueueModel(listOf(pressBackDecision()))
            val service = Robolectric.buildService(RecordingService::class.java).create().get()
            service.current = before
            service.afterKey = before.copy(
                id = "s2",
                pageText = "上一页",
                fingerprint = "fp-back",
                contentVersion = 2L,
                elements = emptyList(),
            )
            val engine = buildEngine(provider, service)
            val outcome = engine.run("关闭", callbacks())
            assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
            assertTrue(
                "back key must not claim 已关闭: ${(outcome as AgentOutcome.Success).summary}",
                outcome.summary != "已关闭",
            )
            assertEquals(listOf("back"), service.keys)
        }
    }

    @Test
    fun mainLoopCanvasHitUsesSingleMainDecisionWithoutPreRefine() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 100.0), finish("已完成")))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        val engine = buildEngine(provider, service)

        val outcome = engine.run("点击屏幕上的图案", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(1, service.taps.size)
        assertEquals(800f, service.taps.single().first, 0.5f)
        assertEquals(100f, service.taps.single().second, 0.5f)
        assertEquals("main decision + finish only", 2, provider.decideCalls.get())
        assertTrue(
            "hit must not call the crop-refine model: ${provider.systemPrompts}",
            provider.systemPrompts.none { it.contains("精确定位器") },
        )
        val firstTurn = provider.decideTurns.first()
        assertNotNull(firstTurn.screenshotBase64)
        // Robolectric legacy graphics does not rasterize Canvas draws, so verify the grid overlay
        // through its same-size image contract and grid prompt rather than byte inequality.
        assertEquals("grid image width must equal content width", 200, firstTurn.screenshotWidth)
        assertEquals("grid image height must equal content height", 200, firstTurn.screenshotHeight)
        assertTrue(firstTurn.snapshotPrompt.contains("10×10 坐标网格"))
        assertTrue(firstTurn.snapshotPrompt.contains("不要读错格"))
    }

    @Test
    fun mainLoopCanvasUnchangedSmallRefineShiftDoesNotRetry() = runBlocking {
        val provider = ScriptedQueueModel(
            listOf(
                tapDecision(800.0, 100.0),
                // Crop around (800,100) on 200x200: local (500,294) maps back to ~(800,100).
                tapDecision(500.0, 294.0),
                finish("已完成"),
            ),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2")
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("点击屏幕上的图标", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("small refine shift must not retry the tap", 1, service.taps.size)
        assertEquals(800f, service.taps.single().first, 0.5f)
        assertEquals(100f, service.taps.single().second, 0.5f)
        assertEquals(3, provider.decideCalls.get())
        assertEquals(1, provider.systemPrompts.count { it.contains("精确定位器") })
        assertTrue("miss note missing: $steps",
            steps.any { it.actionSummary.contains("画面未变化，可能未命中") })
        val refineTurn = provider.decideTurns[1]
        assertTrue(refineTurn.snapshotPrompt.contains("准星"))
        assertTrue(refineTurn.snapshotPrompt.contains("相对本裁剪图的 0-1000"))
        assertTrue(refineTurn.snapshotPrompt.contains("10×10 坐标网格"))
    }

    @Test
    fun mainLoopCanvasFeedbackRetryHitCompletesSingleCloseOnce() = runBlocking {
        val provider = ScriptedQueueModel(
            listOf(
                tapDecision(800.0, 100.0),
                tapDecision(500.0, 500.0),
            ),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTapSequence += before.copy(id = "s2")
        service.afterTapSequence += before.copy(
            id = "s3",
            screenshotBase64 = canvasFrameBase64(withPopup = false),
        )
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("关闭", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertTrue(
            "coordinate retry without close evidence must not claim 已关闭: ${(outcome as AgentOutcome.Success).summary}",
            outcome.summary != "已关闭",
        )
        assertEquals("one geometric retry tap", 2, service.taps.size)
        assertEquals(800f, service.taps[0].first, 0.5f)
        assertEquals(100f, service.taps[0].second, 0.5f)
        assertEquals(800f, service.taps[1].first, 0.5f)
        assertEquals(170f, service.taps[1].second, 0.5f)
        assertEquals("main decision + one feedback refine + finish; no auto 已关闭", 3, provider.decideCalls.get())
        assertEquals(1, provider.systemPrompts.count { it.contains("精确定位器") })
        assertTrue("retry step must note feedback retry: $steps",
            steps.any { it.postcheck.contains("首次点击画面未变化") })
        assertFalse("hit after retry must not keep miss suffix: $steps",
            steps.any { it.actionSummary.contains("画面未变化，可能未命中") })
    }

    @Test
    fun directVisionCanvasHitUsesSingleVisionCallWithoutRefine() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 100.0)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭弹窗", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        val summary = (outcome as AgentOutcome.Success).summary
        assertTrue("hit summary: $summary", summary.startsWith("已执行："))
        assertFalse("hit must not report possible miss: $summary", summary.contains("可能未命中"))
        assertEquals(1, service.taps.size)
        assertEquals(800f, service.taps.single().first, 0.5f)
        assertEquals(100f, service.taps.single().second, 0.5f)
        assertEquals("single vision call on direct hit", 1, provider.decideCalls.get())
        assertTrue(provider.systemPrompts.none { it.contains("精确定位器") })
        val visionTurn = provider.decideTurns.single()
        assertTrue(visionTurn.instruction.contains("关闭按钮"))
        assertTrue(visionTurn.instruction.contains("10×10 坐标网格"))
        assertNotNull(visionTurn.screenshotBase64)
        assertEquals("grid image width must equal content width", 200, visionTurn.screenshotWidth)
        assertEquals("grid image height must equal content height", 200, visionTurn.screenshotHeight)
        assertTrue("canvas hit must not request 1536: ${service.captureMaxSides}",
            service.captureMaxSides.none { it == 1536 })
        assertTrue("initial capture must request 1280: ${service.captureMaxSides}",
            service.captureMaxSides.contains(1280))
    }

    @Test
    fun directVisionRegionCropGridUsesContentSizeAndMapsBack() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(500.0, 500.0)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭弹窗右上角的叉", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        val cropTurn = provider.decideTurns.single()
        // 200x200 canvas, top-right region x=55%..100%, y=0..45% -> 90x90 crop scaled 4x -> 360x360.
        assertEquals("region grid width equals crop content width", 360, cropTurn.screenshotWidth)
        assertEquals("region grid height equals crop content height", 360, cropTurn.screenshotHeight)
        assertTrue(cropTurn.snapshotPrompt.contains("本裁剪图实际尺寸：360x360"))
        assertTrue(cropTurn.snapshotPrompt.contains("整张裁剪图即本裁剪图"))
        assertFalse(cropTurn.snapshotPrompt.contains("刻度带"))
        assertFalse(cropTurn.snapshotPrompt.contains("整张图片不是全屏图像"))
        assertEquals(1, service.taps.size)
        // Crop local (500,500) of region left=110, top=0, crop 90x90 maps to full normalized (775,225).
        assertEquals(775f, service.taps.single().first, 0.5f)
        assertEquals(225f, service.taps.single().second, 0.5f)
        assertEquals(1, provider.decideCalls.get())
    }

    @Test
    fun directVisionCanvasNotFoundSkipsDetailRecapture() = runBlocking {
        val provider = ScriptedQueueModel(listOf(finish("找不到关闭按钮")))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭弹窗", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Failed)
        assertEquals("vision_not_found", (outcome as AgentOutcome.Failed).code)
        assertEquals(1, provider.decideCalls.get())
        assertTrue("not found must not tap: ${service.taps}", service.taps.isEmpty())
        assertTrue("canvas grid lookup must skip 1536 re-capture: ${service.captureMaxSides}",
            service.captureMaxSides.none { it == 1536 })
    }

    @Test
    fun directVisionSemanticNotFoundKeepsDetailRecapture() = runBlocking {
        val provider = ScriptedQueueModel(
            listOf(finish("找不到关闭按钮"), finish("仍然找不到关闭按钮")),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(
            screenshotBase64 = screenshotBase64(),
            pageText = "设置页面",
            elements = listOf(
                ScreenElement(
                    id = 1,
                    text = "设置",
                    description = "",
                    hint = "",
                    viewId = "",
                    className = "android.widget.TextView",
                    bounds = Rect(0, 0, 200, 100),
                    clickable = false,
                    longClickable = false,
                    scrollable = false,
                    editable = false,
                    checkable = false,
                    checked = false,
                    enabled = true,
                    packageName = "com.example.game",
                ),
            ),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭弹窗", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Failed)
        assertEquals(2, provider.decideCalls.get())
        assertTrue("semantic direct lookup keeps the 1536 detail retry: ${service.captureMaxSides}",
            service.captureMaxSides.contains(1536))
        assertTrue("not found must not tap: ${service.taps}", service.taps.isEmpty())
    }

    @Test
    fun semanticMainLoopScreenshotPathHasNoGridOverlay() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 100.0), finish("已完成")))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val semantic = snapshot().copy(
            screenshotBase64 = screenshotBase64(),
            pageText = "设置页面",
            elements = listOf(
                ScreenElement(
                    id = 1,
                    text = "按钮",
                    description = "",
                    hint = "",
                    viewId = "",
                    className = "android.widget.Button",
                    bounds = Rect(700, 50, 900, 150),
                    clickable = true,
                    longClickable = false,
                    scrollable = false,
                    editable = false,
                    checkable = false,
                    checked = false,
                    enabled = true,
                    packageName = "com.example.game",
                ),
            ),
        )
        service.current = semantic
        val engine = buildEngine(provider, service)

        val outcome = engine.run("点击屏幕上的图案", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(1, service.taps.size)
        assertEquals(800f, service.taps.single().first, 0.5f)
        assertEquals(100f, service.taps.single().second, 0.5f)
        assertEquals(2, provider.decideCalls.get())
        val turn = provider.decideTurns.first()
        assertEquals("semantic 768 path screenshot must stay raw", semantic.screenshotBase64, turn.screenshotBase64)
        assertFalse(turn.snapshotPrompt.contains("10×10 坐标网格"))
    }

    @Test
    fun nonVisualCanvasTargetDoesNotRetryFeedbackRefine() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 100.0), finish("已完成")))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2") // unchanged canvas
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("点击屏幕上的图案", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("arbitrary canvas coordinate tap must dispatch once", 1, service.taps.size)
        assertTrue(
            "non-visual target must not call the refine model: ${provider.systemPrompts}",
            provider.systemPrompts.none { it.contains("精确定位器") },
        )
        assertEquals(2, provider.decideCalls.get())
        assertTrue("miss note without retry should still be reported: $steps",
            steps.any { it.postcheck.contains("画面未变化，可能未命中") })
    }

    @Test
    fun delayedCanvasChangeInConfirmationFrameCountsAsHitWithoutRetry() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 100.0), finish("已完成")))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        val closed = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        service.current = before
        // capture #1 observation, #2 post-tap readback (still old frame), #3 confirmation frame (closed).
        service.captureQueue += before
        service.captureQueue += before
        service.captureQueue += closed
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("点击屏幕上的图标", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("delayed change must never retry the tap", 1, service.taps.size)
        assertTrue(
            "delayed change must not call refine: ${provider.systemPrompts}",
            provider.systemPrompts.none { it.contains("精确定位器") },
        )
        assertFalse("delayed hit must not carry miss suffix: $steps",
            steps.any { it.actionSummary.contains("画面未变化，可能未命中") })
    }

    @Test
    fun retryAbortsWhenScreenChangesBeforeSecondTap() = runBlocking {
        val provider = ScriptedQueueModel(
            listOf(
                tapDecision(800.0, 100.0),
                tapDecision(500.0, 500.0),
                finish("已完成"),
            ),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        val changedPage = before.copy(
            id = "s3",
            windowIdentity = "id=2|title=Other|class=OtherActivity",
            screenshotBase64 = canvasFrameBase64(withPopup = false),
        )
        service.current = before
        service.captureQueue += before // observation
        service.captureQueue += before // post-tap readback
        service.captureQueue += before // confirmation after first tap (unchanged)
        service.captureQueue += changedPage // confirmation immediately before retry
        val engine = buildEngine(provider, service)

        val outcome = engine.run("点击屏幕上的图标", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("retry must be aborted after the screen changed", 1, service.taps.size)
        assertEquals(1, provider.systemPrompts.count { it.contains("精确定位器") })
    }

    @Test
    fun feedbackRetryStopsWhenCancelledDuringRefine() = runBlocking {
        var cancelled = false
        val provider = ScriptedQueueModel(
            listOf(tapDecision(800.0, 100.0), tapDecision(500.0, 500.0)),
            onDecide = { prompt -> if (prompt.contains("精确定位器")) cancelled = true },
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2")
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("点击屏幕上的图标", callbacks(isCancelled = { cancelled }, onStep = { steps += it }))

        assertTrue("expected cancelled outcome, got $outcome", outcome is AgentOutcome.Cancelled)
        assertEquals("cancelled_by_user", (outcome as AgentOutcome.Cancelled).reason)
        assertEquals("cancelled feedback refine must not dispatch the retry", 1, service.taps.size)
        assertFalse(
            "cancelled retry must not claim the refined retry happened: $steps",
            steps.any { it.postcheck.contains("已按反馈精修重试") },
        )
    }

    @Test
    fun feedbackRetryStopsWhenBudgetExpiresDuringRefine() = runBlocking {
        var clock = 0L
        val provider = ScriptedQueueModel(
            listOf(tapDecision(800.0, 100.0), tapDecision(500.0, 500.0)),
            onDecide = { prompt -> if (prompt.contains("精确定位器")) clock += 60_000L },
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2")
        val engine = buildEngine(provider, service, elapsedClock = { clock })
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("点击屏幕上的图标", callbacks(onStep = { steps += it }), maxDurationMs = 5_000L)

        assertTrue("budget exhaustion must not succeed: $outcome", outcome is AgentOutcome.Failed)
        assertEquals("budget exhaustion must not dispatch the retry", 1, service.taps.size)
        assertFalse(
            "budget-skipped retry must not claim the refined retry happened: $steps",
            steps.any { it.postcheck.contains("已按反馈精修重试") },
        )
        val tapSteps = steps.filter { it.actionSummary.contains("点击坐标") }
        assertEquals("one final tap step record", 1, tapSteps.size)
        assertTrue(
            "budget-skipped retry step must report the miss: $steps",
            tapSteps.single().actionSummary.contains("画面未变化，可能未命中"),
        )
        assertTrue(
            "budget-skipped retry step must record the budget skip: $steps",
            tapSteps.single().postcheck.contains("预算不足未重试"),
        )
    }

    @Test
    fun directVisionSemanticTapWithoutChangeFailsWithMiss() = runBlocking {
        ShadowLog.clear()
        val provider = ScriptedQueueModel(
            listOf(tapDecision(800.0, 100.0), tapDecision(500.0, 500.0)),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(
            screenshotBase64 = screenshotBase64(),
            pageText = "设置页面",
            elements = listOf(
                ScreenElement(
                    id = 1,
                    text = "设置",
                    description = "",
                    hint = "",
                    viewId = "",
                    className = "android.widget.TextView",
                    bounds = Rect(0, 0, 200, 100),
                    clickable = false,
                    longClickable = false,
                    scrollable = false,
                    editable = false,
                    checkable = false,
                    checked = false,
                    enabled = true,
                    packageName = "com.example.game",
                ),
            ),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭弹窗", callbacks())

        assertTrue("semantic direct tap without change must fail, got $outcome", outcome is AgentOutcome.Failed)
        assertEquals("vision_tap_no_change", (outcome as AgentOutcome.Failed).code)
        assertTrue("miss message missing: ${outcome.message}", outcome.message.contains("未变化"))
        assertEquals(1, service.taps.size)
        val directLog = ShadowLog.getLogs()
            .map { it.msg }
            .lastOrNull { it.startsWith("perf_step source=direct") }
        assertNotNull("direct perf line missing", directLog)
        assertTrue(
            "direct semantic pre-dispatch refine must be counted: $directLog",
            directLog!!.contains("model_calls=2"),
        )
    }

    @Test
    fun directVisionOverlayOverlapCollapsesAndRetriesOnce() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(500.0, 125.0), tapDecision(200.0, 800.0)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        var collapsed: Boolean? = null
        val overlay = object : OverlayEdgeControl {
            override suspend fun setEdgeCollapsed(collapse: Boolean): Boolean {
                collapsed = collapse
                return true
            }

            override fun overlayBoundsOnScreen(): OverlayRect? =
                if (collapsed == true) null else OverlayRect(300, 50, 700, 200)
        }
        val engine = buildEngine(provider, service, overlay)

        val outcome = engine.run("关闭弹窗", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(true, collapsed)
        assertEquals(1, service.taps.size)
        assertEquals(200f, service.taps.single().first, 0.5f)
        assertEquals(800f, service.taps.single().second, 0.5f)
        assertEquals("collapse then one re-locate", 2, provider.decideCalls.get())
    }

    @Test
    fun directVisionOverlayCollapsePendingReturnsNeedsUserWithoutTap() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(500.0, 125.0)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        val overlay = object : OverlayEdgeControl {
            override suspend fun setEdgeCollapsed(collapse: Boolean): Boolean = false
            override fun overlayBoundsOnScreen(): OverlayRect = OverlayRect(300, 50, 700, 200)
        }
        val engine = buildEngine(provider, service, overlay)

        val outcome = engine.run("关闭弹窗", callbacks())

        assertTrue("expected confirmation-pending needs_user, got $outcome", outcome is AgentOutcome.NeedsUser)
        assertTrue("collapsed overlay pending must not tap: ${service.taps}", service.taps.isEmpty())
        assertEquals(1, provider.decideCalls.get())
    }

    @Test
    fun directVisionOverlayStillBlockedAfterCollapseFailsClearly() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(500.0, 125.0), tapDecision(500.0, 125.0)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        val overlay = object : OverlayEdgeControl {
            override suspend fun setEdgeCollapsed(collapse: Boolean): Boolean = true
            override fun overlayBoundsOnScreen(): OverlayRect = OverlayRect(300, 50, 700, 200)
        }
        val engine = buildEngine(provider, service, overlay)

        val outcome = engine.run("关闭弹窗", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Failed)
        assertEquals("overlay_overlap_rejected", (outcome as AgentOutcome.Failed).code)
        assertTrue("re-located point still blocked must not tap: ${service.taps}", service.taps.isEmpty())
        assertEquals(2, provider.decideCalls.get())
    }

    @Test
    fun directVisionCanvasGridFallbackKeepsDetailRecapture() = runBlocking {
        val provider = ScriptedQueueModel(
            listOf(finish("找不到关闭按钮"), finish("仍然找不到关闭按钮")),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(
            // Missing screenshot: grid overlay is not applied (applied=false) and keeps detail retry.
            screenshotBase64 = null,
            screenshotWidth = 0,
            screenshotHeight = 0,
            pageText = "",
            elements = emptyList(),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭弹窗", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Failed)
        assertEquals("vision_not_found", (outcome as AgentOutcome.Failed).code)
        assertEquals(2, provider.decideCalls.get())
        assertTrue(
            "grid fallback must keep the 1536 detail retry: ${service.captureMaxSides}",
            service.captureMaxSides.contains(1536),
        )
        assertTrue("not found must not tap", service.taps.isEmpty())
    }

    @Test
    fun semanticPreDispatchRefineIsCountedInPerfLog() = runBlocking {
        ShadowLog.clear()
        val provider = ScriptedModel(refineDecision = finish("找不到目标"))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = snapshot().copy(
            screenshotBase64 = screenshotBase64(),
            pageText = "设置列表",
            elements = listOf(
                ScreenElement(
                    id = 1,
                    text = "设置",
                    description = "",
                    hint = "",
                    viewId = "",
                    className = "android.widget.TextView",
                    bounds = Rect(0, 0, 200, 100),
                    clickable = false,
                    longClickable = false,
                    scrollable = false,
                    editable = false,
                    checkable = false,
                    checked = false,
                    enabled = true,
                    packageName = "com.example.game",
                ),
            ),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("点击屏幕上的图案", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(3, provider.decideCalls.get())
        val tapLine = ShadowLog.getLogs()
            .map { it.msg }
            .lastOrNull { it.startsWith("perf_step=") && it.contains("tool=tap") }
        assertNotNull("tap perf line missing", tapLine)
        assertTrue("pre-dispatch refine call missing in perf line: $tapLine", tapLine!!.contains("refine_calls=1"))
        assertTrue("pre-dispatch refine model call missing in perf line: $tapLine", tapLine.contains("model_calls=2"))
    }

    @Test
    fun unsettledTapRefineLogDoesNotLeakScreenTextAndCountsModelCalls() = runBlocking {
        ShadowLog.clear()
        val ocrText = "绝密屏幕内容abc"
        val ocrElement = ScreenElement(
            id = 7,
            text = ocrText,
            description = "",
            hint = "",
            viewId = "",
            className = "android.widget.TextView",
            bounds = Rect(100, 100, 400, 300),
            clickable = false,
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = "com.example.game",
            source = "ocr",
        )
        val unstable = snapshot().copy(
            id = "s1",
            unsettled = true,
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = listOf(ocrElement),
        )
        val probe = unstable.copy(
            id = "probe",
            elements = listOf(
                ocrElement,
                ScreenElement(
                    id = 8,
                    text = "",
                    description = "",
                    hint = "",
                    viewId = "",
                    className = "android.view.View",
                    bounds = Rect(0, 0, 10, 10),
                    clickable = false,
                    longClickable = false,
                    scrollable = false,
                    editable = false,
                    checkable = false,
                    checked = false,
                    enabled = true,
                    packageName = "com.example.game",
                ),
            ),
        )
        val fresh = unstable.copy(id = "s-fresh", unsettled = false)
        val closed = unstable.copy(
            id = "s-closed",
            unsettled = false,
            screenshotBase64 = canvasFrameBase64(withPopup = false),
            elements = emptyList(),
        )
        val provider = ScriptedQueueModel(
            listOf(tapElementDecision(7), tapDecision(500.0, 500.0), finish("已完成")),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = unstable
        service.captureQueue += unstable
        service.captureQueue += probe
        service.captureQueue += fresh
        service.afterTap = closed
        val engine = buildEngine(provider, service)

        val outcome = engine.run("点击屏幕上的文字", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        val messages = ShadowLog.getLogs().map { it.msg }
        val unsettledLine = messages.firstOrNull { it.startsWith("unsettled_tap refined") }
        assertNotNull("unsettled_tap refined log missing: $messages", unsettledLine)
        assertTrue("unsettled log must use privacy-safe length: $unsettledLine",
            unsettledLine!!.contains("target_len=${ocrText.length} matched=true"))
        assertFalse("unsettled log must not contain screen OCR text: $unsettledLine",
            unsettledLine.contains(ocrText))
        assertFalse("no log may contain the screen OCR text", messages.any { it.contains(ocrText) })
        val tapLine = messages.lastOrNull { it.startsWith("perf_step=") && it.contains("tool=tap") }
        assertNotNull("tap perf line missing", tapLine)
        assertTrue("unsettled pre-refine must count refine call: $tapLine", tapLine!!.contains("refine_calls=1"))
        assertTrue("unsettled pre-refine must count model calls: $tapLine", tapLine.contains("model_calls=2"))
    }

    @Test
    fun clickStyleCloseInstructionTapsCloseElementOnSemanticPage() = runBlocking {
        val provider = ScriptedQueueModel(emptyList())
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val closeElement = ScreenElement(
            id = 1,
            text = "×",
            description = "关闭",
            hint = "",
            viewId = "",
            className = "android.widget.ImageButton",
            bounds = Rect(900, 50, 1000, 150),
            clickable = true,
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = "com.example.game",
        )
        val before = snapshot().copy(
            screenshotBase64 = null,
            screenshotWidth = 0,
            screenshotHeight = 0,
            pageText = "弹窗 ×",
            elements = listOf(closeElement),
        )
        service.current = before
        service.afterTap = before.copy(
            id = "s2",
            pageText = "已关闭",
            fingerprint = "fp-closed",
            contentVersion = 2L,
            elements = emptyList(),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("点击弹窗右上角的叉", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals(listOf("×"), service.elementTaps)
        assertEquals("local close element tap must not call the model", 0, provider.decideCalls.get())
    }

    @Test
    fun singleCloseSemanticCoordinateTapCompletesWhenOriginalCloseTargetDisappears() = runBlocking {
        // Tap lands inside the close element bounds (100..200 px on a 1000x1000 screen).
        val provider = ScriptedQueueModel(listOf(tapDecision(150.0, 150.0)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val closeElement = ScreenElement(
            id = 1,
            text = "关闭",
            description = "",
            hint = "",
            viewId = "",
            className = "android.widget.ImageButton",
            bounds = Rect(100, 100, 200, 200),
            clickable = true,
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = "com.example.game",
        )
        val content = ScreenElement(
            id = 2,
            text = "弹窗内容",
            description = "",
            hint = "",
            viewId = "",
            className = "android.widget.TextView",
            bounds = Rect(100, 300, 900, 400),
            clickable = false,
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = "com.example.game",
        )
        val before = snapshot().copy(
            screenshotBase64 = null,
            screenshotWidth = 0,
            screenshotHeight = 0,
            pageText = "关闭 弹窗内容",
            elements = listOf(closeElement, content),
        )
        service.current = before
        service.afterTap = before.copy(
            id = "s2",
            pageText = "弹窗内容",
            fingerprint = "fp-popup-gone",
            contentVersion = 2L,
            elements = listOf(content.copy(id = 3)),
        )
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("已关闭", (outcome as AgentOutcome.Success).summary)
        assertEquals(1, provider.decideCalls.get())
    }

    @Test
    fun animatedCanvasMainLoopDoesNotRetryOrClaimSuccess() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 100.0), finish("已完成")))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        val closed = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        service.current = before
        service.afterTap = closed
        // observation before, readback after first tap, confirmation frame keeps changing.
        service.captureQueue += before
        service.captureQueue += closed
        service.captureQueue += before
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("点击屏幕上的图标", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("animated canvas must not auto-retry", 1, service.taps.size)
        assertTrue(
            "animated canvas must not call the refine model: ${provider.systemPrompts}",
            provider.systemPrompts.none { it.contains("精确定位器") },
        )
        assertTrue(
            "animated canvas must report uncertainty: $steps",
            steps.any { it.postcheck.contains("画面持续变化，无法确认点击是否生效") },
        )
    }

    @Test
    fun animatedCanvasDirectVisionReportsAmbiguousInsteadOfSuccess() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 100.0)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        val closed = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        service.current = before
        service.afterTap = closed
        service.captureQueue += before
        service.captureQueue += closed
        service.captureQueue += before
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭弹窗", callbacks())

        assertTrue("animated canvas must not report success, got $outcome", outcome is AgentOutcome.Failed)
        assertEquals("canvas_change_ambiguous", (outcome as AgentOutcome.Failed).code)
        assertEquals(1, service.taps.size)
        assertEquals("no retry/no extra vision call on animation", 1, provider.decideCalls.get())
    }

    @Test
    fun singleCloseAdTapWithCloseElementPresentDoesNotClaimClosed() = runBlocking {
        val close = screenEl(1, "×", Rect(700, 50, 800, 150), clickable = true, className = "android.widget.ImageButton")
        val ad = screenEl(2, "广告", Rect(300, 50, 400, 150), clickable = true, className = "android.widget.Button")
        val landing = screenEl(3, "落地页", Rect(100, 300, 900, 500))
        val before = snapshot().copy(
            screenshotBase64 = null,
            screenshotWidth = 0,
            screenshotHeight = 0,
            pageText = "弹窗 广告",
            elements = listOf(close, ad),
        )
        val after = before.copy(
            id = "s2",
            pageText = "落地页",
            fingerprint = "fp-landing",
            contentVersion = 2L,
            elements = listOf(landing),
        )
        // (a) elementId tap on the ad: the old close icon disappears, but the tap did not hit it.
        run {
            val provider = ScriptedQueueModel(listOf(tapElementDecision(2)))
            val service = Robolectric.buildService(RecordingService::class.java).create().get()
            service.current = before
            service.afterTap = after
            val engine = buildEngine(provider, service)
            val outcome = engine.run("关闭", callbacks())
            assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
            assertFalse(
                "ad element tap must not claim 已关闭: $outcome",
                (outcome as AgentOutcome.Success).summary == "已关闭",
            )
            assertFalse("ad tap must not complete verified close", outcome.verified && outcome.summary == "已关闭")
            assertEquals(1, service.elementTaps.size)
        }
        // (b) coordinate tap inside the ad bounds: same guard.
        run {
            val provider = ScriptedQueueModel(listOf(tapDecision(350.0, 100.0)))
            val service = Robolectric.buildService(RecordingService::class.java).create().get()
            service.current = before
            service.afterTap = after
            val engine = buildEngine(provider, service)
            val outcome = engine.run("关闭", callbacks())
            assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
            assertFalse(
                "ad coordinate tap must not claim 已关闭: $outcome",
                (outcome as AgentOutcome.Success).summary == "已关闭",
            )
            assertEquals(1, service.taps.size)
        }
        // (c) real close tap but the page jumped to another app/window: not verified.
        run {
            val provider = ScriptedQueueModel(listOf(tapElementDecision(1)))
            val service = Robolectric.buildService(RecordingService::class.java).create().get()
            service.current = before
            service.afterTap = after.copy(
                packageName = "com.example.ad",
                windowPackages = listOf("com.example.ad"),
                windowIdentity = "id=2|title=Ad|class=AdActivity",
                elements = emptyList(),
                pageText = "广告落地页",
            )
            val engine = buildEngine(provider, service)
            val outcome = engine.run("关闭", callbacks())
            assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
            assertFalse(
                "cross-page jump must not claim 已关闭: $outcome",
                (outcome as AgentOutcome.Success).summary == "已关闭",
            )
            assertEquals(listOf("×"), service.elementTaps)
        }
    }

    @Test
    fun singleCloseSparseHudCanvasCompletesOnVisualChangeWithUnchangedTree() = runBlocking {
        val container = screenEl(1, "", Rect(0, 0, 1000, 1000), className = "android.widget.FrameLayout")
        val hud = screenEl(2, "金币:100", Rect(20, 20, 220, 70))
        val close = screenEl(3, "×", Rect(700, 50, 900, 150), className = "android.widget.ImageView")
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "金币:100 ×",
            elements = listOf(container, hud, close),
            fingerprint = "fp-hud",
            contentVersion = 1L,
        )
        val after = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        val provider = ScriptedQueueModel(listOf(tapElementDecision(3)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        service.current = before
        service.afterTap = after
        val engine = buildEngine(provider, service)

        val outcome = engine.run("关闭", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("已关闭", (outcome as AgentOutcome.Success).summary)
        assertTrue("sparse HUD canvas close must be verified=true", outcome.verified)
        assertEquals(listOf("×"), service.elementTaps)
        assertEquals("host completion must stop after one verified close", 1, provider.decideCalls.get())
    }

    @Test
    fun multiStepOrdinaryCoordinateTapDoesNotRetryFromWholeInstruction() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 100.0), finish("完成")))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2") // unchanged canvas
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("打开设置然后点击屏幕上的第2个图标", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("ordinary coordinate tap in a multi-step task must not retry", 1, service.taps.size)
        assertTrue(
            "multi-step instruction must not qualify retry: ${provider.systemPrompts}",
            provider.systemPrompts.none { it.contains("精确定位器") },
        )
        assertTrue(
            "miss note must be recorded: $steps",
            steps.any { it.postcheck.contains("画面未变化，可能未命中") },
        )
    }

    @Test
    fun multiStepCloseCoordinateTapWithResolvedCloseHintStillRetries() = runBlocking {
        val provider = ScriptedQueueModel(
            listOf(tapDecision(800.0, 100.0), tapDecision(500.0, 500.0), finish("完成")),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val container = screenEl(1, "", Rect(0, 0, 1000, 1000), className = "android.widget.FrameLayout")
        val close = screenEl(2, "关闭", Rect(700, 50, 900, 150), className = "android.widget.ImageView")
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "关闭",
            elements = listOf(container, close),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2")
        val engine = buildEngine(provider, service)

        val outcome = engine.run("打开设置然后点击屏幕上的图标", callbacks())

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("close step target with resolved label hint may retry once", 2, service.taps.size)
        assertEquals(1, provider.systemPrompts.count { it.contains("精确定位器") })
    }

    @Test
    fun mainLoopCanvasGridPromptAndTurnUseContentImageSize() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 100.0), finish("完成")))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        val engine = buildEngine(provider, service)

        engine.run("点击屏幕上的图案", callbacks())

        val spec = CanvasGridPolicy.spec(200, 200)
        assertEquals(200, spec.width)
        assertEquals(200, spec.height)
        assertEquals(0, spec.contentLeft)
        assertEquals(0, spec.contentTop)
        val turn = provider.decideTurns.first()
        assertEquals("grid image width must equal screenshot content width", 200, turn.screenshotWidth)
        assertEquals("grid image height must equal screenshot content height", 200, turn.screenshotHeight)
        assertEquals(spec.width, turn.screenshotWidth)
        assertEquals(spec.height, turn.screenshotHeight)
        assertTrue(turn.snapshotPrompt.contains("当前图片实际尺寸：200x200"))
        assertTrue(turn.snapshotPrompt.contains("无额外边距"))
        assertTrue(turn.snapshotPrompt.contains("整张图片对应全屏"))
        assertFalse(turn.snapshotPrompt.contains("刻度带"))
        assertFalse(turn.snapshotPrompt.contains("整张图片不是全屏图像"))
        assertFalse(turn.snapshotPrompt.contains("整张截图对应全屏"))
    }

    @Test
    fun directVisionResolverPromptUsesContentImageSize() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 100.0)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        val engine = buildEngine(provider, service)

        engine.run("关闭弹窗", callbacks())

        val spec = CanvasGridPolicy.spec(200, 200)
        assertEquals(200, spec.width)
        assertEquals(200, spec.height)
        val turn = provider.decideTurns.single()
        assertEquals("resolver image width must equal screenshot content width", 200, turn.screenshotWidth)
        assertEquals("resolver image height must equal screenshot content height", 200, turn.screenshotHeight)
        assertEquals(spec.width, turn.screenshotWidth)
        assertEquals(spec.height, turn.screenshotHeight)
        assertTrue(turn.instruction.contains("当前图片实际尺寸：200x200"))
        assertTrue(turn.instruction.contains("无额外边距"))
        assertTrue(turn.instruction.contains("0-1000 坐标网格"))
        assertFalse(turn.instruction.contains("刻度带"))
        assertFalse(turn.instruction.contains("整张图片不是全屏图像"))
        assertFalse(turn.instruction.contains("整张截图对应全屏"))
    }

    @Test
    fun localCompactChangeStillTakesConfirmationFrameAndReportsAnimation() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(800.0, 250.0), finish("完成")))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasLocalizedFrameBase64(140, 40, 20, 235),
            pageText = "",
            elements = emptyList(),
        )
        val after = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        val later = after.copy(id = "s3", screenshotBase64 = canvasLocalizedFrameBase64(150, 45, 20, 160))
        service.current = before
        service.afterTap = after
        service.captureQueue += before
        service.captureQueue += after
        service.captureQueue += later
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("点击屏幕上的图标", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("continuing local animation must not retry", 1, service.taps.size)
        assertTrue(
            "local_compact animation must be reported uncertain: $steps",
            steps.any { it.actionSummary.contains("画面持续变化，无法确认点击是否生效") },
        )
        assertTrue(
            "local_compact animation postcheck missing: $steps",
            steps.any { it.postcheck.contains("画面持续变化，无法确认点击是否生效") },
        )
        assertTrue(
            "no refine on animation: ${provider.systemPrompts}",
            provider.systemPrompts.none { it.contains("精确定位器") },
        )
    }

    @Test
    fun mainLoopRetryConfirmationCaptureErrorEmitsMissStep() = runBlocking {
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val provider = ScriptedQueueModel(
            listOf(tapDecision(800.0, 100.0), tapDecision(500.0, 500.0), finish("完成")),
            onDecide = { prompt -> if (prompt.contains("精确定位器")) service.failNextCapture = true },
        )
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2")
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        engine.run("点击屏幕上的图标", callbacks { steps += it })

        assertEquals(1, service.taps.size)
        val tapSteps = steps.filter { it.actionSummary.contains("点击坐标") }
        assertEquals("only the final miss step for the tap is emitted: $steps", 1, tapSteps.size)
        assertTrue(tapSteps.single().actionSummary.contains("画面未变化，可能未命中"))
        assertTrue(tapSteps.single().postcheck.contains("重试前确认失败(capture_error)"))
    }

    @Test
    fun mainLoopRetryConfirmationAnimatedEmitsUncertainStep() = runBlocking {
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        val noisyFresh = before.copy(
            id = "s3",
            windowIdentity = "id=2|title=Other|class=OtherActivity",
            screenshotBase64 = noisyCanvasFrameBase64(),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val provider = ScriptedQueueModel(
            listOf(tapDecision(800.0, 100.0), tapDecision(500.0, 500.0), finish("完成")),
            onDecide = { prompt -> if (prompt.contains("精确定位器")) service.captureQueue += noisyFresh },
        )
        service.current = before
        service.afterTap = before.copy(id = "s2")
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        engine.run("点击屏幕上的图标", callbacks { steps += it })

        assertEquals(1, service.taps.size)
        val tapSteps = steps.filter { it.actionSummary.contains("点击坐标") }
        assertEquals("only the final uncertain step for the tap is emitted: $steps", 1, tapSteps.size)
        assertTrue(tapSteps.single().actionSummary.contains("画面持续变化，无法确认点击是否生效"))
        assertTrue(tapSteps.single().postcheck.contains("重试前确认界面持续变化"))
    }

    @Test
    fun directVisionRetryConfirmationCaptureErrorEmitsMissStep() = runBlocking {
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val provider = ScriptedQueueModel(
            listOf(tapDecision(800.0, 100.0), tapDecision(500.0, 500.0)),
            onDecide = { prompt -> if (prompt.contains("精确定位器")) service.failNextCapture = true },
        )
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2")
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("关闭弹窗", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Failed)
        assertEquals("vision_tap_no_change", (outcome as AgentOutcome.Failed).code)
        assertEquals(1, service.taps.size)
        val tapSteps = steps.filter { it.actionSummary.contains("点击坐标") }
        assertEquals(1, tapSteps.size)
        assertTrue(tapSteps.single().actionSummary.contains("画面未变化，可能未命中"))
        assertTrue(tapSteps.single().postcheck.contains("重试前确认失败(capture_error)"))
    }

    @Test
    fun directVisionRetryConfirmationAnimatedEmitsUncertainStep() = runBlocking {
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        val noisyFresh = before.copy(
            id = "s3",
            windowIdentity = "id=2|title=Other|class=OtherActivity",
            screenshotBase64 = noisyCanvasFrameBase64(),
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val provider = ScriptedQueueModel(
            listOf(tapDecision(800.0, 100.0), tapDecision(500.0, 500.0)),
            onDecide = { prompt -> if (prompt.contains("精确定位器")) service.captureQueue += noisyFresh },
        )
        service.current = before
        service.afterTap = before.copy(id = "s2")
        val engine = buildEngine(provider, service)
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("关闭弹窗", callbacks { steps += it })

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Failed)
        assertEquals("canvas_change_ambiguous", (outcome as AgentOutcome.Failed).code)
        assertEquals(1, service.taps.size)
        val tapSteps = steps.filter { it.actionSummary.contains("点击坐标") }
        assertEquals(1, tapSteps.size)
        assertTrue(tapSteps.single().actionSummary.contains("画面持续变化，无法确认点击是否生效"))
        assertTrue(tapSteps.single().postcheck.contains("画面持续变化，无法确认点击是否生效"))
    }

    @Test
    fun directVisionBudgetSkippedRetryRecordsMissAndBudgetNote() = runBlocking {
        var clock = 0L
        val provider = ScriptedQueueModel(
            listOf(tapDecision(800.0, 100.0), tapDecision(500.0, 500.0)),
            onDecide = { prompt -> if (prompt.contains("精确定位器")) clock += 4_600L },
        )
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2")
        val engine = buildEngine(provider, service, elapsedClock = { clock })
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("关闭弹窗", callbacks { steps += it }, maxDurationMs = 5_000L)

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertFalse("budget-skipped retry is not verified: $outcome", (outcome as AgentOutcome.Success).verified)
        assertTrue("summary must state miss: ${outcome.summary}", outcome.summary.contains("画面未变化，可能未命中"))
        assertEquals(1, service.taps.size)
        val tapSteps = steps.filter { it.actionSummary.contains("点击坐标") }
        assertEquals(1, tapSteps.size)
        assertTrue(tapSteps.single().actionSummary.contains("画面未变化，可能未命中"))
        assertTrue(tapSteps.single().postcheck.contains("预算不足未重试"))
    }

    @Test
    fun directVisionOverlayCollapseRecordsStepAndConsumesBudget() = runBlocking {
        val provider = ScriptedQueueModel(listOf(tapDecision(500.0, 125.0), tapDecision(200.0, 800.0)))
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        service.afterTap = before.copy(id = "s2", screenshotBase64 = canvasFrameBase64(withPopup = false))
        var collapsed: Boolean? = null
        val overlay = object : OverlayEdgeControl {
            override suspend fun setEdgeCollapsed(collapse: Boolean): Boolean {
                collapsed = collapse
                return true
            }

            override fun overlayBoundsOnScreen(): OverlayRect? =
                if (collapsed == true) null else OverlayRect(300, 50, 700, 200)
        }
        val engine = buildEngine(provider, service, overlay, pause = {})
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()
        val audits = CopyOnWriteArrayList<Pair<String, String>>()

        val outcome = engine.run(
            "关闭弹窗",
            callbacks(
                onStep = { steps += it },
                onAudit = { action, _, decision, _, _ -> audits += action to decision },
            ),
        )

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Success)
        assertEquals("collapse + tap are both counted", 2, (outcome as AgentOutcome.Success).steps)
        assertEquals(true, collapsed)
        assertEquals(2, steps.size)
        assertEquals(1, steps[0].seq)
        assertEquals(OverlayControlPolicy.actionSummary(OverlayControlPolicy.ACTION_COLLAPSE), steps[0].actionSummary)
        assertEquals("success", steps[0].result)
        assertEquals(2, steps[1].seq)
        assertTrue("tap step after collapse: ${steps[1].actionSummary}", steps[1].actionSummary.contains("点击坐标"))
        assertTrue(
            "overlay collapse audit missing: $audits",
            audits.any { it.first == OverlayControlPolicy.TOOL_NAME && it.second == "executed" },
        )
        assertEquals(1, service.taps.size)
        assertEquals(200f, service.taps.single().first, 0.5f)
        assertEquals(800f, service.taps.single().second, 0.5f)
    }

    @Test
    fun directVisionOverlayCollapseLowRemainingBudgetWaitsBoundedSettleBeforeGivingUp() = runBlocking {
        var clock = 0L
        val waits = mutableListOf<Long>()
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val provider = ScriptedQueueModel(
            listOf(tapDecision(500.0, 125.0)),
            onDecide = { prompt -> if (prompt.contains("视觉定位器")) clock = 2_900L },
        )
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        var collapsed = false
        val overlay = object : OverlayEdgeControl {
            override suspend fun setEdgeCollapsed(collapse: Boolean): Boolean {
                collapsed = collapse
                return true
            }

            override fun overlayBoundsOnScreen(): OverlayRect? =
                if (collapsed) null else OverlayRect(300, 50, 700, 200)
        }
        val engine = buildEngine(
            provider,
            service,
            overlay,
            elapsedClock = { clock },
            pause = { ms ->
                waits += ms
                clock += ms
            },
        )
        val steps = CopyOnWriteArrayList<dev.droidcue.app.data.TaskStepData>()

        val outcome = engine.run("关闭弹窗", callbacks { steps += it }, maxDurationMs = 3_000L)

        assertTrue("low remaining budget must end in timeout, got $outcome", outcome is AgentOutcome.Failed)
        assertEquals("timeout", (outcome as AgentOutcome.Failed).code)
        assertEquals("must wait the bounded remaining settle time (not skip it)", listOf(100L), waits)
        assertEquals("collapse step recorded before timeout: $steps", 1, steps.size)
        assertTrue(service.taps.isEmpty())
        // One local-plan tree lookup capture + one direct-vision initial capture; no recapture
        // happened after the bounded settle wait consumed the remaining budget.
        assertEquals("no stale recapture after expired settle", 2, service.captureCalls.get())
    }

    @Test
    fun directVisionOverlayCollapseIsNotExecutedAfterBudgetExpires() = runBlocking {
        var clock = 0L
        val service = Robolectric.buildService(RecordingService::class.java).create().get()
        val provider = ScriptedQueueModel(
            listOf(tapDecision(500.0, 125.0)),
            onDecide = { prompt -> if (prompt.contains("视觉定位器")) clock = 2_000L },
        )
        val before = snapshot().copy(
            screenshotBase64 = canvasFrameBase64(withPopup = true),
            pageText = "",
            elements = emptyList(),
        )
        service.current = before
        var collapseCalls = 0
        val overlay = object : OverlayEdgeControl {
            override suspend fun setEdgeCollapsed(collapse: Boolean): Boolean {
                collapseCalls++
                return true
            }

            override fun overlayBoundsOnScreen(): OverlayRect = OverlayRect(300, 50, 700, 200)
        }
        val engine = buildEngine(provider, service, overlay, elapsedClock = { clock })

        val outcome = engine.run("关闭弹窗", callbacks(), maxDurationMs = 1_000L)

        assertTrue("outcome=$outcome", outcome is AgentOutcome.Failed)
        assertEquals("timeout", (outcome as AgentOutcome.Failed).code)
        assertEquals("expired budget must not collapse the overlay", 0, collapseCalls)
        assertTrue(service.taps.isEmpty())
    }
}

private fun tapDecision(x: Double, y: Double): ModelDecision = ModelDecision(
    null,
    listOf(
        ModelToolCall(
            id = "tap_${x}_${y}",
            name = "tap",
            arguments = buildJsonObject {
                put("snapshotId", "s1")
                put("x", x)
                put("y", y)
            },
        ),
    ),
)

private fun tapElementDecision(elementId: Int): ModelDecision = ModelDecision(
    null,
    listOf(
        ModelToolCall(
            id = "tap_e$elementId",
            name = "tap",
            arguments = buildJsonObject {
                put("snapshotId", "s1")
                put("elementId", elementId)
            },
        ),
    ),
)

private fun pressBackDecision(): ModelDecision = ModelDecision(
    null,
    listOf(
        ModelToolCall(
            id = "back",
            name = "press_key",
            arguments = buildJsonObject {
                put("snapshotId", "s1")
                put("key", "back")
            },
        ),
    ),
)

private class ScriptedQueueModel(
    private val decisions: List<ModelDecision>,
    private val onDecide: (String) -> Unit = {},
) : ModelProvider {
    val decideCalls = AtomicInteger(0)
    val decideTurns = CopyOnWriteArrayList<ModelTurn>()
    val systemPrompts = CopyOnWriteArrayList<String>()
    override val displayName: String = "scripted-queue"

    override suspend fun decide(
        systemPrompt: String,
        turn: ModelTurn,
        tools: List<ToolSpec>,
        maxOutputTokens: Int?,
        onDelta: ((String) -> Unit)?,
    ): ModelDecision {
        systemPrompts += systemPrompt
        decideTurns += turn
        onDecide(systemPrompt)
        val index = decideCalls.getAndIncrement()
        return decisions.getOrNull(index) ?: finish("已完成")
    }

    override suspend fun complete(
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?,
        maxOutputTokens: Int?,
        onDelta: ((String) -> Unit)?,
    ): String = """{"needs_vision":true,"reason":"需要观察屏幕"}"""
}

private class SparseScriptedModel(
    private val tapX: Double,
    private val tapY: Double,
) : ModelProvider {
    val decideCalls = AtomicInteger(0)
    val completeCalls = AtomicInteger(0)
    override val displayName: String = "scripted-dense"

    override suspend fun decide(
        systemPrompt: String,
        turn: ModelTurn,
        tools: List<ToolSpec>,
        maxOutputTokens: Int?,
        onDelta: ((String) -> Unit)?,
    ): ModelDecision {
        val index = decideCalls.getAndIncrement()
        if (systemPrompt.contains("精确定位器")) {
            return ModelDecision(
                null,
                listOf(
                    ModelToolCall(
                        id = "refine_tap",
                        name = "tap",
                        arguments = buildJsonObject {
                            put("x", 500)
                            put("y", 500)
                        },
                    ),
                ),
            )
        }
        return when (index) {
            0 -> ModelDecision(
                null,
                listOf(
                    ModelToolCall(
                        id = "tap",
                        name = "tap",
                        arguments = buildJsonObject {
                            put("snapshotId", "s1")
                            put("x", tapX)
                            put("y", tapY)
                        },
                    ),
                ),
            )
            else -> finish("完成")
        }
    }

    override suspend fun complete(
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?,
        maxOutputTokens: Int?,
        onDelta: ((String) -> Unit)?,
    ): String {
        completeCalls.incrementAndGet()
        return """{"needs_vision":true,"reason":"需要观察屏幕"}"""
    }
}

private fun finish(summary: String): ModelDecision = ModelDecision(
    null,
    listOf(
        ModelToolCall(
            id = "finish",
            name = "finish",
            arguments = buildJsonObject { put("summary", summary) },
        ),
    ),
)
