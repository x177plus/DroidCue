package dev.droidcue.app

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.os.SystemClock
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
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.agent.OpenAppTaskCompletionPolicy
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.LiveWindowObservation
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.execution.RelockController
import dev.droidcue.app.execution.UnlockExecutor
import dev.droidcue.app.mcp.DbMcpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.DbMcpTaskAliasStore
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.workflow.WorkflowRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OpenAppTaskCompletionIntegrationTest {
    companion object {
        private const val HOME_PKG = "com.huawei.android.launcher"
        private const val FISH_PKG = "com.example.fish"
        private const val OTHER_PKG = "com.example.other"
        private const val HOME_SNAP_ID = "home-snap"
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

    private val createdScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
        createdScopes.forEach { runCatching { it.cancel() } }
    }

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private class ScriptedProvider(
        private val script: List<() -> ModelDecision>,
        private val completeAnswer: String = """{"needs_vision":true,"reason":"需要观察桌面后继续"}""",
    ) : ModelProvider {
        val decideCalls = AtomicInteger(0)
        val completeCalls = AtomicInteger(0)
        private val index = AtomicInteger(0)
        override val displayName: String = "scripted"
        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            decideCalls.incrementAndGet()
            val i = index.getAndIncrement()
            val next = script.getOrNull(i) ?: script.last()
            return next()
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String {
            completeCalls.incrementAndGet()
            return completeAnswer
        }
    }

    private class NoRelock : RelockController {
        override fun isAdminActive(): Boolean = false
        override fun lockNow(): Boolean = false
    }

    class FakeService : DroidCueAccessibilityService() {
        @Volatile var current: UiSnapshot = makeHomeSnapshot()
        @Volatile var afterTap: UiSnapshot? = null
        val actions = CopyOnWriteArrayList<String>()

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

        override suspend fun performTapElement(
            element: ScreenElement,
            preferGesture: Boolean,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            val kind = "tapElement:${element.readableName}"
            actions += kind
            afterTap?.let { current = it }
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
            val kind = "tapAt:$x,$y"
            actions += kind
            afterTap?.let { current = it }
            return ActionResult.Success("已点击", dispatched = true)
        }

        override suspend fun performGlobalAction(
            key: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            actions += "key:$key"
            return ActionResult.Success("已执行按键 $key", dispatched = true)
        }

        override suspend fun returnToForeground(
            packageName: String,
            timeoutMs: Long,
            guard: ActionDispatchGuard?,
            deadlineElapsedMs: Long?,
        ): Boolean = true

        override fun observeLiveWindowIdentity(expectedPackage: String): LiveWindowObservation? {
            val snap = current
            if (expectedPackage.isNotBlank() && snap.packageName != expectedPackage) return null
            return LiveWindowObservation(snap.packageName, snap.windowIdentity.ifBlank { "id=1|title=Main|class=MainActivity" })
        }

        override suspend fun observePageContextEvidence(
            expectedPackage: String,
            target: ElementTargetSpec?,
        ): PageContextEvidence? {
            val snap = current
            if (expectedPackage.isNotBlank() && snap.packageName != expectedPackage) return null
            return pageContextEvidence(snap.packageName, snap.elements, target, true)
        }

        override suspend fun resolveLiveTargetScope(selector: dev.droidcue.app.data.Selector?): LiveTargetScope {
            val snap = current
            val target = selector?.let { snap.find(it) }
            return LiveTargetScope(
                status = if (target != null) TargetLookupStatus.FOUND else TargetLookupStatus.NOT_FOUND,
                target = target,
                elements = snap.elements,
                packageName = snap.packageName,
                windowVersion = snap.windowVersion,
                contentVersion = snap.contentVersion,
                windowIdentity = snap.windowIdentity,
            )
        }
    }

    private data class Harness(
        val context: Application,
        val db: AppDatabase,
        val settings: SettingsStore,
        val service: FakeService,
        val provider: ScriptedProvider,
        val taskEngine: TaskEngine,
    )

    private fun harness(provider: ScriptedProvider): Harness {
        val context = app()
        val db = AppDatabase(context)
        val settings = SettingsStore(context)
        val secure = SecureStore(context)
        val elapsedClock: () -> Long = { System.nanoTime() / 1_000_000L }
        val confirmation = ConfirmationManager(clock = elapsedClock)
        val gate = ExecutionGate()
        val lockManager = LockCredentialManager(context, secure, settings, db)
        val unlock = UnlockExecutor(context, lockManager)
        val service = Robolectric.buildService(FakeService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val agent = AgentEngine(
            settings, secure, SafetyGate(), factory, null,
            elapsedClock = elapsedClock,
            pause = { kotlinx.coroutines.delay(it) },
        )
        val runner = WorkflowRunner(
            context = context,
            db = db,
            settingsStore = settings,
            safetyGate = SafetyGate(),
            confirmationManager = confirmation,
            executionGate = gate,
            unlockExecutor = unlock,
            relockController = NoRelock(),
            repairRunner = agent,
            elapsedClock = elapsedClock,
            pause = { kotlinx.coroutines.delay(it) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        createdScopes += scope
        val taskEngine = TaskEngine(
            context = context,
            db = db,
            settingsStore = settings,
            confirmationManager = confirmation,
            agentEngine = agent,
            executionGate = gate,
            scope = scope,
            workflowRunner = runner,
            mcpAliasStore = DbMcpTaskAliasStore(db),
            mcpIdempotencyStore = McpIdempotencyStore(persistence = DbMcpIdempotencyPersistence(db)),
        )
        runner.onRunFinalized = { taskEngine.requestMcpQueueDrain() }
        runner.onDismissed = { taskEngine.requestMcpQueueDrain() }
        gate.onReleased = { taskEngine.requestMcpQueueDrain() }
        settings.update {
            it.copy(
                confirmChange = false,
                confirmSecurity = false,
                confirmSend = false,
                confirmDelete = false,
                confirmMoney = false,
            )
        }
        return Harness(context, db, settings, service, provider, taskEngine)
    }

    private fun addHomeActivity(context: Context, pkg: String) {
        val pm = context.packageManager
        val shadowPm = Shadows.shadowOf(pm)
        val component = ComponentName(pkg, "$pkg.HomeActivity")
        val info = ActivityInfo().apply {
            packageName = pkg
            name = component.className
            enabled = true
            exported = true
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                nonLocalizedLabel = "桌面"
            }
        }
        shadowPm.addOrUpdateActivity(info)
        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        shadowPm.addIntentFilterForActivity(component, filter)
    }

    private fun addLauncherActivity(context: Context, pkg: String, label: String) {
        val pm = context.packageManager
        val shadowPm = Shadows.shadowOf(pm)
        val component = ComponentName(pkg, "$pkg.MainActivity")
        val info = ActivityInfo().apply {
            packageName = pkg
            name = component.className
            enabled = true
            exported = true
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                nonLocalizedLabel = label
            }
        }
        shadowPm.addOrUpdateActivity(info)
        val filter = IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        shadowPm.addIntentFilterForActivity(component, filter)
    }

    private fun snapshot(
        packageName: String,
        id: String = "snap-$packageName",
        pageText: String = "",
        elements: List<ScreenElement> = emptyList(),
        fingerprint: String = "fp-$packageName",
    ): UiSnapshot = makeSnapshot(packageName, id, pageText, elements, fingerprint)

    private fun homeSnapshot(iconLabel: String = "示例游戏"): UiSnapshot = makeHomeSnapshot(iconLabel)

    private fun tapDecision(elementId: Int = 1): ModelDecision = ModelDecision(
        null,
        listOf(
            ModelToolCall(
                id = "tap_$elementId",
                name = "tap",
                arguments = buildJsonObject {
                    put("snapshotId", HOME_SNAP_ID)
                    put("elementId", elementId)
                },
            )
        ),
    )

    private fun finishDecision(summary: String = "二次决策不应发生"): ModelDecision = ModelDecision(
        null,
        listOf(ModelToolCall("finish_1", "finish", buildJsonObject { put("summary", summary) })),
    )

    private fun prepareHome(h: Harness, iconLabel: String = "示例游戏") {
        addHomeActivity(h.context, HOME_PKG)
        h.service.current = homeSnapshot(iconLabel)
    }

    private fun submitAndAwait(h: Harness, instruction: String): TaskRecord {
        val submitted = h.taskEngine.submit(instruction, TaskSource.APP)
        assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val saved = h.db.getTask(id)
            if (saved != null && saved.status.isTerminal) return saved
            Thread.sleep(20)
        }
        error(
            "task $id did not reach terminal; last=${h.db.getTask(id)} " +
                "progress=${h.taskEngine.current.value?.progress} " +
                "decideCalls=${h.provider.decideCalls.get()} completeCalls=${h.provider.completeCalls.get()} " +
                "actions=${h.service.actions}",
        )
    }

    private fun defaultProvider(): ScriptedProvider = ScriptedProvider(
        script = listOf({ tapDecision(1) }, { finishDecision() }),
    )

    @Test
    fun matchedForegroundLabelCompletesPureOpenTaskAsVerifiedSuccess() {
        val provider = defaultProvider()
        val h = harness(provider)
        prepareHome(h)
        addLauncherActivity(h.context, FISH_PKG, "示例游戏")
        h.service.afterTap = snapshot(FISH_PKG, pageText = "")

        val saved = submitAndAwait(h, "打开第二个示例游戏")
        assertEquals("summary=${saved.resultSummary} error=${saved.error}", TaskStatus.SUCCEEDED, saved.status)
        assertEquals("已打开「示例游戏」", saved.resultSummary)
        assertEquals("model must not be called again after host completion", 1, provider.decideCalls.get())
        assertTrue("tap dispatched: ${h.service.actions}", h.service.actions.any { it.startsWith("tapElement:") })
        assertTrue(
            "no HOME/reopen loop: ${h.service.actions}",
            h.service.actions.none { it == "key:home" || it == "key:back" },
        )
    }

    @Test
    fun containedForegroundLabelMatchesShorterSpokenName() {
        val provider = defaultProvider()
        val h = harness(provider)
        prepareHome(h, iconLabel = "华为浏览器")
        addLauncherActivity(h.context, "com.huawei.browser", "华为浏览器")
        h.service.afterTap = snapshot("com.huawei.browser", pageText = "")

        val saved = submitAndAwait(h, "启动浏览器")
        assertEquals("summary=${saved.resultSummary} error=${saved.error}", TaskStatus.SUCCEEDED, saved.status)
        assertEquals("已打开「华为浏览器」", saved.resultSummary)
        assertEquals(1, provider.decideCalls.get())
    }

    @Test
    fun explicitPackageInstructionVerifiesExactForegroundPackage() {
        val provider = defaultProvider()
        val h = harness(provider)
        prepareHome(h, iconLabel = "Alpha App")
        addLauncherActivity(h.context, "com.example.alpha", "Alpha App")
        h.service.afterTap = snapshot("com.example.alpha", pageText = "")

        val saved = submitAndAwait(h, "启动 com.example.alpha")
        assertEquals("summary=${saved.resultSummary} error=${saved.error}", TaskStatus.SUCCEEDED, saved.status)
        assertTrue("summary=${saved.resultSummary}", saved.resultSummary.orEmpty().contains("已打开"))
        assertEquals(1, provider.decideCalls.get())
    }

    @Test
    fun sameNameMultiplePackagesStillVerifyByLabel() {
        val provider = defaultProvider()
        val h = harness(provider)
        prepareHome(h)
        addLauncherActivity(h.context, "com.fish.one", "示例游戏")
        addLauncherActivity(h.context, FISH_PKG, "示例游戏")
        addLauncherActivity(h.context, "com.fish.three", "示例游戏")
        h.service.afterTap = snapshot(FISH_PKG, pageText = "")

        val saved = submitAndAwait(h, "打开第二个示例游戏")
        assertEquals("summary=${saved.resultSummary} error=${saved.error}", TaskStatus.SUCCEEDED, saved.status)
        assertEquals("已打开「示例游戏」", saved.resultSummary)
        assertEquals(1, provider.decideCalls.get())
    }

    @Test
    fun wrongAppLabelEndsDoneUnverifiedWithConfirmationAndNoLoop() {
        val provider = defaultProvider()
        val h = harness(provider)
        prepareHome(h)
        addLauncherActivity(h.context, FISH_PKG, "示例游戏")
        addLauncherActivity(h.context, OTHER_PKG, "其他应用")
        h.service.afterTap = snapshot(OTHER_PKG, pageText = "")

        val saved = submitAndAwait(h, "打开第二个示例游戏")
        assertEquals(TaskStatus.DONE_UNVERIFIED, saved.status)
        val summary = saved.resultSummary.orEmpty()
        assertTrue("summary=$summary", summary.contains("已尝试打开「示例游戏」"))
        assertTrue("summary=$summary", summary.contains("请确认"))
        assertFalse("summary=$summary", summary.contains("未验证"))
        assertEquals(1, provider.decideCalls.get())
        assertTrue(
            "no HOME/back retry: ${h.service.actions}",
            h.service.actions.none { it == "key:home" || it == "key:back" },
        )
    }

    @Test
    fun permissionControllerForegroundEndsUnverifiedWithoutLooping() {
        val provider = defaultProvider()
        val h = harness(provider)
        prepareHome(h)
        addLauncherActivity(h.context, FISH_PKG, "示例游戏")
        h.service.afterTap = snapshot("com.android.permissioncontroller", pageText = "")

        val saved = submitAndAwait(h, "打开第二个示例游戏")
        assertEquals(TaskStatus.DONE_UNVERIFIED, saved.status)
        assertEquals("已尝试打开「示例游戏」，请确认", saved.resultSummary)
        assertFalse(saved.resultSummary.orEmpty().contains("未验证"))
        assertEquals(1, provider.decideCalls.get())
        assertTrue(
            "no HOME/back retry: ${h.service.actions}",
            h.service.actions.none { it == "key:home" || it == "key:back" },
        )
    }

    @Test
    fun unqueryableForegroundLabelDoesNotLoopOrClaimVerified() {
        val provider = defaultProvider()
        val h = harness(provider)
        prepareHome(h)
        addLauncherActivity(h.context, FISH_PKG, "示例游戏")
        // Registered as a launchable activity but with an empty label: label lookup cannot
        // confirm the target and must still end the pure open task without a model retry.
        addLauncherActivity(h.context, "com.example.nolabel", "")
        h.service.afterTap = snapshot("com.example.nolabel", pageText = "")

        // Missing package must return null without throwing NameNotFoundException.
        assertNull(OpenAppTaskCompletionPolicy.resolveApplicationLabel(h.context.packageManager, "com.example.missing.pkg"))

        val saved = submitAndAwait(h, "打开第二个示例游戏")
        assertEquals(TaskStatus.DONE_UNVERIFIED, saved.status)
        val summary = saved.resultSummary.orEmpty()
        assertTrue("summary=$summary", summary.contains("已尝试打开") || summary.contains("已打开"))
        assertTrue("summary=$summary", summary.contains("请确认"))
        assertFalse("summary=$summary", summary.contains("未验证"))
        assertEquals(1, provider.decideCalls.get())
        assertTrue(
            "no HOME/back retry: ${h.service.actions}",
            h.service.actions.none { it == "key:home" || it == "key:back" },
        )
    }

    @Test
    fun genericOrdinalInstructionEndsWithUserConfirmationInsteadOfVerified() {
        val provider = defaultProvider()
        val h = harness(provider)
        prepareHome(h)
        addLauncherActivity(h.context, FISH_PKG, "示例游戏")
        h.service.afterTap = snapshot(FISH_PKG, pageText = "")

        val saved = submitAndAwait(h, "打开第二个软件")
        assertEquals(TaskStatus.DONE_UNVERIFIED, saved.status)
        val summary = saved.resultSummary.orEmpty()
        assertTrue("summary=$summary", summary.contains("已尝试打开「示例游戏」") && summary.contains("请确认"))
        assertFalse("summary=$summary", summary.contains("未验证"))
        assertEquals(1, provider.decideCalls.get())
        assertTrue(
            "no HOME/back retry: ${h.service.actions}",
            h.service.actions.none { it == "key:home" || it == "key:back" },
        )
    }

    @Test
    fun followUpInstructionDoesNotTakeOpenAppShortcut() {
        val provider = ScriptedProvider(
            script = listOf({ tapDecision(1) }, { finishDecision("已打开淘宝并搜索") }),
        )
        val h = harness(provider)
        prepareHome(h, iconLabel = "淘宝")
        addLauncherActivity(h.context, "com.taobao.taobao", "淘宝")
        h.service.afterTap = snapshot("com.taobao.taobao", pageText = "")

        val saved = submitAndAwait(h, "启动淘宝搜索耳机")
        assertNotNull(saved)
        // The host shortcut must not end the task after the first tap; the model gets a second
        // decision to continue the search step.
        assertTrue("model must continue: decideCalls=${provider.decideCalls.get()}", provider.decideCalls.get() >= 2)
        assertFalse(
            "shortcut summary must not be used: ${saved.resultSummary}",
            saved.resultSummary.orEmpty() == "已打开「淘宝」",
        )
    }

    @Test
    fun launcherEntriesExposeExpectedAppLabelsForPolicy() {
        val context = app()
        addLauncherActivity(context, FISH_PKG, "示例游戏")
        val entries = LaunchAppPolicy.launcherEntries(context.packageManager)
        assertTrue("expected launcher entry: $entries", entries.any { it.packageName == FISH_PKG && it.label == "示例游戏" })
    }
}

private fun makeSnapshot(
    packageName: String,
    id: String = "snap-$packageName",
    pageText: String = "",
    elements: List<ScreenElement> = emptyList(),
    fingerprint: String = "fp-$packageName",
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
    busy = false,
    hasSensitiveField = false,
    sensitiveScanIncomplete = false,
    secureProbed = true,
    windowIdentity = "id=1|title=Main|class=MainActivity",
    windowVersion = 1L,
    contentVersion = 1L,
)

private fun makeHomeSnapshot(iconLabel: String = "示例游戏"): UiSnapshot = makeSnapshot(
    packageName = "com.huawei.android.launcher",
    id = "home-snap",
    pageText = "桌面",
    elements = listOf(
        ScreenElement(
            id = 1,
            text = iconLabel,
            description = "",
            hint = "",
            viewId = "",
            className = "android.widget.TextView",
            bounds = Rect(0, 0, 200, 200),
            clickable = true,
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = "com.huawei.android.launcher",
        ),
    ),
)
