package dev.droidcue.app

import android.app.Application
import android.graphics.Rect
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureConsistencyPolicy
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementBounds
import dev.droidcue.app.accessibility.ElementResolveResult
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.PageContextEvidence
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.SnapshotStabilityPolicy
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.PlannedTargetResolver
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
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SafetyGate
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private fun testElement(
    id: Int,
    text: String,
    bounds: Rect? = Rect(10, 10, 90, 90),
    clickable: Boolean = true,
    editable: Boolean = false,
): ScreenElement = ScreenElement(
    id = id,
    text = text,
    description = "",
    hint = "",
    viewId = "id/el_$id",
    className = if (editable) "EditText" else "Button",
    bounds = bounds,
    clickable = clickable,
    longClickable = false,
    scrollable = false,
    editable = editable,
    checkable = false,
    checked = false,
    enabled = true,
    packageName = "com.android.settings",
)

private fun testSnapshot(
    id: String = "s1",
    pageText: String = "设置",
    elements: List<ScreenElement> = listOf(testElement(1, "设置")),
    busy: Boolean = false,
    sensitiveScanIncomplete: Boolean = false,
    fingerprint: String = "fp-$id",
    packageName: String = "com.android.settings",
): UiSnapshot = UiSnapshot(
    id = id,
    packageName = packageName,
    windowPackages = listOf(packageName),
    width = 1000,
    height = 1000,
    rotation = 0,
    timestamp = 1L,
    elements = elements,
    pageText = pageText,
    fingerprint = fingerprint,
    busy = busy,
    hasSensitiveField = false,
    sensitiveScanIncomplete = sensitiveScanIncomplete,
    secureProbed = true,
    windowIdentity = "id=1|title=Main|class=MainActivity",
    windowVersion = 1L,
    contentVersion = 1L,
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SnapshotStabilityRegressionTest {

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

    private class FakeService : DroidCueAccessibilityService() {
        @Volatile var script: List<CaptureResult> = emptyList()
        val captureCount = AtomicInteger(0)
        @Volatile var current: UiSnapshot = testSnapshot()
        @Volatile var onCapture: ((Int) -> Unit)? = null
        val actions = CopyOnWriteArrayList<String>()

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String = current.packageName

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult {
            val n = captureCount.incrementAndGet()
            onCapture?.invoke(n)
            val result = script.getOrElse(n - 1) { script.last() }
            if (result is CaptureResult.Ok) current = result.snapshot
            return result
        }

        override suspend fun observePageContextEvidence(
            expectedPackage: String,
            target: ElementTargetSpec?,
        ): PageContextEvidence? {
            val snap = current
            if (expectedPackage.isNotBlank() && snap.packageName != expectedPackage) return null
            return pageContextEvidence(snap.packageName, snap.elements, target, true)
        }

        override suspend fun performGlobalAction(
            key: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            actions += key
            return ActionResult.Success("已执行按键 $key", dispatched = true)
        }
    }

    private class ScriptedProvider(
        private val decisions: List<ModelDecision>,
    ) : ModelProvider {
        override val displayName: String = "scripted"
        private val decideIndex = AtomicInteger(0)
        val decideTurns = CopyOnWriteArrayList<ModelTurn>()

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
        ): String = error("text plan must not be used in these tests")
    }

    private fun callbacks(
        onProgress: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): AgentCallbacks = AgentCallbacks(
        isCancelled = isCancelled,
        awaitConfirmation = { _: ConfirmationRequest -> ConfirmationChoice.APPROVED },
        consumeExtraInstruction = { null },
        onStep = {},
        onProgress = onProgress,
        onAudit = { _, _, _, _, _ -> },
    )

    private fun finishDecision(summary: String = "完成", evidence: String? = null): ModelDecision =
        ModelDecision(
            null,
            listOf(
                ModelToolCall(
                    "finish_1",
                    "finish",
                    buildJsonObject {
                        put("summary", summary)
                        if (evidence != null) put("evidence", evidence)
                    },
                )
            ),
        )

    private fun pressBackDecision(snapshotId: String): ModelDecision =
        ModelDecision(
            null,
            listOf(
                ModelToolCall(
                    "back_1",
                    "press_key",
                    buildJsonObject {
                        put("snapshotId", snapshotId)
                        put("key", "back")
                    },
                )
            ),
        )

    private fun buildHarness(
        provider: ModelProvider,
        script: List<CaptureResult>,
        now: AtomicLong,
    ): Pair<AgentEngine, FakeService> {
        val service = Robolectric.buildService(FakeService::class.java).create().get()
        service.script = script
        DroidCueAccessibilityService.setInstanceForTest(service)
        val app = RuntimeEnvironment.getApplication()
        val settings = SettingsStore(app)
        val secure = SecureStore(app)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        return AgentEngine(
            settings,
            secure,
            SafetyGate(),
            factory,
            null,
            elapsedClock = { now.get() },
            pause = { ms -> now.addAndGet(ms.coerceAtLeast(0L)) },
        ) to service
    }

    @Test
    fun busyIndicatorTextsAreRecognizedWithoutMisjudgingBodyTextOrInlinePercentBars() {
        assertTrue(SnapshotStabilityPolicy.isBusyText("正在加载…"))
        assertTrue(SnapshotStabilityPolicy.isBusyText("正在加载"))
        assertTrue(SnapshotStabilityPolicy.isBusyText("加载中..."))
        assertTrue(SnapshotStabilityPolicy.isBusyText("Loading…"))
        assertTrue(SnapshotStabilityPolicy.isBusyText("请稍候"))
        assertTrue(SnapshotStabilityPolicy.isBusyText("正在进入"))
        assertTrue(SnapshotStabilityPolicy.isBusyText("正在初始化"))
        // Long body sentences mentioning loading/failure must not mark the page busy.
        assertFalse(SnapshotStabilityPolicy.isBusyText("正在加载失败，请检查网络连接后重试"))
        assertFalse(SnapshotStabilityPolicy.isBusyText("This screen explains how loading works in the background"))
        assertFalse(SnapshotStabilityPolicy.isBusyText("加载更多"))
        // Indeterminate ProgressBar counts; inline percentage progress buttons do not.
        assertTrue(SnapshotStabilityPolicy.isBusyElement("ProgressBar", "", "", ""))
        assertTrue(SnapshotStabilityPolicy.isBusyElement("ProgressBar", "0%", "正在加载…", ""))
        assertFalse(SnapshotStabilityPolicy.isBusyElement("ProgressBar", "0%", "0%", ""))
        assertFalse(SnapshotStabilityPolicy.isBusyElement("TextView", "汽水音乐", "", ""))
    }

    @Test
    fun loadingAndBlankIncompleteSnapshotsWaitUntilCleanThenProceed() = runBlocking {
        val now = AtomicLong(1_000L)
        val loading = testSnapshot(
            id = "loading", pageText = "正在加载…", elements = emptyList(), busy = true, fingerprint = "fp-load",
        )
        val blankIncomplete = testSnapshot(
            id = "blank", pageText = "", elements = emptyList(),
            sensitiveScanIncomplete = true, fingerprint = "fp-blank",
        )
        val clean = testSnapshot(id = "clean", pageText = "设置", elements = listOf(testElement(1, "设置")), fingerprint = "fp-clean")
        val provider = ScriptedProvider(listOf(finishDecision("已完成", "设置")))
        val progress = CopyOnWriteArrayList<String>()
        val (engine, service) = buildHarness(
            provider,
            listOf(CaptureResult.Ok(loading), CaptureResult.Ok(blankIncomplete), CaptureResult.Ok(clean)),
            now,
        )

        val outcome = engine.run("总结当前屏幕内容", callbacks(onProgress = { progress += it }))

        assertTrue("loading page must settle and finish, got $outcome", outcome is AgentOutcome.Success)
        assertEquals(3, service.captureCount.get())
        assertEquals(1, provider.decideTurns.size)
        assertTrue(
            "model must observe the settled snapshot",
            provider.decideTurns.first().snapshotPrompt.contains("snapshot_id=clean"),
        )
        assertTrue(progress.any { it.contains("等待稳定") })
    }

    @Test
    fun stableContentIncompleteFailsClosedAfterOneRetryWithoutModelCall() = runBlocking {
        val now = AtomicLong(1_000L)
        val rich = testSnapshot(
            id = "rich",
            pageText = "设置 网络 显示 声音 电池 存储 应用",
            elements = (1..6).map { testElement(it, "选项$it") },
            sensitiveScanIncomplete = true,
            fingerprint = "fp-rich",
        )
        val provider = ScriptedProvider(listOf(finishDecision()))
        val (engine, service) = buildHarness(
            provider,
            listOf(CaptureResult.Ok(rich), CaptureResult.Ok(rich)),
            now,
        )

        val outcome = engine.run("总结当前屏幕内容", callbacks())

        assertTrue("must fail closed, got $outcome", outcome is AgentOutcome.NeedsUser)
        val needs = outcome as AgentOutcome.NeedsUser
        assertEquals("screen_scan_incomplete", needs.type)
        assertEquals(ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE, needs.message)
        assertTrue(needs.message.contains("等待界面加载完成"))
        assertFalse("message must not claim a password page was detected", needs.message.contains("已按敏感页面暂停"))
        assertEquals("content-rich incomplete scan gets one short retry only", 2, service.captureCount.get())
        assertEquals(0, provider.decideTurns.size)
        assertEquals(320L, now.get() - 1_000L)
    }

    @Test
    fun loadingWaitIsBoundedByTaskDeadline() = runBlocking {
        val now = AtomicLong(1_000L)
        val loading = testSnapshot(
            id = "loading", pageText = "正在加载…", elements = emptyList(), busy = true, fingerprint = "fp-load",
        )
        val provider = ScriptedProvider(listOf(finishDecision()))
        val (engine, service) = buildHarness(provider, listOf(CaptureResult.Ok(loading)), now)

        val outcome = engine.run("总结当前屏幕内容", callbacks(), maxDurationMs = 500L)

        assertTrue("deadline wait must end in timeout, got $outcome", outcome is AgentOutcome.Failed)
        assertEquals("timeout", (outcome as AgentOutcome.Failed).code)
        assertTrue("must not capture after deadline", service.captureCount.get() <= 3)
        assertEquals(1_500L, now.get())
        assertEquals(0, provider.decideTurns.size)
    }

    @Test
    fun loadingWaitStopsOnCancellationWithoutExtraCapture() = runBlocking {
        val now = AtomicLong(1_000L)
        val loading = testSnapshot(
            id = "loading", pageText = "正在加载…", elements = emptyList(), busy = true, fingerprint = "fp-load",
        )
        val cancelled = AtomicBoolean(false)
        val provider = ScriptedProvider(listOf(finishDecision()))
        val (engine, service) = buildHarness(provider, listOf(CaptureResult.Ok(loading)), now)
        service.onCapture = { cancelled.set(true) }

        val outcome = engine.run("总结当前屏幕内容", callbacks(isCancelled = { cancelled.get() }))

        assertTrue("cancellation must stop the wait, got $outcome", outcome is AgentOutcome.Cancelled)
        assertEquals(1, service.captureCount.get())
        assertEquals(0, provider.decideTurns.size)
    }

    @Test
    fun postActionReadbackRetriesTransientErrorAndLoadingThenSucceeds() = runBlocking {
        val now = AtomicLong(1_000L)
        val initial = testSnapshot(id = "s1", pageText = "设置", elements = listOf(testElement(1, "设置")), fingerprint = "fp-1")
        val loading = testSnapshot(
            id = "loading", pageText = "正在加载…", elements = emptyList(), busy = true, fingerprint = "fp-load",
        )
        val settled = testSnapshot(id = "s2", pageText = "设置", elements = listOf(testElement(1, "设置")), fingerprint = "fp-2")
        val script = listOf(
            CaptureResult.Ok(initial), // initial decision capture
            CaptureResult.Error(CaptureConsistencyPolicy.REASON_VERSION_CHANGED), // transient readback error
            CaptureResult.Ok(loading), // loading transition during readback
            CaptureResult.Ok(settled), // settled post-action screen
        )
        val provider = ScriptedProvider(
            listOf(
                pressBackDecision("s1"),
                finishDecision("已完成", "设置"),
            ),
        )
        val progress = CopyOnWriteArrayList<String>()
        val (engine, service) = buildHarness(provider, script, now)

        val outcome = engine.run("总结当前屏幕内容", callbacks(onProgress = { progress += it }))

        assertTrue("settled readback must let the task finish, got $outcome", outcome is AgentOutcome.Success)
        assertEquals(4, service.captureCount.get())
        assertEquals(listOf("back"), service.actions)
        assertEquals(2, provider.decideTurns.size)
        assertTrue(
            "next model turn must see the settled readback snapshot",
            provider.decideTurns[1].snapshotPrompt.contains("snapshot_id=s2"),
        )
        assertTrue(progress.any { it.contains("等待稳定") })
    }

    @Test
    fun postActionReadbackFailureStaysUnverifiedAndNeverReplaysAction() = runBlocking {
        val now = AtomicLong(1_000L)
        val initial = testSnapshot(id = "s1", pageText = "设置", elements = listOf(testElement(1, "设置")), fingerprint = "fp-1")
        val later = testSnapshot(id = "s3", pageText = "设置", elements = listOf(testElement(1, "设置")), fingerprint = "fp-3")
        val script = listOf(
            CaptureResult.Ok(initial),
            CaptureResult.Error("readback failed"), // non-transient readback failure: no retry
            CaptureResult.Ok(later),
        )
        val provider = ScriptedProvider(
            listOf(
                pressBackDecision("s1"),
                finishDecision("完成", "设置"),
            ),
        )
        val (engine, service) = buildHarness(provider, script, now)

        val outcome = engine.run("总结当前屏幕内容", callbacks())

        assertTrue("unverified dispatch must not become success, got $outcome", outcome is AgentOutcome.Failed)
        assertEquals("action_uncertain", (outcome as AgentOutcome.Failed).code)
        assertTrue(outcome.message.contains("人工核实") || outcome.message.contains("未核实"))
        assertEquals("action must be dispatched exactly once (no replay)", listOf("back"), service.actions)
        assertEquals("non-transient readback error is not retried", 3, service.captureCount.get())
    }

    @Test
    fun transientReadbackErrorsRetryBoundedThenRemainActionUncertain() = runBlocking {
        val now = AtomicLong(1_000L)
        val initial = testSnapshot(id = "s1", pageText = "设置", elements = listOf(testElement(1, "设置")), fingerprint = "fp-1")
        val later = testSnapshot(id = "s-later", pageText = "设置", elements = listOf(testElement(1, "设置")), fingerprint = "fp-later")
        // Initial capture, then every transient readback attempt fails until the readback wait
        // budget (4s / 280ms ≈ 15 attempts) is exhausted, then the next observation succeeds.
        val script = buildList {
            add(CaptureResult.Ok(initial))
            repeat(16) { add(CaptureResult.Error(CaptureConsistencyPolicy.REASON_VERSION_CHANGED)) }
            add(CaptureResult.Ok(later))
        }
        val provider = ScriptedProvider(
            listOf(
                pressBackDecision("s1"),
                finishDecision("完成", "设置"),
            ),
        )
        val (engine, service) = buildHarness(provider, script, now)

        val outcome = engine.run("总结当前屏幕内容", callbacks())

        assertTrue("readback exhaustion must stay uncertain, got $outcome", outcome is AgentOutcome.Failed)
        assertEquals("action_uncertain", (outcome as AgentOutcome.Failed).code)
        assertEquals(listOf("back"), service.actions)
        assertTrue("readback must retry but remain bounded: ${service.captureCount.get()}", service.captureCount.get() in 5..20)
        // Readback wait was bounded to ~4s even though every capture failed transiently.
        assertTrue("virtual elapsed=${now.get() - 1_000L}", now.get() - 1_000L in 4_000L..5_000L)
    }

    @Test
    fun searchTargetResolutionPrefersVisibleSearchBoxOverHiddenZeroBoundsNode() {
        val hidden = testElement(6, "搜索", bounds = null).copy(
            className = "LinearLayout",
            viewId = "com.huawei.appmarket:id/hiappbase_app_bar_search_id",
        )
        val visibleBox = testElement(8, "番茄,", bounds = Rect(48, 276, 1032, 444), clickable = false).copy(
            className = "EditText",
            viewId = "com.huawei.appmarket:id/fixed_search_view",
        )
        val resolved = PlannedTargetResolver.resolveTap(listOf(hidden, visibleBox), "搜索", "input")
        assertEquals(8, resolved?.id)
        // TextPlanner may label the same search-box step as role=text or role=button.
        assertEquals(8, PlannedTargetResolver.resolveTap(listOf(hidden, visibleBox), "搜索", "text")?.id)
        assertEquals(8, PlannedTargetResolver.resolveTap(listOf(hidden, visibleBox), "搜索", "button")?.id)
        // Only a hidden zero-bounds node exists -> no tree target; caller must use vision/screenshot.
        assertNull(PlannedTargetResolver.resolveTap(listOf(hidden), "搜索", "input"))
        assertNull(PlannedTargetResolver.resolveTap(listOf(hidden), "搜索", "text"))
    }

    @Test
    fun promptTextOmitsZeroBoundsHiddenElementsButKeepsVisibleOnes() {
        val hidden = testElement(6, "搜索", bounds = null)
        val visible = testElement(8, "设置", bounds = Rect(10, 10, 90, 90))
        val prompt = testSnapshot(elements = listOf(hidden, visible)).promptText()
        assertTrue(prompt.contains("\"设置\""))
        assertFalse("hidden zero-bounds element must not be offered to the model", prompt.contains("\"搜索\""))
    }

    private fun inputSpec(bounds: ElementBounds, formContext: String): ElementTargetSpec =
        ElementTargetSpec(
            bounds = bounds,
            viewId = "com.huawei.appmarket:id/search_src_text",
            className = "AutoCompleteTextView",
            editable = true,
            clickable = true,
            enabled = true,
            packageName = "com.huawei.appmarket",
            hint = "搜索",
            formContext = formContext,
        )

    @Test
    fun postDispatchReadbackAllowsLayoutShiftButPreDispatchStillRequiresExactForm() {
        val targetForm = "AutoCompleteTextView#search_src_text@276,132,851,252#com.huawei.appmarket#E0/" +
            "LinearLayout#search_plate@168,132,1032,252#com.huawei.appmarket#"
        val shiftedForm = "AutoCompleteTextView#search_src_text@276,132,731,252#com.huawei.appmarket#E0/" +
            "LinearLayout#search_plate@168,132,1032,252#com.huawei.appmarket#"
        val target = inputSpec(ElementBounds(276, 132, 851, 252), targetForm)
        val shifted = inputSpec(ElementBounds(276, 132, 731, 252), shiftedForm)

        assertTrue(
            "post-dispatch/IME layout shift may still resolve the same receiver",
            ElementTargetResolver.resolve(target, listOf(shifted), allowBoundsChange = true) is ElementResolveResult.Unique,
        )
        assertTrue(
            "pre-dispatch lookup must still reject a bounds/form change",
            ElementTargetResolver.resolve(target, listOf(shifted), allowBoundsChange = false) is ElementResolveResult.NotFound,
        )
        val differentForm = inputSpec(
            ElementBounds(276, 132, 731, 252),
            "AutoCompleteTextView#search_src_text@276,132,731,252#com.huawei.appmarket#E0/" +
                "LinearLayout#other_plate@168,132,1032,252#com.huawei.appmarket#",
        )
        assertTrue(
            "a different ancestor structure is never matched even when bounds may change",
            ElementTargetResolver.resolve(target, listOf(differentForm), allowBoundsChange = true) is ElementResolveResult.NotFound,
        )
    }
}
