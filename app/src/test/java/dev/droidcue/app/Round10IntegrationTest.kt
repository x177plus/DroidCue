package dev.droidcue.app

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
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
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.agent.WorkflowAiRepairRunner
import dev.droidcue.app.agent.WorkflowRepairCallbacks
import dev.droidcue.app.agent.WorkflowRepairOutcome
import dev.droidcue.app.agent.WorkflowRepairRequest
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.ManualRepeatSpec
import dev.droidcue.app.data.RunRecord
import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.RepeatSpec
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.LiveWindowObservation
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.execution.RelockController
import dev.droidcue.app.execution.UnlockExecutor
import dev.droidcue.app.mcp.DbMcpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyRecord
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.mcp.McpServer
import dev.droidcue.app.realtime.LiveCallCoordinator
import dev.droidcue.app.service.TaskForegroundService
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.record.SegmentSink
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.task.ActiveTaskState
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.DbMcpTaskAliasStore
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.McpSubmitResult
import dev.droidcue.app.task.McpTaskAliasStore
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.workflow.ActiveRunState
import dev.droidcue.app.workflow.RunStart
import dev.droidcue.app.workflow.WorkflowRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CompletableDeferred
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Round10IntegrationTest {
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

    private val createdScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
        createdScopes.forEach { runCatching { it.cancel() } }
    }

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private class ScriptedProvider(
        private val script: List<() -> ModelDecision>,
        private val completeScript: List<() -> String> = emptyList(),
    ) : ModelProvider {
        val completeCalls = AtomicInteger(0)
        override val displayName: String = "scripted"
        private var index = 0
        val decideCalls = AtomicInteger(0)
        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            decideCalls.incrementAndGet()
            val next = script.getOrNull(index) ?: script.last()
            index++
            return next()
        }
        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String {
            val index = completeCalls.getAndIncrement()
            val next = completeScript.getOrNull(index) ?: completeScript.lastOrNull()
                ?: error("unused")
            return next()
        }
    }

    private class NoRelock : RelockController {
        override fun isAdminActive(): Boolean = false
        override fun lockNow(): Boolean = false
    }

    class FakeService : DroidCueAccessibilityService() {
        @Volatile var current: UiSnapshot = UiSnapshot(
            id = "boot", packageName = "com.android.settings", windowPackages = listOf("com.android.settings"),
            width = 1000, height = 1000, rotation = 0, timestamp = 0, elements = emptyList(),
            pageText = "", fingerprint = "", busy = false, hasSensitiveField = false,
        )
        @Volatile var captureOverride: (() -> CaptureResult)? = null
        @Volatile var actionFailure: ((String) -> ActionResult?)? = null
        @Volatile var actionHook: ((String) -> Unit)? = null
        @Volatile var lastCaptureDeadline: Long? = null
        @Volatile var lastRestoreDeadline: Long? = null
        @Volatile var lastRestoreGuardDeadline: Long? = null
        @Volatile var lastRestoreGuardExpired: Boolean? = null
        @Volatile var restoreHook: (() -> Unit)? = null
        @Volatile var foregroundOverride: String? = null
        @Volatile var deadlineClock: (() -> Long)? = null
        val captureCount = AtomicInteger(0)
        val actions = java.util.concurrent.CopyOnWriteArrayList<String>()

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String = foregroundOverride ?: current.packageName
        override fun visibleWindowPackages(): List<String> = current.windowPackages
        override fun readVisibleWindowPackages(): dev.droidcue.app.accessibility.VisibleWindowPackages =
            dev.droidcue.app.accessibility.VisibleWindowPackages(true, current.windowPackages)
        override suspend fun returnToForeground(
            packageName: String,
            timeoutMs: Long,
            guard: ActionDispatchGuard?,
            deadlineElapsedMs: Long?,
        ): Boolean {
            lastRestoreDeadline = deadlineElapsedMs
            lastRestoreGuardDeadline = guard?.deadlineElapsedMs
            restoreHook?.invoke()
            lastRestoreGuardExpired = guard?.isBudgetExpired?.invoke()
            return guard?.isBudgetExpired?.invoke() != true
        }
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

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult {
            captureCount.incrementAndGet()
            lastCaptureDeadline = deadlineElapsedMs
            if (deadlineElapsedMs != null && deadlineClock?.invoke()?.let { it >= deadlineElapsedMs } == true) {
                return CaptureResult.Error("任务剩余时间不足")
            }
            return captureOverride?.invoke() ?: CaptureResult.Ok(current)
        }

        override suspend fun launchApp(
            packageName: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            val kind = "launch:$packageName"
            actions += kind
            actionHook?.invoke(kind)
            actionFailure?.invoke(kind)?.let { return it }
            val snap = current
            current = snap.copy(
                id = "snap-$packageName",
                packageName = packageName,
                windowPackages = listOf(packageName),
                windowIdentity = "id=3|title=$packageName|class=Activity",
                fingerprint = "fp-$packageName",
                contentVersion = snap.contentVersion + 1,
            )
            return ActionResult.Success("已启动 $packageName", dispatched = true)
        }

        override suspend fun performGlobalAction(
            key: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            val kind = "key:$key"
            actions += kind
            actionHook?.invoke(kind)
            actionFailure?.invoke(kind)?.let { return it }
            return ActionResult.Success("已执行按键 $key", dispatched = true)
        }

        override suspend fun performTapElement(
            selector: Selector,
            expectedFingerprint: String?,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            val kind = "tapElement:${selector.display}"
            actions += kind
            actionHook?.invoke(kind)
            actionFailure?.invoke(kind)?.let { return it }
            return ActionResult.Success("已点击 ${selector.display}", dispatched = true)
        }

        override suspend fun performSetToggle(
            element: ScreenElement,
            expectedChecked: Boolean,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            val kind = "toggle:${element.text}:$expectedChecked"
            actions += kind
            actionHook?.invoke(kind)
            actionFailure?.invoke(kind)?.let { return it }
            return ActionResult.Success("已切换开关", dispatched = true)
        }

        override suspend fun resolveLiveTargetScope(selector: Selector?): LiveTargetScope {
            val snap = current
            val target = selector?.let { snap.find(it) }
            val status = when {
                selector == null -> TargetLookupStatus.NOT_FOUND
                target != null -> TargetLookupStatus.FOUND
                else -> TargetLookupStatus.NOT_FOUND
            }
            return LiveTargetScope(
                status, target, snap.elements, snap.packageName,
                snap.windowVersion, snap.contentVersion, snap.windowIdentity,
            )
        }
    }

    private fun snapshot(
        packageName: String = "com.android.settings",
        pageText: String = "设置",
        fingerprint: String = "fp-1",
    ): UiSnapshot = UiSnapshot(
        id = "s1",
        packageName = packageName,
        windowPackages = listOf(packageName),
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = emptyList(),
        pageText = pageText,
        fingerprint = fingerprint,
        busy = false,
        hasSensitiveField = false,
        secureProbed = true,
        windowIdentity = "id=1|title=Main|class=MainActivity",
        windowVersion = 1L,
        contentVersion = 1L,
    )

    private data class Harness(
        val context: Application,
        val db: AppDatabase,
        val settings: SettingsStore,
        val confirmation: ConfirmationManager,
        val gate: ExecutionGate,
        val service: FakeService,
        val provider: ScriptedProvider,
        val agent: AgentEngine,
        val runner: WorkflowRunner,
        val taskEngine: TaskEngine,
        val idempotency: McpIdempotencyStore,
        val aliasStore: McpTaskAliasStore,
    )

    private fun harness(
        provider: ScriptedProvider = ScriptedProvider(listOf({ finishDecision() })),
        database: AppDatabase? = null,
        idempotencyPersistence: McpIdempotencyPersistence? = null,
        aliasStoreOverride: McpTaskAliasStore? = null,
        wireGateRelease: Boolean = true,
        elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
        pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        onStepRecorded: (dev.droidcue.app.record.RecordedStepEvent) -> Unit = {},
        repairRunnerOverride: WorkflowAiRepairRunner? = null,
    ): Harness {
        val context = app()
        val db = database ?: AppDatabase(context)
        val settings = SettingsStore(context)
        val confirmation = ConfirmationManager(clock = { SystemClock.elapsedRealtime() })
        val gate = ExecutionGate()
        val secure = SecureStore(context)
        val lockManager = LockCredentialManager(context, secure, settings, db)
        val unlock = UnlockExecutor(context, lockManager)
        val service = Robolectric.buildService(FakeService::class.java).create().get()
        service.current = snapshot()
        service.deadlineClock = elapsedClock
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: dev.droidcue.app.data.AppSettings): ModelProvider = provider
        }
        val agent = AgentEngine(
            settings, secure, SafetyGate(), factory, null,
            elapsedClock = elapsedClock,
            pause = pause,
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
            repairRunner = repairRunnerOverride ?: agent,
            elapsedClock = elapsedClock,
            pause = pause,
        )
        val aliasStore: McpTaskAliasStore = aliasStoreOverride ?: DbMcpTaskAliasStore(db)
        val idempotency = McpIdempotencyStore(
            persistence = idempotencyPersistence ?: DbMcpIdempotencyPersistence(db),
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
            mcpAliasStore = aliasStore,
            mcpIdempotencyStore = idempotency,
            onStepRecorded = onStepRecorded,
        )
        runner.onRunFinalized = { taskEngine.requestMcpQueueDrain() }
        runner.onDismissed = { taskEngine.requestMcpQueueDrain() }
        if (wireGateRelease) gate.onReleased = { taskEngine.requestMcpQueueDrain() }
        return Harness(context, db, settings, confirmation, gate, service, provider, agent, runner, taskEngine, idempotency, aliasStore)
    }

    private fun finishDecision(summary: String = "完成"): ModelDecision =
        ModelDecision(null, listOf(ModelToolCall("finish_1", "finish", buildJsonObject { put("summary", summary) })))

    private fun launchDecision(pkg: String): ModelDecision =
        ModelDecision(null, listOf(ModelToolCall("launch_1", "launch_app", buildJsonObject { put("package", pkg) })))

    private fun launchAppDecision(app: String, pkg: String? = null): ModelDecision =
        ModelDecision(
            null,
            listOf(
                ModelToolCall(
                    "launch_1",
                    "launch_app",
                    buildJsonObject {
                        if (pkg != null) put("package", pkg)
                        put("app", app)
                    },
                )
            ),
        )

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) error("condition timeout after ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }

    /** Runs a store reservation using a task status/mcp submission result as a string payload. */
    private fun reserveAndSubmit(
        h: Harness,
        key: String,
        instruction: String,
        queueIfBusy: Boolean = true,
        onReuse: (String, McpTaskStatus?) -> String = { id, status -> "reused:$id:${status?.status}" },
        onUnavailable: (String) -> String = { id -> "unavailable:$id" },
    ): String = h.idempotency.runReserved<String>(
        key = key,
        submit = { preferred ->
            val result = h.taskEngine.submitMcp(
                instruction = instruction,
                queueIfBusy = queueIfBusy,
                idempotencyKey = key,
                preferredTaskId = preferred,
            )
            when (result) {
                is McpSubmitResult.Started -> "started:${result.taskId}"
                is McpSubmitResult.Queued -> "queued:${result.taskId}"
                is McpSubmitResult.Cancelled -> "cancelled:${result.taskId}"
                is McpSubmitResult.Busy -> "busy:${result.blockerId}"
                is McpSubmitResult.QueueFull -> "full:${result.limit}"
                is McpSubmitResult.Error -> "error:${result.message}"
                is McpSubmitResult.PersistenceUnavailable ->
                    "persistence_unavailable:${result.taskId ?: "none"}:${result.message}"
            }
        },
        taskIdOf = { value ->
            if (value.startsWith("started:") || value.startsWith("queued:") ||
                value.startsWith("cancelled:")
            ) value.substringAfter(':') else null
        },
        findStatus = { id -> h.taskEngine.statusFor(id) },
        onReuse = { id, status -> onReuse(id, status) },
        onUnavailable = onUnavailable,
    )

    private fun addLauncherActivity(context: Context, pkg: String, label: String = pkg) {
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

    private fun awaitTerminal(h: Harness, taskId: String, waitSeconds: Int = 8): McpTaskStatus? =
        runBlocking { h.taskEngine.awaitStatus(taskId, waitSeconds) }

    private fun awaitTaskTerminal(h: Harness, taskId: String = "t1", timeoutMs: Long = 10_000L): McpTaskStatus {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val st = h.taskEngine.statusFor(taskId)
            if (st != null && st.terminal) return st
            Thread.sleep(20)
        }
        error("task $taskId did not reach terminal; last=${h.taskEngine.statusFor(taskId)}")
    }

    // ------------------------------------------------------------------
    // M-07: full Agent -> TaskEngine -> SQLite redaction
    // ------------------------------------------------------------------

    @Test
    fun m07UnverifiedLaunchStringNeverReachesTaskStepsOrAuditInRealSqlite() {
        val provider = ScriptedProvider(listOf(
            { launchDecision("com.example.TOPSECRET") },
            { finishDecision("无法打开") },
        ))
        val h = harness(provider)
        h.service.actionFailure = { kind ->
            if (kind.startsWith("launch:")) ActionResult.Failure("找不到可启动的 App: com.example.TOPSECRET")
            else null
        }
        val submitted = h.taskEngine.submit("执行测试任务", TaskSource.APP)
        assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        awaitTerminal(h, id, 8)
        val saved = h.db.getTask(id)
        assertNotNull(saved)
        assertTrue("expected at least one persisted step", saved!!.steps.isNotEmpty())
        val combined = saved.steps.joinToString("\n") { step ->
            listOf(
                step.actionJson, step.actionSummary, step.targetSummary,
                step.error.orEmpty(), step.precheck, step.postcheck,
            ).joinToString("|")
        }
        assertFalse("unverified raw token leaked into task_steps: $combined", combined.contains("TOPSECRET"))
        assertTrue("expected redacted placeholder in task_steps: $combined", combined.contains("未验证应用"))
        val audits = h.db.listAudit(100)
        assertTrue("expected audit entries for launch_app", audits.any { it.actionType == "launch_app" })
        audits.forEach { entry ->
            val text = "${entry.targetApp}|${entry.summary}"
            assertFalse("unverified raw token leaked into audit: $text", text.contains("TOPSECRET"))
        }
    }

    @Test
    fun m07VerifiedInstalledLaunchKeepsOriginalStepInformation() {
        val context = app()
        addLauncherActivity(context, "com.android.settings")
        val entries = LaunchAppPolicy.launcherEntries(context.packageManager)
        assertTrue(
            "launcher entry setup failed: $entries",
            entries.any { it.packageName == "com.android.settings" },
        )
        val provider = ScriptedProvider(listOf(
            { launchDecision("com.android.settings") },
            { finishDecision("已打开设置") },
        ))
        val h = harness(provider)
        val submitted = h.taskEngine.submit("执行打开设置任务", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        awaitTerminal(h, id, 8)
        val saved = h.db.getTask(id)!!
        val launchStep = saved.steps.firstOrNull { it.actionJson.contains("launch_app") }
        assertNotNull("launch step not persisted: ${saved.steps}", launchStep)
        assertTrue("verified package should stay in actionJson: ${launchStep!!.actionJson}", launchStep.actionJson.contains("com.android.settings"))
        assertEquals("com.android.settings", launchStep.targetSummary)
        assertFalse(launchStep.actionSummary.contains("未验证应用"))
        assertFalse(launchStep.actionJson.contains("未验证应用"))
    }

    // ------------------------------------------------------------------
    // M-08: launch audit keeps the frozen scene block package
    // ------------------------------------------------------------------

    @Test
    fun m08LaunchAuditUsesFrozenSceneHitPackageInsteadOfVerifiedLaunchTarget() {
        val context = app()
        addLauncherActivity(context, "com.android.settings")
        val provider = ScriptedProvider(listOf(
            { launchDecision("com.android.settings") },
            { finishDecision("被阻断") },
        ))
        val h = harness(provider)
        h.service.actionFailure = { kind ->
            if (kind.startsWith("launch:")) {
                ActionResult.Blocked("com.tencent.mm", "protected_app", "微信（com.tencent.mm）硬保护")
            } else {
                null
            }
        }
        val submitted = h.taskEngine.submit("执行打开设置任务", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        awaitTerminal(h, id, 8)
        val audits = h.db.listAudit(100).filter { it.actionType == "launch_app" }
        val blocked = audits.filter { it.decision == "blocked_protected_app" }
        assertTrue("expected blocked launch audit: $audits", blocked.isNotEmpty())
        assertEquals("com.tencent.mm", blocked.last().targetApp)
        assertTrue(audits.none { it.targetApp == "com.android.settings" && it.decision == "blocked_protected_app" })
    }

    // ------------------------------------------------------------------
    // M-08: workflow wait_for blocked keeps hit package in audit + step
    // ------------------------------------------------------------------

    @Test
    fun m08WorkflowWaitForProtectedBlockAuditsAndRecordsHitPackage() {
        val provider = ScriptedProvider(listOf({ finishDecision() }))
        val h = harness(provider)
        val okSnapshot = snapshot()
        val captures = AtomicInteger(0)
        h.service.captureOverride = {
            if (captures.getAndIncrement() == 0) {
                CaptureResult.Ok(okSnapshot)
            } else {
                CaptureResult.Blocked("com.tencent.mm", "protected_app", "微信（com.tencent.mm）硬保护")
            }
        }
        val workflow = WorkflowDefinition(
            id = "wf_wait_block",
            name = "等待阻断",
            steps = listOf(
                WorkflowStep(
                    id = "s_wait", type = "wait_for", label = "等待目标",
                    expect = Feature(type = "visible_text", text = "目标"),
                    timeoutMs = 500,
                    retry = 0,
                ),
            ),
        )
        val finished = CompletableDeferred<ActiveRunState>()
        val start = h.runner.run(
            workflow = workflow,
            recordRun = true,
            onFinished = { finished.complete(it) },
        )
        assertTrue("start=$start", start is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals(TaskStatus.FAILED, state.status)
        val step = state.steps.firstOrNull { it.iterationPath == "1" }
        assertNotNull("workflow step missing: ${state.steps}", step)
        assertEquals("com.tencent.mm", step!!.targetSummary)
        assertFalse(step.targetSummary == "protected_app")
        val audits = h.db.listAudit(100)
        val audit = audits.firstOrNull { it.actionType == "wait_for" && it.decision == "blocked_protected_app" }
        assertNotNull("wait_for audit missing: $audits", audit)
        assertEquals("com.tencent.mm", audit!!.targetApp)
        assertFalse(audits.any { it.targetApp == "protected_app" })
    }

    // ------------------------------------------------------------------
    // SQLite migrations v6 -> v7/v8 and v7 -> v8 with close/reopen
    // ------------------------------------------------------------------

    private val tasksTableV6 = """
        CREATE TABLE tasks (
            id TEXT PRIMARY KEY,
            source TEXT NOT NULL,
            instruction TEXT NOT NULL,
            voice_transcript_json TEXT,
            status TEXT NOT NULL,
            cancel_reason TEXT,
            created_at INTEGER NOT NULL,
            started_at INTEGER,
            finished_at INTEGER,
            result_summary TEXT,
            error TEXT,
            error_code TEXT,
            client_name TEXT,
            workflow_id TEXT,
            workflow_version INTEGER,
            handling TEXT NOT NULL DEFAULT 'ai',
            session_id TEXT
        )
    """.trimIndent()

    private val taskStepsTable = """
        CREATE TABLE task_steps (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            task_id TEXT NOT NULL,
            seq INTEGER NOT NULL,
            actor TEXT NOT NULL,
            iteration_path TEXT,
            action_json TEXT,
            action_summary TEXT,
            target_summary TEXT,
            precheck TEXT,
            postcheck TEXT,
            result TEXT,
            error TEXT,
            elapsed_ms INTEGER NOT NULL
        )
    """.trimIndent()

    private val idempotencyTable = """
        CREATE TABLE mcp_idempotency (
            idem_key TEXT PRIMARY KEY,
            task_id TEXT NOT NULL,
            internal_id TEXT,
            created_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL,
            terminal_status TEXT
        )
    """.trimIndent()

    @Test
    fun sqliteV6ToV8MigrationCreatesIdempotencyAndPendingVerifyWithCloseReopen() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        val raw = context.openOrCreateDatabase("droidcue.db", Context.MODE_PRIVATE, null)
        raw.execSQL(tasksTableV6)
        raw.execSQL(taskStepsTable)
        raw.execSQL("INSERT INTO tasks (id, source, instruction, status, created_at) VALUES ('legacy', 'app', '旧任务', 'succeeded', 1)")
        raw.version = 6
        raw.close()

        val db = AppDatabase(context)
        val migratedTask = db.getTask("legacy")
        assertNotNull("v6->v8 migration must keep old rows", migratedTask)
        assertEquals(TaskStatus.SUCCEEDED, migratedTask!!.status)
        assertFalse(migratedTask.pendingVerify)

        val newTask = TaskRecord(
            id = "new_after_migration",
            source = TaskSource.MCP.wire,
            instruction = "迁移后任务",
            status = TaskStatus.NEEDS_USER,
            createdAt = 100L,
            pendingVerify = true,
        )
        db.saveTask(newTask)
        db.saveMcpIdempotencyRecord(
            McpIdempotencyRecord(key = "K_mig", taskId = "t_mig", internalId = "r_mig", createdAt = 1L, expiresAt = 10L)
        )
        assertEquals(true, db.getTask("new_after_migration")!!.pendingVerify)
        db.close()

        val reopened = AppDatabase(context)
        assertEquals(true, reopened.getTask("new_after_migration")!!.pendingVerify)
        val record = reopened.loadMcpIdempotencyRecords().single { it.key == "K_mig" }
        assertEquals("t_mig", record.taskId)
        assertEquals("r_mig", record.internalId)
        reopened.close()
    }

    @Test
    fun sqliteV7ToV8MigrationAddsPendingVerifyPreservingIdempotencyRows() {
        val context = app()
        context.deleteDatabase("droidcue.db")
        val raw = context.openOrCreateDatabase("droidcue.db", Context.MODE_PRIVATE, null)
        raw.execSQL(tasksTableV6)
        raw.execSQL(taskStepsTable)
        raw.execSQL(idempotencyTable)
        raw.execSQL(
            "INSERT INTO mcp_idempotency (idem_key, task_id, internal_id, created_at, expires_at, terminal_status) " +
                "VALUES ('K_v7', 't_v7', 'r_v7', 10, 20, 'succeeded')"
        )
        raw.execSQL("INSERT INTO tasks (id, source, instruction, status, created_at) VALUES ('v7task', 'app', '旧任务', 'succeeded', 1)")
        raw.version = 7
        raw.close()

        val db = AppDatabase(context)
        val legacy = db.getTask("v7task")
        assertNotNull(legacy)
        assertFalse(legacy!!.pendingVerify)
        val record = db.loadMcpIdempotencyRecords().single()
        assertEquals("K_v7", record.key)
        assertEquals("t_v7", record.taskId)
        assertEquals("succeeded", record.terminalStatus)
        db.saveTask(
            TaskRecord(
                id = "v8_task", source = TaskSource.MCP.wire, instruction = "新任务",
                status = TaskStatus.NEEDS_USER, createdAt = 50L, pendingVerify = true,
            )
        )
        db.close()

        val reopened = AppDatabase(context)
        assertEquals(true, reopened.getTask("v8_task")!!.pendingVerify)
        assertEquals("t_v7", reopened.loadMcpIdempotencyRecords().single().taskId)
        reopened.close()
    }

    // ------------------------------------------------------------------
    // M-09 / N4-M01: restart idempotency reuse + orphaned RUNNING recovery
    // ------------------------------------------------------------------

    @Test
    fun m09RestartReusesTerminalIdempotencyAndRecoversOrphanedRunningTasksAndRuns() {
        val provider1 = ScriptedProvider(listOf({ finishDecision("完成") }))
        val h1 = harness(provider1)
        val first = reserveAndSubmit(h1, "K_restart", "执行任务", queueIfBusy = false)
        assertTrue("first=$first", first.startsWith("started:"))
        val taskId = first.substringAfter(':')
        val terminal1 = awaitTerminal(h1, taskId, 8)
        assertTrue("terminal1=$terminal1", terminal1?.terminal == true)
        val originalStatus = terminal1!!.status

        val now = System.currentTimeMillis()
        // Simulate a previous process crashing with an orphaned RUNNING task + run + occupancy.
        h1.db.saveTask(
            TaskRecord(
                id = "t_orphan", source = TaskSource.MCP.wire, instruction = "中断任务",
                status = TaskStatus.RUNNING, createdAt = now, startedAt = now,
            )
        )
        h1.db.saveRun(
            RunRecord(
                id = "run_orphan", workflowId = "wf", workflowVersion = 1, workflowName = "流程",
                triggerType = "instruction", status = TaskStatus.RUNNING, startedAt = now,
            )
        )
        h1.db.saveMcpIdempotencyRecord(
            McpIdempotencyRecord(
                key = "K_orphan", taskId = "t_orphan", internalId = "run_orphan",
                createdAt = now, expiresAt = now + 24 * 3600_000L,
            )
        )
        h1.db.close()

        val provider2 = ScriptedProvider(listOf({ finishDecision("不应重放") }))
        val db2 = AppDatabase(app())
        val h2 = harness(provider2, database = db2)
        // TaskEngine init recovery closed orphans to explicit terminal facts.
        val orphanTask = db2.getTask("t_orphan")!!
        assertEquals(TaskStatus.FAILED, orphanTask.status)
        assertEquals("interrupted", orphanTask.errorCode)
        val orphanRun = db2.getRun("run_orphan")!!
        assertEquals(TaskStatus.FAILED, orphanRun.status)
        assertEquals("interrupted", orphanRun.errorCode)

        // Same key after restart reuses the original terminal result, never replays.
        var replayK = AtomicBoolean(false)
        val reusedK = h2.idempotency.runReserved<String>(
            key = "K_restart",
            submit = { replayK.set(true); "replayed" },
            taskIdOf = { null },
            findStatus = { id -> h2.taskEngine.statusFor(id) },
            onReuse = { id, status -> "reused:$id:${status?.status}" },
            onUnavailable = { id -> "unavailable:$id" },
        )
        assertEquals("reused:$taskId:$originalStatus", reusedK)
        assertFalse(replayK.get())
        assertEquals(0, provider2.decideCalls.get())

        // Orphaned key reuses the recovered terminal failed state; occupancy preserved.
        var replayOrphan = AtomicBoolean(false)
        val orphanResult = h2.idempotency.runReserved<String>(
            key = "K_orphan",
            submit = { replayOrphan.set(true); "replayed" },
            taskIdOf = { null },
            findStatus = { id -> h2.taskEngine.statusFor(id) },
            onReuse = { id, status -> "reused:$id:${status?.status}" },
            onUnavailable = { id -> "unavailable:$id" },
        )
        assertEquals("reused:t_orphan:failed", orphanResult)
        assertFalse(replayOrphan.get())
        assertNotNull(db2.loadMcpIdempotencyRecords().firstOrNull { it.key == "K_orphan" })
        val awaited = runBlocking { withTimeout(2_000) { h2.taskEngine.awaitStatus("t_orphan", 1) } }
        assertTrue("awaitStatus must observe terminal recovered orphan", awaited?.terminal == true)
        assertEquals("failed", awaited!!.status)
        db2.close()
    }

    // ------------------------------------------------------------------
    // N3-H01: Busy -> rollback -> queue preserves occupancy; retry no duplicate
    // ------------------------------------------------------------------

    @Test
    fun n3h01BusyRollbackKeepsOccupancyForQueuedAutomationAndRetryNeverDuplicates() {
        val provider = ScriptedProvider(listOf({ finishDecision() }))
        val h = harness(provider)
        val workflow = WorkflowDefinition(
            id = "wf_busy",
            name = "锁测试流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(workflow)
        val gateTaken = AtomicBoolean(false)
        h.runner.beforeGateCheckHook = {
            if (gateTaken.compareAndSet(false, true)) {
                assertTrue(h.gate.tryAcquire("blocker"))
            }
        }
        val first = reserveAndSubmit(h, "K_busy", "执行 ${workflow.name}")
        assertTrue("busy workflow must be queued, got=$first", first.startsWith("queued:"))
        val externalId = first.substringAfter(':')
        assertEquals("queued", h.taskEngine.statusFor(externalId)?.status)
        // Admission rollback removed the internal task/alias, but external occupancy K stays.
        val occupancy = h.db.loadMcpIdempotencyRecords().singleOrNull { it.key == "K_busy" }
        assertNotNull("Busy->queue must keep external idempotency occupancy", occupancy)
        assertEquals(externalId, occupancy!!.taskId)
        assertNull(h.aliasStore.resolveInternalId(externalId))
        assertTrue("no side effect before dequeue", h.service.actions.none { it.startsWith("key:") })

        h.gate.release("blocker")
        h.taskEngine.requestMcpQueueDrain()
        val terminal = awaitTaskTerminal(h, externalId, 10_000)
        assertEquals("succeeded", terminal.status)
        assertTrue("occupancy must bind the internal run id", h.db.loadMcpIdempotencyRecords().single { it.key == "K_busy" }.internalId != null)
        assertEquals(1, h.service.actions.count { it == "key:back" })

        // Retry with the same key must reuse the terminal result and never enqueue/execute again.
        val retry = reserveAndSubmit(h, "K_busy", "执行 ${workflow.name}")
        assertEquals("reused:$externalId:succeeded", retry)
        assertEquals(1, h.service.actions.count { it == "key:back" })
        assertEquals(1, h.db.listTasks().count { it.instruction == "执行 ${workflow.name}" })
    }

    @Test
    fun n3h01MissingOccupancyBindingPreventsStartAndRealSqliteWriteFailureRollsBack() {
        val provider = ScriptedProvider(listOf({ finishDecision("完成") }))
        val h = harness(provider)
        // Missing occupancy: direct submit carrying an idempotency key must fail closed.
        val missing = h.taskEngine.submitMcp(
            instruction = "执行任务",
            queueIfBusy = false,
            idempotencyKey = "K_missing",
            preferredTaskId = "t_missing",
        )
        assertTrue("missing occupancy must fail, got=$missing", missing is McpSubmitResult.Error)
        assertTrue((missing as McpSubmitResult.Error).message.contains("幂等"))
        assertNull(h.db.getTask("t_missing"))
        assertTrue(h.db.listTasks().isEmpty())
        assertEquals(0, provider.decideCalls.get())

        // Real SQLite write failure on tasks: occupancy must be released, nothing persisted.
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_insert BEFORE INSERT ON tasks BEGIN SELECT RAISE(ABORT, 'task write failed'); END"
        )
        var attempts = 0
        val failed = h.idempotency.runReserved<String>(
            key = "K_fail",
            submit = { preferred ->
                attempts++
                when (val r = h.taskEngine.submitMcp(
                    instruction = "执行任务",
                    queueIfBusy = false,
                    idempotencyKey = "K_fail",
                    preferredTaskId = preferred,
                )) {
                    is McpSubmitResult.Started -> "started:${r.taskId}"
                    is McpSubmitResult.Queued -> "queued:${r.taskId}"
                    is McpSubmitResult.Cancelled -> "cancelled:${r.taskId}"
                    is McpSubmitResult.Error -> "error:${r.message}"
                    is McpSubmitResult.Busy -> "busy"
                    is McpSubmitResult.QueueFull -> "full"
                    is McpSubmitResult.PersistenceUnavailable ->
                        "persistence_unavailable:${r.taskId ?: "none"}"
                }
            },
            taskIdOf = { value ->
                if (value.startsWith("started:") || value.startsWith("queued:") ||
                    value.startsWith("cancelled:")
                ) value.substringAfter(':') else null
            },
            findStatus = { id -> h.taskEngine.statusFor(id) },
            onReuse = { id, status -> "reused:$id:${status?.status}" },
            onUnavailable = { id -> "unavailable:$id" },
        )
        assertTrue("expected error result, got=$failed", failed.startsWith("error:"))
        assertEquals(1, attempts)
        assertTrue("occupancy must roll back on final Error", h.db.loadMcpIdempotencyRecords().isEmpty())
        assertTrue(h.db.listTasks().isEmpty())
        assertEquals(0, provider.decideCalls.get())

        h.db.writableDatabase.execSQL("DROP TRIGGER fail_task_insert")
        val retry = reserveAndSubmit(h, "K_fail", "执行任务", queueIfBusy = false)
        assertTrue("retry after rollback should start, got=$retry", retry.startsWith("started:"))
        val taskId = retry.substringAfter(':')
        val retryTerminal = awaitTerminal(h, taskId, 8)
        assertTrue("retryTerminal=$retryTerminal", retryTerminal?.terminal == true)
        assertTrue(retryTerminal!!.status == "succeeded" || retryTerminal.status == "done_unverified")
        assertEquals(1, h.db.listTasks().count { it.instruction == "执行任务" })
    }

    // ------------------------------------------------------------------
    // N4-H01: two-thread latch deadlock test (direct submit vs queue drain)
    // ------------------------------------------------------------------

    @Test
    fun n4h01DirectSubmitAndQueueDrainDoNotDeadlockUnderLatchInterleaving() {
        val provider = ScriptedProvider(listOf({ finishDecision() }))
        val h = harness(provider, wireGateRelease = false)
        val workflow = WorkflowDefinition(
            id = "wf_lock",
            name = "锁流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(workflow)
        assertTrue(h.gate.tryAcquire("blocker"))
        val queued = h.taskEngine.submitMcp(
            instruction = "执行 ${workflow.name}",
            queueIfBusy = true,
            preferredTaskId = "t_queue",
            idempotencyKey = "K_queue",
        )
        assertTrue("queued=$queued", queued is McpSubmitResult.Queued)
        h.gate.release("blocker")

        val t2AtBind = CountDownLatch(1)
        val releaseT2 = CountDownLatch(1)
        val t2Done = CountDownLatch(1)
        h.taskEngine.beforeIdempotencyBindHook = {
            if (Thread.currentThread().name == "T2-drain") {
                t2AtBind.countDown()
                if (!releaseT2.await(5, TimeUnit.SECONDS)) error("T2 release timeout")
            }
        }
        val t2 = Thread({
            try {
                h.taskEngine.requestMcpQueueDrain()
            } finally {
                t2Done.countDown()
            }
        }, "T2-drain").apply { isDaemon = true; start() }
        assertTrue("T2 must reach admission bind", t2AtBind.await(3, TimeUnit.SECONDS))

        val t1Done = CountDownLatch(1)
        val t1Result = AtomicReference<String?>(null)
        val t1 = Thread({
            try {
                t1Result.set(reserveAndSubmit(h, "K_direct", "执行任务", queueIfBusy = false))
            } finally {
                t1Done.countDown()
            }
        }, "T1-direct").apply { isDaemon = true; start() }
        // In the old lock order T1 held the idempotency lock and blocked on TaskEngine.queueLock
        // held by the drain; T2 then deadlocked on the idempotency lock. New order completes T1
        // while T2 is still paused BEFORE its bind call (proving queueLock is not held there).
        assertTrue("T1 must complete while T2 is paused before idempotency bind", t1Done.await(3, TimeUnit.SECONDS))
        // H5-03/M5-02: T2 is the STARTING queue head, so T1 must not direct-start and must never
        // block on the idempotency lock held across submit.
        assertTrue("T1 result=${t1Result.get()}", t1Result.get()?.startsWith("busy:") == true)
        releaseT2.countDown()
        assertTrue("T2 drain must finish without deadlock", t2Done.await(3, TimeUnit.SECONDS))
        t1.join(2_000)
        t2.join(2_000)
        assertFalse(t1.isAlive)
        assertFalse(t2.isAlive)
        val final = h.taskEngine.statusFor("t_queue")
        assertTrue("t_queue must reach terminal after STARTING completes; got=$final", final?.terminal == true)
        assertTrue(final!!.status != "running" && final.status != "queued")
    }

    // ------------------------------------------------------------------
    // H-02: external tool deadline propagation
    // ------------------------------------------------------------------

    @Test
    fun h02ExternalToolExpiredDeadlineSkipsCaptureAndFutureDeadlineIsPropagated() {
        val provider = ScriptedProvider(listOf({ finishDecision() }))
        val h = harness(provider)
        val call = ModelToolCall(
            "c1", "tap",
            buildJsonObject {
                put("snapshotId", "s1")
                put("elementId", 1)
            },
        )
        val expired = runBlocking {
            h.agent.executeExternalTool(
                call = call,
                settings = h.settings.state.value,
                deadlineElapsedMs = SystemClock.elapsedRealtime() - 1L,
            )
        }
        assertFalse(expired.ok)
        assertEquals("timeout", expired.status)
        assertEquals("expired deadline must not start capture", 0, h.service.captureCount.get())

        val future = SystemClock.elapsedRealtime() + 30_000L
        val executed = runBlocking {
            h.agent.executeExternalTool(
                call = call,
                settings = h.settings.state.value,
                deadlineElapsedMs = future,
            )
        }
        assertTrue("capture should receive the deadline; captured=${h.service.captureCount.get()}", h.service.captureCount.get() > 0)
        assertEquals(future, h.service.lastCaptureDeadline)
        assertFalse(executed.ok) // snapshot has no element 1; validation fails deterministically
    }

    // ------------------------------------------------------------------
    // N4-H02: A releases execution gate -> B starts -> A onFinished
    // ------------------------------------------------------------------

    @Test
    fun n4h02NewAutomationBindsFirstStateBetweenAGateReleaseAndAOnFinished() {
        val provider = ScriptedProvider(listOf({ finishDecision() }))
        val h = harness(provider)
        val wfA = WorkflowDefinition(
            id = "wf_A", name = "流程甲",
            steps = listOf(WorkflowStep(id = "sA", type = "press_key", key = "back", label = "返回")),
        )
        val wfB = WorkflowDefinition(
            id = "wf_B", name = "流程乙",
            steps = listOf(WorkflowStep(id = "sB", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wfA)
        h.db.saveWorkflow(wfB)
        val bId = AtomicReference<String?>(null)
        val once = AtomicBoolean(false)
        h.gate.afterOwnerClearHook = { releasedId ->
            if (releasedId.startsWith("run:") && once.compareAndSet(false, true) && bId.get() == null) {
                // A's onFinished has NOT run yet; B acquires the freed gate and publishes state.
                val result = h.taskEngine.submit("执行 ${wfB.name}", TaskSource.AUTOMATION)
                if (result is SubmitResult.Started) bId.set(result.taskId)
            }
        }
        val aSubmit = h.taskEngine.submit("执行 ${wfA.name}", TaskSource.AUTOMATION)
        assertTrue("aSubmit=$aSubmit", aSubmit is SubmitResult.Started)
        val aId = (aSubmit as SubmitResult.Started).taskId
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val currentB = bId.get()
            if (currentB != null &&
                h.db.getTask(aId)?.status?.isTerminal == true &&
                h.db.getTask(currentB)?.status?.isTerminal == true
            ) {
                break
            }
            Thread.sleep(20)
        }
        val b = bId.get()
        assertNotNull("B must start in the gate-release window", b)
        val debug = "B=${h.db.getTask(b!!)?.status} " +
            "runner=${h.runner.current.value?.let { "${it.id}:${it.status}:${it.progress}" }} " +
            "engine=${h.taskEngine.current.value?.let { "${it.id}:${it.status}:${it.progress}" }} " +
            "actions=${h.service.actions} captures=${h.service.captureCount.get()} " +
            "confirm=${h.confirmation.pending.value?.action}"
        assertEquals(debug, TaskStatus.SUCCEEDED, h.db.getTask(aId)?.status)
        assertEquals(debug, TaskStatus.SUCCEEDED, h.db.getTask(b)?.status)
        assertEquals("wf_B", h.db.getTask(b)?.workflowId)
        assertEquals("执行 ${wfB.name}", h.db.getTask(b)?.instruction)
        assertEquals(2, h.service.actions.count { it == "key:back" })
    }

    // ------------------------------------------------------------------
    // N3-M02: Live replacement cancels only exact validated instance
    // ------------------------------------------------------------------

    @Test
    fun n3m02ReplaceWithNewNeverCancelsSuccessorBAfterACompleted() {
        val aEntered = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val bEntered = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val hookEntered = CountDownLatch(1)
        val allowHook = CountDownLatch(1)
        val provider = ScriptedProvider(listOf(
            {
                aEntered.countDown()
                if (!releaseA.await(5, TimeUnit.SECONDS)) error("release A timeout")
                finishDecision("A 完成")
            },
            {
                bEntered.countDown()
                if (!releaseB.await(5, TimeUnit.SECONDS)) error("release B timeout")
                finishDecision("B 完成")
            },
            { finishDecision("C 不应执行") },
        ))
        val h = harness(provider)
        val submitAResult = AtomicReference<SubmitResult?>(null)
        val submitA = Thread({
            submitAResult.set(h.taskEngine.submit("任务A", TaskSource.APP))
        }, "submit-A").apply { isDaemon = true; start() }
        try {
            assertTrue("A provider not entered", aEntered.await(3, TimeUnit.SECONDS))
            val idA = h.taskEngine.current.value?.id
            assertNotNull("A must be active", idA)
            h.taskEngine.beforeReplaceCancelHook = {
                hookEntered.countDown()
                if (!allowHook.await(5, TimeUnit.SECONDS)) error("allow hook timeout")
            }
            val replaceResult = AtomicReference<SubmitResult?>(null)
            val replaceThread = Thread({
                replaceResult.set(
                    runBlocking {
                        h.taskEngine.replaceWithNew(idA!!, "替换指令C", TaskSource.WEB)
                    }
                )
            }, "replace").apply { isDaemon = true; start() }
            assertTrue("replace hook not entered", hookEntered.await(3, TimeUnit.SECONDS))

            // A completes, then B starts while replaceWithNew is paused before cancelExact(A).
            releaseA.countDown()
            val deadlineA = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadlineA && h.taskEngine.current.value?.isActive == true) {
                Thread.sleep(10)
            }
            val submitBResult = AtomicReference<SubmitResult?>(null)
            val submitB = Thread({
                submitBResult.set(h.taskEngine.submit("任务B", TaskSource.APP))
            }, "submit-B").apply { isDaemon = true; start() }
            assertTrue("B provider not entered", bEntered.await(3, TimeUnit.SECONDS))
            val idB = h.taskEngine.current.value?.id
            assertNotNull("B must be active", idB)
            assertTrue(idB != idA)

            allowHook.countDown()
            replaceThread.join(5_000)
            assertFalse("replaceWithNew must complete", replaceThread.isAlive)
            assertTrue("stale replacement must return Busy, got=${replaceResult.get()}", replaceResult.get() is SubmitResult.Busy)
            assertEquals("B must remain active and not cancelled", idB, h.taskEngine.current.value?.id)
            assertTrue(h.taskEngine.current.value?.isActive == true)

            releaseB.countDown()
            submitA.join(5_000)
            submitB.join(5_000)
            val terminalB = awaitTaskTerminal(h, idB!!, 8_000)
            assertTrue("B terminal=$terminalB", terminalB.status == "succeeded" || terminalB.status == "done_unverified")
            assertEquals(2, provider.decideCalls.get())
        } finally {
            releaseA.countDown()
            releaseB.countDown()
            allowHook.countDown()
            h.taskEngine.beforeReplaceCancelHook = null
        }
    }

    // ------------------------------------------------------------------
    // N3-M02: exact cancel semantics
    // ------------------------------------------------------------------

    @Test
    fun n3m02CompletedTaskCancelReturnsFalseAndDbWriteFailureIsNotAcknowledged() {
        val provider = ScriptedProvider(listOf({ finishDecision("完成") }))
        val h = harness(provider)
        val submitted = h.taskEngine.submit("执行任务", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        val terminal = awaitTerminal(h, id, 8)
        assertTrue("terminal=$terminal", terminal?.terminal == true)
        assertTrue(terminal!!.status == "succeeded" || terminal.status == "done_unverified")
        assertFalse("completed task cancel must not be acknowledged", h.taskEngine.cancelTaskById(id, "mcp_stop"))
        assertEquals(TaskStatus.from(terminal.status), h.db.getTask(id)?.status)

        // Non-active DB task cancellation write failure must return false.
        h.db.saveTask(
            TaskRecord(
                id = "t_db_pending", source = TaskSource.MCP.wire, instruction = "数据库任务",
                status = TaskStatus.RUNNING, createdAt = 5L, startedAt = 5L,
            )
        )
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_task_cancel BEFORE UPDATE ON tasks WHEN OLD.id = 't_db_pending' " +
                "BEGIN SELECT RAISE(ABORT, 'cancel write failed'); END"
        )
        assertFalse(h.taskEngine.cancelTaskById("t_db_pending", "mcp_stop"))
        assertEquals(TaskStatus.RUNNING, h.db.getTask("t_db_pending")?.status)
        h.db.writableDatabase.execSQL("DROP TRIGGER fail_task_cancel")
        assertTrue(h.taskEngine.cancelTaskById("t_db_pending", "mcp_stop"))
        assertEquals(TaskStatus.CANCELLED, h.db.getTask("t_db_pending")?.status)
    }

    // ------------------------------------------------------------------
    // H5-02: external tool deadline budget shared through internal paths
    // ------------------------------------------------------------------

    @Test
    fun h502ExternalToolSharedDeadlineBoundsWaitToggleRefreshAndRestore() {
        val clock = AtomicLong(1_000_000L)
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = { clock.get() },
            pause = { ms -> clock.addAndGet(ms) },
        )
        // 1) Initial capture consumes 90ms of a 100ms budget; internal wait_for must use the
        // remaining ~10ms instead of a fresh full 3000ms wait.
        val start = clock.get()
        val deadline = start + 100L
        val waitCaptures = AtomicInteger(0)
        h.service.captureOverride = {
            if (waitCaptures.getAndIncrement() == 0) {
                clock.addAndGet(90)
                CaptureResult.Ok(h.service.current)
            } else {
                clock.addAndGet(20)
                CaptureResult.Ok(h.service.current)
            }
        }
        val waited = runBlocking {
            h.agent.executeExternalTool(
                call = ModelToolCall(
                    "c_wait", "wait_for",
                    buildJsonObject {
                        put("snapshotId", "s1")
                        put("text", "绝不存在的目标")
                        put("timeoutMs", 3000)
                    },
                ),
                settings = h.settings.state.value,
                expectedSnapshotId = "s1",
                deadlineElapsedMs = deadline,
            )
        }
        assertEquals("timeout", waited.status)
        assertFalse(waited.ok)
        assertTrue("must not wait full 3000ms, clock=${clock.get() - start}", clock.get() - start < 1000L)
        assertEquals(2, waitCaptures.get())

        // 2) Toggle refresh after the budget expired must stop without dispatching a toggle.
        clock.set(2_000_000L)
        val toggleDeadline = clock.get() + 100L
        val wlan = ScreenElement(
            1, "WLAN", "", "", "id/wlan", "android.widget.Switch",
            Rect(0, 0, 100, 100),
            clickable = true, longClickable = false, scrollable = false, editable = false,
            checkable = true, checked = false, enabled = true, packageName = "com.android.settings",
        )
        val toggleSnap = snapshot().copy(elements = listOf(wlan), secureProbed = true)
        h.service.current = toggleSnap
        h.service.actions.clear()
        val toggleCaptures = AtomicInteger(0)
        h.service.captureOverride = {
            if (toggleCaptures.getAndIncrement() == 0) {
                clock.addAndGet(95)
                CaptureResult.Ok(toggleSnap)
            } else {
                clock.addAndGet(10)
                CaptureResult.Ok(toggleSnap)
            }
        }
        val toggled = runBlocking {
            h.agent.executeExternalTool(
                call = ModelToolCall(
                    "c_toggle", "set_toggle",
                    buildJsonObject {
                        put("snapshotId", "s1")
                        put("elementId", 1)
                        put("value", true)
                    },
                ),
                settings = h.settings.state.value,
                expectedSnapshotId = "s1",
                deadlineElapsedMs = toggleDeadline,
            )
        }
        assertEquals("timeout", toggled.status)
        assertTrue("expired refresh must not dispatch toggle: ${h.service.actions}", h.service.actions.isEmpty())
        assertTrue(toggleCaptures.get() >= 2)

        // 3) Foreground restore carries the same absolute deadline and stops when it expires.
        clock.set(3_000_000L)
        h.service.current = snapshot()
        h.service.foregroundOverride = h.service.packageName
        h.service.lastRestoreDeadline = null
        h.service.lastRestoreGuardDeadline = null
        h.service.lastRestoreGuardExpired = null
        h.service.restoreHook = { clock.addAndGet(60) }
        val restoreDeadline = clock.get() + 100L
        var cancelProbe = 0
        val restored = runBlocking {
            h.agent.executeExternalTool(
                call = ModelToolCall(
                    "c_tap", "tap",
                    buildJsonObject {
                        put("snapshotId", "s1")
                        put("elementId", 1)
                    },
                ),
                settings = h.settings.state.value,
                expectedPackage = "com.android.settings",
                expectedSnapshotId = "s1",
                deadlineElapsedMs = restoreDeadline,
                isCancelled = {
                    if (cancelProbe++ == 0) clock.addAndGet(50)
                    false
                },
            )
        }
        assertEquals("timeout", restored.status)
        assertEquals(restoreDeadline, h.service.lastRestoreDeadline)
        assertEquals(restoreDeadline, h.service.lastRestoreGuardDeadline)
        assertEquals(true, h.service.lastRestoreGuardExpired)
        h.service.foregroundOverride = null
        h.service.restoreHook = null
    }

    // ------------------------------------------------------------------
    // H5-03: cancel during STARTING prevents start and stays queryable
    // ------------------------------------------------------------------

    @Test
    fun h503CancelWhileStartingPreventsExecutionAndKeepsStatusQueryable() {
        val provider = ScriptedProvider(listOf({ finishDecision("完成") }))
        val h = harness(provider, wireGateRelease = false)
        assertTrue(h.gate.tryAcquire("blocker"))
        val queued = reserveAndSubmit(h, "K_start", "执行任务", queueIfBusy = true)
        assertTrue("queued=$queued", queued.startsWith("queued:"))
        val id = queued.substringAfter(':')
        val atHook = CountDownLatch(1)
        val releaseHook = CountDownLatch(1)
        h.taskEngine.beforeIdempotencyBindHook = {
            atHook.countDown()
            if (!releaseHook.await(5, TimeUnit.SECONDS)) error("release timeout")
        }
        h.gate.release("blocker")
        val drainDone = CountDownLatch(1)
        val drain = Thread({
            try {
                h.taskEngine.requestMcpQueueDrain()
            } finally {
                drainDone.countDown()
            }
        }, "drain-h503").apply { isDaemon = true; start() }
        assertTrue("starting hook must be reached", atHook.await(3, TimeUnit.SECONDS))
        // STARTING window: status/await/same-key reuse are all deterministic and queryable.
        val startingStatus = h.taskEngine.statusFor(id)
        assertNotNull(startingStatus)
        assertEquals("queued", startingStatus!!.status)
        assertFalse(startingStatus.terminal)
        assertNotNull(runBlocking { h.taskEngine.awaitStatus(id, 0) })
        val reusedWhileStarting = reserveAndSubmit(h, "K_start", "执行任务", queueIfBusy = true)
        assertEquals("reused:$id:queued", reusedWhileStarting)
        // Cancel while STARTING -> terminal cancelled immediately, no action ever dispatched.
        assertTrue(h.taskEngine.cancelTaskById(id, "mcp_stop"))
        val cancelled = h.taskEngine.statusFor(id)
        assertEquals("cancelled", cancelled?.status)
        assertTrue(cancelled?.terminal == true)
        assertEquals("cancelled", runBlocking { h.taskEngine.awaitStatus(id, 0) }?.status)
        releaseHook.countDown()
        assertTrue("drain must finish", drainDone.await(3, TimeUnit.SECONDS))
        drain.join(2_000)
        assertFalse(drain.isAlive)
        assertTrue("cancelled STARTING task must not run provider", provider.decideCalls.get() == 0)
        assertTrue("cancelled STARTING task must not touch device: ${h.service.actions}", h.service.actions.isEmpty())
        assertEquals(
            "H5-03/H6-02: cancelled pre-start admission stays a terminal CANCELLED row",
            TaskStatus.CANCELLED,
            h.db.getTask(id)?.status,
        )
        assertEquals("cancelled", h.taskEngine.statusFor(id)?.status)
        val retrySameKey = reserveAndSubmit(h, "K_start", "执行任务", queueIfBusy = true)
        assertEquals("reused:$id:cancelled", retrySameKey)
        assertEquals(0, provider.decideCalls.get())
    }

    // ------------------------------------------------------------------
    // H5-04: late automation finalize cannot overwrite newer shared record
    // ------------------------------------------------------------------

    @Test
    fun h504LateAutomationFinalizeNeverOverwritesNewRecord() {
        val h = harness(ScriptedProvider(listOf({ finishDecision() })))
        val wfA = WorkflowDefinition(
            id = "wf_A", name = "流程甲",
            steps = listOf(WorkflowStep(id = "sA", type = "press_key", key = "back", label = "返回")),
        )
        val wfB = WorkflowDefinition(
            id = "wf_B", name = "流程乙",
            steps = listOf(WorkflowStep(id = "sB", type = "press_key", key = "home", label = "桌面")),
        )
        h.db.saveWorkflow(wfA)
        h.db.saveWorkflow(wfB)
        val actionEntered = CountDownLatch(1)
        val allowAction = CountDownLatch(1)
        val firstAction = AtomicBoolean(true)
        h.service.actionHook = { kind ->
            if (kind == "key:back" && firstAction.compareAndSet(true, false)) {
                actionEntered.countDown()
                if (!allowAction.await(5, TimeUnit.SECONDS)) error("action release timeout")
            }
        }
        val finalizeEntered = CountDownLatch(1)
        val releaseFinalize = CountDownLatch(1)
        val firstFinalize = AtomicBoolean(true)
        h.taskEngine.beforeAutomationFinalizeRecordHook = {
            if (firstFinalize.compareAndSet(true, false)) {
                finalizeEntered.countDown()
                if (!releaseFinalize.await(5, TimeUnit.SECONDS)) error("finalize release timeout")
            }
        }
        val submitResult = AtomicReference<SubmitResult?>()
        val submitA = Thread({
            submitResult.set(h.taskEngine.submit("执行 ${wfA.name}", TaskSource.AUTOMATION))
        }, "submit-A").apply { isDaemon = true; start() }
        assertTrue(actionEntered.await(3, TimeUnit.SECONDS))
        val idA = h.taskEngine.current.value?.id
        assertNotNull(idA)
        allowAction.countDown()
        assertTrue("A finalize must pause in pre-published branch", finalizeEntered.await(3, TimeUnit.SECONDS))
        // Gate is released before onFinished: B starts and completes while A's late callback is paused.
        val bResult = h.taskEngine.submit("执行 ${wfB.name}", TaskSource.AUTOMATION)
        assertTrue("B start=$bResult", bResult is SubmitResult.Started)
        val idB = (bResult as SubmitResult.Started).taskId
        waitUntil(5_000L) { h.db.getTask(idB)?.status == TaskStatus.SUCCEEDED }
        val bBefore = h.db.getTask(idB)!!
        assertTrue(bBefore.steps.isNotEmpty())
        assertEquals("wf_B", bBefore.workflowId)
        releaseFinalize.countDown()
        submitA.join(5_000)
        assertFalse(submitA.isAlive)
        val resolvedIdA = idA ?: (submitResult.get() as? SubmitResult.Started)?.taskId
        assertNotNull(resolvedIdA)
        waitUntil(5_000L) { h.db.getTask(resolvedIdA!!)?.status == TaskStatus.SUCCEEDED }
        val bAfter = h.db.getTask(idB)!!
        assertEquals(TaskStatus.SUCCEEDED, bAfter.status)
        assertTrue("B terminal steps must stay persisted: ${bAfter.steps}", bAfter.steps.isNotEmpty())
        assertEquals("wf_B", bAfter.workflowId)
        assertEquals(idB, h.taskEngine.current.value?.id)
        assertEquals("wf_B", h.taskEngine.current.value?.workflowId)
    }

    // ------------------------------------------------------------------
    // H5-05: late cancel observer cannot revive terminal state or block queue
    // ------------------------------------------------------------------

    @Test
    fun h505LateCancelNotificationCannotReviveTerminalState() {
        val h = harness(ScriptedProvider(listOf({ finishDecision() })))
        val wfA = WorkflowDefinition(
            id = "wf_A2", name = "流程甲二",
            steps = listOf(WorkflowStep(id = "sA", type = "press_key", key = "back", label = "返回")),
        )
        val wfB = WorkflowDefinition(
            id = "wf_B2", name = "流程乙二",
            steps = listOf(WorkflowStep(id = "sB", type = "press_key", key = "home", label = "桌面")),
        )
        h.db.saveWorkflow(wfA)
        h.db.saveWorkflow(wfB)
        val actionEntered = CountDownLatch(1)
        val allowAction = CountDownLatch(1)
        val firstAction = AtomicBoolean(true)
        h.service.actionHook = { kind ->
            if (kind == "key:back" && firstAction.compareAndSet(true, false)) {
                actionEntered.countDown()
                if (!allowAction.await(5, TimeUnit.SECONDS)) error("action release timeout")
            }
        }
        val submitA = Thread({ h.taskEngine.submit("执行 ${wfA.name}", TaskSource.AUTOMATION) }, "submit-A2")
            .apply { isDaemon = true; start() }
        assertTrue(actionEntered.await(3, TimeUnit.SECONDS))
        val idA = h.taskEngine.current.value?.id
        assertNotNull(idA)
        val cancelSnapshot = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        h.runner.afterCancelObserverSnapshotHook = {
            cancelSnapshot.countDown()
            if (!releaseCancel.await(5, TimeUnit.SECONDS)) error("cancel release timeout")
        }
        val cancelThread = Thread({
            h.taskEngine.cancelTaskById(idA!!, "mcp_stop")
        }, "cancel-A2").apply { isDaemon = true; start() }
        assertTrue("cancel observer must capture RUNNING snapshot", cancelSnapshot.await(3, TimeUnit.SECONDS))
        allowAction.countDown()
        waitUntil(5_000L) {
            val cur = h.taskEngine.current.value
            cur != null && cur.id == idA && !cur.isActive
        }
        releaseCancel.countDown()
        cancelThread.join(5_000)
        submitA.join(5_000)
        assertFalse(cancelThread.isAlive)
        assertFalse(submitA.isAlive)
        val afterCancel = h.taskEngine.current.value
        assertEquals(idA, afterCancel?.id)
        assertEquals(TaskStatus.CANCELLED, afterCancel?.status)
        assertFalse("terminal state must not be revived as busy", h.taskEngine.isBusy)
        // Queue/task flow continues after the late notification.
        val next = h.taskEngine.submit("执行 ${wfB.name}", TaskSource.AUTOMATION)
        assertTrue("next task must start after terminal cancel, got=$next", next is SubmitResult.Started)
        val idB = (next as SubmitResult.Started).taskId
        waitUntil(5_000L) { h.db.getTask(idB)?.status == TaskStatus.SUCCEEDED }
        assertFalse(h.taskEngine.isBusy)
    }

    // ------------------------------------------------------------------
    // H5-07: deadline paths keep pendingVerify for real dispatched side effects
    // ------------------------------------------------------------------

    @Test
    fun h507DeadlinePreservesPendingVerifyOnlyForRealDispatchedActions() {
        val clock = AtomicLong(1_000_000L)
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = { clock.get() },
            pause = { ms -> clock.addAndGet(ms) },
        )
        val repeatWf = WorkflowDefinition(
            id = "wf_pending_repeat",
            name = "派发后块超时",
            policy = WorkflowPolicy(maxDurationMs = 120_000),
            steps = listOf(
                WorkflowStep(
                    id = "r1", type = "repeat", label = "块",
                    repeat = RepeatSpec(mode = "count", count = 2, timeoutMs = 500, intervalMs = 100),
                    steps = listOf(
                        WorkflowStep(
                            id = "s1", type = "press_key", key = "back", label = "返回",
                            waitAfterMs = 1_000, retry = 0,
                        )
                    ),
                )
            ),
        )
        val repeatFinished = CompletableDeferred<ActiveRunState>()
        assertTrue(h.runner.run(repeatWf, recordRun = false, onFinished = { repeatFinished.complete(it) }) is RunStart.Started)
        val repeatState = runBlocking { withTimeout(10_000) { repeatFinished.await() } }
        assertEquals(TaskStatus.FAILED, repeatState.status)
        assertEquals("repeat_timeout", repeatState.errorCode)
        assertTrue("dispatched timeout must stay pendingVerify", repeatState.pendingVerify)
        assertTrue("pending hint missing: ${repeatState.error}", repeatState.error?.contains("人工核实") == true)
        assertTrue(repeatState.steps.any { it.postcheck.contains("已派发") || it.error?.contains("人工核实") == true })

        // wait_for timeout is read-only: no pendingVerify / artificial human-check hint.
        clock.set(2_000_000L)
        val waitWf = WorkflowDefinition(
            id = "wf_wait_ro",
            name = "等待超时",
            policy = WorkflowPolicy(maxDurationMs = 120_000),
            steps = listOf(
                WorkflowStep(
                    id = "w1", type = "wait_for", label = "等待",
                    expect = Feature(type = "visible_text", text = "不会出现"),
                    timeoutMs = 500, retry = 0,
                )
            ),
        )
        val waitFinished = CompletableDeferred<ActiveRunState>()
        assertTrue(h.runner.run(waitWf, recordRun = false, onFinished = { waitFinished.complete(it) }) is RunStart.Started)
        val waitState = runBlocking { withTimeout(10_000) { waitFinished.await() } }
        assertEquals(TaskStatus.FAILED, waitState.status)
        assertFalse("read-only wait_for timeout must not set pendingVerify", waitState.pendingVerify)
        assertFalse(waitState.error?.contains("人工核实") == true)

        // toggle no-op is not a dispatch: deadline during post-delay stays undispatched.
        clock.set(3_000_000L)
        val wlan = ScreenElement(
            1, "WLAN", "", "", "id/wlan", "android.widget.Switch",
            Rect(0, 0, 100, 100),
            clickable = true, longClickable = false, scrollable = false, editable = false,
            checkable = true, checked = true, enabled = true, packageName = "com.android.settings",
        )
        h.service.current = snapshot().copy(elements = listOf(wlan), secureProbed = true)
        val noopWf = WorkflowDefinition(
            id = "wf_noop",
            name = "开关无操作超时",
            policy = WorkflowPolicy(
                maxDurationMs = 120_000, changeGranted = true, securityGranted = true,
                sendGranted = true, deleteGranted = true, moneyGranted = true,
            ),
            steps = listOf(
                WorkflowStep(
                    id = "r_noop", type = "repeat", label = "块",
                    repeat = RepeatSpec(mode = "count", count = 1, timeoutMs = 500, intervalMs = 100),
                    steps = listOf(
                        WorkflowStep(
                            id = "t1", type = "set_toggle", label = "保持开",
                            target = Selector(text = "WLAN"), value = true,
                            waitAfterMs = 1_000, retry = 0,
                        )
                    ),
                )
            ),
        )
        val noopFinished = CompletableDeferred<ActiveRunState>()
        assertTrue(h.runner.run(noopWf, recordRun = false, onFinished = { noopFinished.complete(it) }) is RunStart.Started)
        val noopState = runBlocking { withTimeout(10_000) { noopFinished.await() } }
        assertEquals(TaskStatus.FAILED, noopState.status)
        assertFalse("toggle no-op must not set pendingVerify", noopState.pendingVerify)
        assertTrue("noop should not click toggle: ${h.service.actions}", h.service.actions.none { it.startsWith("toggle:") })
    }

    // ------------------------------------------------------------------
    // H5-08: idempotency release delete failure marks unusable and wakes waiters
    // ------------------------------------------------------------------

    @Test
    fun h508IdempotencyDeleteFailureDoesNotHangSameKeyWaitersOrReplay() {
        val h = harness(ScriptedProvider(listOf({ finishDecision() })))
        h.db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_idem_delete BEFORE DELETE ON mcp_idempotency " +
                "BEGIN SELECT RAISE(ABORT, 'delete failed'); END"
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val submits = AtomicInteger(0)
        val first = AtomicReference<String?>()
        val preferredId = AtomicReference<String?>()
        val t1 = Thread({
            first.set(
                h.idempotency.runReserved<String>(
                    key = "K_del",
                    submit = { preferred ->
                        preferredId.set(preferred)
                        submits.incrementAndGet()
                        entered.countDown()
                        if (!release.await(3, TimeUnit.SECONDS)) error("release timeout")
                        "error:busy"
                    },
                    taskIdOf = { null },
                    findStatus = { null },
                    onReuse = { id, _ -> "reuse:$id" },
                    onUnavailable = { id -> "unavailable:$id" },
                )
            )
        }, "idem-t1").apply { isDaemon = true; start() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val second = AtomicReference<String?>()
        val t2 = Thread({
            second.set(
                h.idempotency.runReserved<String>(
                    key = "K_del",
                    submit = { error("must not submit twice") },
                    taskIdOf = { "x" },
                    findStatus = { null },
                    onReuse = { id, _ -> "reuse:$id" },
                    onUnavailable = { id -> "unavailable:$id" },
                )
            )
        }, "idem-t2").apply { isDaemon = true; start() }
        Thread.sleep(100)
        assertTrue("same-key waiter should wait for in-flight submit", t2.isAlive)
        release.countDown()
        t1.join(2_000)
        t2.join(2_000)
        assertFalse(t1.isAlive)
        assertFalse("same-key waiter must wake after delete failure", t2.isAlive)
        val unavailable = second.get()
        assertTrue("expected explicit unavailable, got=$unavailable", unavailable?.startsWith("unavailable:") == true)
        val taskId = unavailable!!.substringAfter("unavailable:")
        assertEquals("preferred id must be preserved for the original caller", preferredId.get(), taskId)
        assertEquals(
            "H5-08: original caller must receive explicit unavailable, not a normal business failure",
            "unavailable:$taskId",
            first.get(),
        )
        assertEquals(
            "unavailable:$taskId",
            h.idempotency.runReserved<String>(
                key = "K_del",
                submit = { error("must not replay") },
                taskIdOf = { "x" },
                findStatus = { null },
                onReuse = { id, _ -> "reuse:$id" },
                onUnavailable = { id -> "unavailable:$id" },
            ),
        )
        assertEquals(1, submits.get())
        assertTrue("occupancy must stay persisted fail-closed", h.db.loadMcpIdempotencyRecords().any { it.key == "K_del" })

        // After the fault is removed, TTL pruning can delete the unusable occupancy and free the key.
        h.db.writableDatabase.execSQL("DROP TRIGGER fail_idem_delete")
        val future = System.currentTimeMillis() + 25 * 3600_000L
        val prunedStore = McpIdempotencyStore(
            clock = { future },
            persistence = DbMcpIdempotencyPersistence(h.db),
            idGenerator = { "t_after_prune" },
        )
        val retried = prunedStore.runReserved<String>(
            key = "K_del",
            submit = { "started:${it}" },
            taskIdOf = { value -> value.substringAfter(':') },
            findStatus = { null },
            onReuse = { id, _ -> "reuse:$id" },
            onUnavailable = { id -> "unavailable:$id" },
        )
        assertEquals("started:t_after_prune", retried)
    }

    // ------------------------------------------------------------------
    // M5-03: deferred append cleanup only after successful new admission
    // ------------------------------------------------------------------

    @Test
    fun m503BusySubmitDoesNotClearOtherInstanceDeferredInstructions() {
        val provider = ScriptedProvider(listOf({ finishDecision("追加完成") }))
        val h = harness(provider)
        val wfA = WorkflowDefinition(
            id = "wf_deferred", name = "流程追加",
            steps = listOf(WorkflowStep(id = "sA", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wfA)
        val actionEntered = CountDownLatch(1)
        val allowAction = CountDownLatch(1)
        val firstAction = AtomicBoolean(true)
        h.service.actionHook = { kind ->
            if (kind == "key:back" && firstAction.compareAndSet(true, false)) {
                actionEntered.countDown()
                if (!allowAction.await(5, TimeUnit.SECONDS)) error("action release timeout")
            }
        }
        val submitA = Thread({ h.taskEngine.submit("执行 ${wfA.name}", TaskSource.AUTOMATION) }, "submit-A3")
            .apply { isDaemon = true; start() }
        assertTrue(actionEntered.await(3, TimeUnit.SECONDS))
        val idA = h.taskEngine.current.value?.id
        assertNotNull(idA)
        assertTrue("append must be accepted while A active", h.taskEngine.appendInstruction(idA, "追加任务"))
        val gateEntered = CountDownLatch(1)
        val releaseGate = CountDownLatch(1)
        h.runner.beforeGateReleaseHook = {
            gateEntered.countDown()
            if (!releaseGate.await(5, TimeUnit.SECONDS)) error("gate release timeout")
        }
        allowAction.countDown()
        assertTrue("A must reach terminal-published gate window", gateEntered.await(3, TimeUnit.SECONDS))
        assertTrue("A terminal published but gate still held", h.gate.isHeld())
        val bResult = h.taskEngine.submit("任务B", TaskSource.APP)
        assertTrue("B must be Busy while A still holds gate, got=$bResult", bResult is SubmitResult.Busy)
        releaseGate.countDown()
        submitA.join(5_000)
        assertFalse(submitA.isAlive)
        waitUntil(5_000L) {
            h.db.listTasks().any { it.instruction == "追加任务" && it.status.isTerminal }
        }
        val deferredTask = h.db.listTasks().first { it.instruction == "追加任务" }
        assertTrue(deferredTask.status == TaskStatus.SUCCEEDED || deferredTask.status == TaskStatus.DONE_UNVERIFIED)
        assertEquals(1, provider.decideCalls.get())
    }

    // ------------------------------------------------------------------
    // M5-06: unverified launch arguments never leak through three exits
    // ------------------------------------------------------------------

    @Test
    fun m506UnverifiedQuotedLaunchNeverReachesErrorSummaryStepsOrAudit() {
        val provider = ScriptedProvider(listOf({ launchAppDecision("“TOPSECRET”") }))
        val h = harness(provider)
        h.service.actionFailure = { kind ->
            if (kind.startsWith("launch:")) ActionResult.Failure("找不到可启动的 App: TOPSECRET") else null
        }
        val submitted = h.taskEngine.submit("执行测试任务", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        awaitTerminal(h, id, 10)
        val saved = h.db.getTask(id)!!
        val combined = buildString {
            append(saved.error.orEmpty()).append('\n')
            append(saved.resultSummary.orEmpty()).append('\n')
            saved.steps.forEach { step ->
                append(step.actionJson).append('|')
                append(step.actionSummary).append('|')
                append(step.targetSummary).append('|')
                append(step.error.orEmpty()).append('\n')
            }
            h.db.listAudit(100).forEach { entry ->
                append(entry.targetApp).append('|').append(entry.summary).append('\n')
            }
        }
        assertFalse("raw unverified token leaked: $combined", combined.contains("TOPSECRET"))
        assertTrue("expected fixed template/placeholder in persisted data: $combined", combined.contains("未验证应用"))
        assertTrue("task must fail via fixed template, error=${saved.error}", saved.error?.contains("未验证应用") == true)
    }

    @Test
    fun m506VerifiedLaunchWithExtraUnverifiedAppRecordsOnlyCanonicalPackage() {
        val context = app()
        addLauncherActivity(context, "com.android.settings")
        val provider = ScriptedProvider(
            listOf(
                { launchAppDecision("TOPSECRET", "com.android.settings") },
                { finishDecision("已打开设置") },
            )
        )
        var recording: RecordingController? = null
        val h = harness(
            provider,
            onStepRecorded = { event -> recording?.onStepEvent(event) },
        )
        val controller = RecordingController(
            object : SegmentSink {
                override fun saveSegment(segment: RecordedSegment) {
                    h.db.saveSegment(segment)
                }
            }
        )
        recording = controller
        controller.start("phone")
        val submitted = h.taskEngine.submit("执行打开设置任务", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        awaitTerminal(h, id, 10)
        val saved = h.db.getTask(id)!!
        val launchStep = saved.steps.firstOrNull { it.actionJson.contains("launch_app") }
        assertNotNull("launch step not persisted: ${saved.steps}", launchStep)
        assertTrue("verified canonical package should persist: ${launchStep!!.actionJson}", launchStep.actionJson.contains("com.android.settings"))
        assertFalse("extra unverified app must be discarded: ${launchStep.actionJson}", launchStep.actionJson.contains("TOPSECRET"))
        assertFalse("extra unverified app key must be discarded: ${launchStep.actionJson}", launchStep.actionJson.contains("\"app\""))
        val segment = controller.stop()
        assertNotNull("recording segment must be saved", segment)
        val storedSegment = h.db.listSegments().firstOrNull { it.id == segment!!.id }
        assertNotNull(storedSegment)
        val recordedText = buildString {
            storedSegment!!.actions.forEach { action ->
                append(action.argsJson.orEmpty()).append('|')
                append(action.summary).append('|')
                append(action.targetSummary).append('|')
                append(action.workflowStep?.packageName.orEmpty()).append('|')
                append(action.workflowStep?.label.orEmpty()).append('\n')
            }
        }
        assertFalse("recording must not contain unverified raw app: $recordedText", recordedText.contains("TOPSECRET"))
        assertTrue("recording must keep canonical package: $recordedText", recordedText.contains("com.android.settings"))
    }

    // ------------------------------------------------------------------
    // M5-07: blocked hit package propagation / records / launch attribution
    // ------------------------------------------------------------------

    @Test
    fun m507PreconditionBlockPreservesHitPackageInResultStepAndAudit() {
        val h = harness(ScriptedProvider(listOf({ finishDecision() })))
        h.service.captureOverride = { CaptureResult.Blocked("com.tencent.mm", "protected_app", "微信硬保护") }
        val wf = WorkflowDefinition(
            id = "wf_pre_block", name = "前置阻断",
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "press_key", key = "back", label = "返回",
                    precondition = Feature(type = "visible_text", text = "目标"),
                )
            ),
        )
        val finished = CompletableDeferred<ActiveRunState>()
        assertTrue(h.runner.run(wf, recordRun = false, onFinished = { finished.complete(it) }) is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals(TaskStatus.FAILED, state.status)
        assertEquals("protected_app", state.errorCode)
        val step = state.steps.firstOrNull { it.result == "failed" }
        assertNotNull("blocked step must be recorded: ${state.steps}", step)
        assertEquals("com.tencent.mm", step!!.targetSummary)
        val audit = h.db.listAudit(100).firstOrNull { it.actionType == "press_key" && it.decision == "blocked_protected_app" }
        assertNotNull("blocked audit missing: ${h.db.listAudit(100)}", audit)
        assertEquals("com.tencent.mm", audit!!.targetApp)
    }

    @Test
    fun m507ExpectCheckedBlockPreservesHitPackageAndPendingVerify() {
        val h = harness(ScriptedProvider(listOf({ finishDecision() })))
        val wlan = ScreenElement(
            1, "WLAN", "", "", "id/wlan", "android.widget.Switch",
            Rect(0, 0, 100, 100),
            clickable = true, longClickable = false, scrollable = false, editable = false,
            checkable = true, checked = false, enabled = true, packageName = "com.android.settings",
        )
        val snap = snapshot().copy(elements = listOf(wlan), secureProbed = true)
        h.service.current = snap
        val captures = AtomicInteger(0)
        h.service.captureOverride = {
            if (captures.getAndIncrement() == 0) CaptureResult.Ok(snap)
            else CaptureResult.Blocked("com.tencent.mm", "protected_app", "微信硬保护")
        }
        val wf = WorkflowDefinition(
            id = "wf_toggle_block", name = "开关后置阻断",
            policy = WorkflowPolicy(
                changeGranted = true, securityGranted = true, sendGranted = true,
                deleteGranted = true, moneyGranted = true,
            ),
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "set_toggle", label = "打开WLAN",
                    target = Selector(text = "WLAN"), value = true,
                    timeoutMs = 500, waitAfterMs = 0, retry = 0,
                )
            ),
        )
        val finished = CompletableDeferred<ActiveRunState>()
        assertTrue(h.runner.run(wf, recordRun = false, onFinished = { finished.complete(it) }) is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals(TaskStatus.FAILED, state.status)
        assertEquals("error=${state.error} steps=${state.steps}", "protected_app", state.errorCode)
        assertTrue("dispatched toggle must keep pendingVerify", state.pendingVerify)
        assertTrue("pending hint missing: ${state.error}", state.error?.contains("人工核实") == true)
        val step = state.steps.firstOrNull { it.result == "failed" }
        assertNotNull("blocked step must be recorded: ${state.steps}", step)
        assertEquals("com.tencent.mm", step!!.targetSummary)
        val audit = h.db.listAudit(100).firstOrNull { it.actionType == "set_toggle" && it.decision == "blocked_protected_app" }
        assertNotNull("blocked audit missing: ${h.db.listAudit(100)}", audit)
        assertEquals("com.tencent.mm", audit!!.targetApp)
        assertTrue("toggle should have been dispatched once: ${h.service.actions}", h.service.actions.any { it.startsWith("toggle:") || it.startsWith("tapElement:") })
    }

    @Test
    fun m507LaunchPackagePlusAppEqualToSceneHitKeepsScenePackageInAudit() {
        val context = app()
        addLauncherActivity(context, "com.android.settings")
        val provider = ScriptedProvider(
            listOf(
                { launchAppDecision("com.tencent.mm", "com.android.settings") },
                { finishDecision("被阻断") },
            )
        )
        val h = harness(provider)
        h.service.actionFailure = { kind ->
            if (kind.startsWith("launch:")) {
                ActionResult.Blocked("com.tencent.mm", "protected_app", "微信（com.tencent.mm）硬保护")
            } else null
        }
        val submitted = h.taskEngine.submit("执行打开设置任务", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        awaitTerminal(h, id, 8)
        val audits = h.db.listAudit(100).filter { it.actionType == "launch_app" }
        val blocked = audits.filter { it.decision == "blocked_protected_app" }
        assertTrue("expected blocked launch audit: $audits", blocked.isNotEmpty())
        assertEquals("com.tencent.mm", blocked.last().targetApp)
        assertTrue(
            "planned launch package must not overwrite scene hit: $audits",
            audits.none { it.targetApp == "com.android.settings" && it.decision == "blocked_protected_app" },
        )
    }

    // ------------------------------------------------------------------
    // M5-08: completed/terminal memory state and NEEDS_USER cancellation
    // ------------------------------------------------------------------

    @Test
    fun m508MemoryTerminalCancelNeverFallsBackToStaleRunningDbRow() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("完成") })))
        val submitted = h.taskEngine.submit("执行任务", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        val terminal = awaitTerminal(h, id, 8)
        val terminalStatus = TaskStatus.from(terminal!!.status)
        assertTrue(terminalStatus.isTerminal)
        // Simulate DB lag: memory already terminal while persisted row still RUNNING.
        h.db.saveTask(h.db.getTask(id)!!.copy(status = TaskStatus.RUNNING, finishedAt = null))
        assertFalse("memory terminal must reject cancel", h.taskEngine.cancelTaskById(id, "mcp_stop"))
        assertEquals("cancel must not mutate stale DB row", TaskStatus.RUNNING, h.db.getTask(id)?.status)
        assertEquals(terminalStatus, TaskStatus.from(h.taskEngine.statusFor(id)?.status))

        // DB-only terminal rows are never overwritten by conditional atomic update.
        h.db.saveTask(
            TaskRecord(
                id = "t_db_done", source = TaskSource.MCP.wire, instruction = "已完成",
                status = TaskStatus.SUCCEEDED, createdAt = 1L, startedAt = 1L, finishedAt = 2L,
            )
        )
        assertFalse(h.taskEngine.cancelTaskById("t_db_done", "mcp_stop"))
        assertEquals(TaskStatus.SUCCEEDED, h.db.getTask("t_db_done")?.status)
        assertTrue(h.taskEngine.statusFor("t_db_done")?.terminal == true)
    }

    @Test
    fun m508NeedsUserCancelClearsCurrentHoldConfirmationAndReturnsRealReceipt() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("完成") })))
        h.service.current = snapshot().copy(hasSensitiveField = true)
        val submitted = h.taskEngine.submit("执行敏感页任务", TaskSource.APP)
        assertTrue(submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        waitUntil(5_000L) {
            h.db.getTask(id)?.status == TaskStatus.NEEDS_USER &&
                h.taskEngine.current.value?.status == TaskStatus.NEEDS_USER
        }
        Thread.sleep(100)
        val choice = AtomicReference<ConfirmationChoice?>()
        val confirmThread = Thread({
            choice.set(
                runBlocking {
                    h.confirmation.request(
                        ConfirmationRequest(
                            title = "确认", targetApp = "设置", action = "删除", objectText = "x",
                            riskLabel = "删除", riskNote = "确认", taskId = id,
                        )
                    )
                }
            )
        }, "confirm-needs-user").apply { isDaemon = true; start() }
        waitUntil(2_000L) { h.confirmation.pending.value?.taskId == id }
        assertTrue(h.taskEngine.cancelTaskById(id, "mcp_stop"))
        confirmThread.join(2_000)
        assertFalse(confirmThread.isAlive)
        assertNull("cancelled NEEDS_USER must clear current state", h.taskEngine.current.value)
        assertNull("cancelled NEEDS_USER must cancel pending confirmation", h.confirmation.pending.value)
        assertEquals(ConfirmationChoice.CANCELLED, choice.get())
        assertEquals(TaskStatus.CANCELLED, h.db.getTask(id)?.status)
        val status = h.taskEngine.statusFor(id)
        assertEquals("cancelled", status?.status)
        assertTrue(status?.terminal == true)
        // Attention hold cleared: a new MCP task can start directly.
        val next = h.taskEngine.submitMcp("新任务", queueIfBusy = false)
        assertTrue("hold must be cleared after cancellation, got=$next", next is McpSubmitResult.Started)
        val nextId = (next as McpSubmitResult.Started).taskId
        awaitTerminal(h, nextId, 8)
    }

    // ------------------------------------------------------------------
    // M5-09: startup recovery failure is explicit and retried after DB recovers
    // ------------------------------------------------------------------

    @Test
    fun m509StartupRecoveryFailureReturnsUnavailableAndRecoversAfterRetry() {
        val context = app()
        val db = AppDatabase(context)
        db.saveTask(
            TaskRecord(
                id = "t_orphan", source = TaskSource.MCP.wire, instruction = "孤儿任务",
                status = TaskStatus.RUNNING, createdAt = 1L, startedAt = 1L,
            )
        )
        db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_recovery BEFORE UPDATE ON tasks WHEN OLD.id = 't_orphan' " +
                "BEGIN SELECT RAISE(ABORT, 'db busy'); END"
        )
        val h = harness(ScriptedProvider(listOf({ finishDecision("恢复完成") })), database = db)
        assertNotNull("recovery failure must be recorded", h.taskEngine.startupRecoveryUnavailable())
        assertNull("stale RUNNING orphan must not be reported", h.taskEngine.statusFor("t_orphan"))
        assertTrue(h.taskEngine.submitMcp("任务", queueIfBusy = false) is McpSubmitResult.Error)
        assertEquals(TaskStatus.RUNNING, db.getTask("t_orphan")?.status)

        db.writableDatabase.execSQL("DROP TRIGGER fail_recovery")
        val recovered = h.taskEngine.statusFor("t_orphan")
        assertNotNull(recovered)
        assertEquals("failed", recovered!!.status)
        assertEquals("interrupted", recovered.errorCode)
        assertTrue(recovered.terminal)
        assertEquals(TaskStatus.FAILED, db.getTask("t_orphan")?.status)
        assertNull(h.taskEngine.startupRecoveryUnavailable())
        val next = h.taskEngine.submitMcp("恢复后的任务", queueIfBusy = false)
        assertTrue("submit after recovery must work, got=$next", next is McpSubmitResult.Started)
        val nextId = (next as McpSubmitResult.Started).taskId
        awaitTerminal(h, nextId, 8)
    }

    // ------------------------------------------------------------------
    // H5-02: cross-deadline external tool results are never success
    // ------------------------------------------------------------------

    @Test
    fun h502ExternalDispatchCrossingDeadlineReturnsTimeoutWithDispatchFact() {
        val clock = AtomicLong(1_000_000L)
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = { clock.get() },
            pause = { ms -> clock.addAndGet(ms) },
        )
        h.service.current = snapshot()
        h.service.actionHook = { kind -> if (kind.startsWith("key:")) clock.addAndGet(300L) }
        val deadline = clock.get() + 100L
        val outcome = runBlocking {
            h.agent.executeExternalTool(
                call = ModelToolCall(
                    "c_key", "press_key",
                    buildJsonObject { put("snapshotId", "s1"); put("key", "back") },
                ),
                settings = h.settings.state.value,
                expectedSnapshotId = "s1",
                deadlineElapsedMs = deadline,
            )
        }
        assertFalse("cross-deadline dispatch must not be ok: $outcome", outcome.ok)
        assertEquals("timeout", outcome.status)
        assertTrue("real dispatch fact preserved", outcome.actionDispatched)
        assertTrue("unverified flag preserved", outcome.actionOutcomeUnknown)
        assertTrue(outcome.dispatchedObserved)
        assertTrue("message must require human verification: ${outcome.message}", outcome.message.contains("人工核实") || outcome.message.contains("未核实"))
    }

    @Test
    fun h502ExternalReadbackCrossingDeadlineReturnsTimeoutNotOk() {
        val clock = AtomicLong(2_000_000L)
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = { clock.get() },
            pause = { ms -> clock.addAndGet(ms) },
        )
        h.service.current = snapshot()
        val deadline = clock.get() + 1_000L
        h.service.captureOverride = {
            if (h.service.captureCount.get() >= 2) {
                clock.addAndGet(2_000L)
            }
            CaptureResult.Ok(h.service.current)
        }
        val outcome = runBlocking {
            h.agent.executeExternalTool(
                call = ModelToolCall(
                    "c_key2", "press_key",
                    buildJsonObject { put("snapshotId", "s1"); put("key", "back") },
                ),
                settings = h.settings.state.value,
                expectedSnapshotId = "s1",
                deadlineElapsedMs = deadline,
            )
        }
        assertFalse("late readback must not return ok: $outcome", outcome.ok)
        assertEquals("timeout", outcome.status)
        assertTrue(outcome.actionDispatched)
        assertTrue(outcome.actionOutcomeUnknown)
        assertNull("late readback must not echo stale snapshot", outcome.nextSnapshot)
        assertTrue(outcome.message.contains("人工核实") || outcome.message.contains("未核实"))
    }

    @Test
    fun h502ProductionLiveContextSetsExplicitDefaultDeadline() {
        val container = AppContainer(app())
        val nowBefore = SystemClock.elapsedRealtime()
        val batch = LiveCallCoordinator.QueuedBatch(
            sessionGeneration = 1L,
            connectionGeneration = 1L,
            sessionId = "live-default-deadline",
            calls = emptyList(),
            snapshot = null,
        )
        val ctx = container.realtimeSessionManager.currentToolContextForTest(batch, "call_default")
        val deadline = ctx.deadlineElapsedMs
        assertNotNull("production Live context must not have a null deadline", deadline)
        val expected = nowBefore + 10 * 60_000L
        val delta = kotlin.math.abs(deadline!! - expected)
        assertTrue("deadline=$deadline expected~$expected delta=$delta", delta < 10_000L)
        assertTrue("deadline must be in the future", deadline > nowBefore)
    }

    // ------------------------------------------------------------------
    // H5-03: cancellation during named automation STARTING/gate pause is effective
    // ------------------------------------------------------------------

    @Test
    fun h503NamedAutomationPausedBeforeGateCancelsWithNoAction() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val wf = WorkflowDefinition(
            id = "wf_h503_cancel", name = "取消流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wf)
        assertTrue(h.gate.tryAcquire("blocker"))
        val queued = h.taskEngine.submitMcp(
            "执行 ${wf.name}",
            queueIfBusy = true,
            preferredTaskId = "t_auto_h503",
        )
        assertTrue("queued=$queued", queued is McpSubmitResult.Queued)
        h.gate.onReleased = null
        h.gate.release("blocker")
        val atHook = CountDownLatch(1)
        val releaseHook = CountDownLatch(1)
        try {
            h.runner.beforeGateCheckHook = {
                if (Thread.currentThread().name == "drain-h503-auto") {
                    atHook.countDown()
                    if (!releaseHook.await(5, TimeUnit.SECONDS)) error("release hook timeout")
                }
            }
            val drainDone = CountDownLatch(1)
            val drain = Thread({
                try {
                    h.taskEngine.requestMcpQueueDrain()
                } finally {
                    drainDone.countDown()
                }
            }, "drain-h503-auto").apply { isDaemon = true; start() }
            assertTrue("must pause before gate check", atHook.await(3, TimeUnit.SECONDS))
            val before = h.taskEngine.statusFor(null)
            assertNotNull("omitted task_id must resolve latest task", before)
            val accepted = h.taskEngine.cancelTaskById(before!!.taskId, "mcp_stop")
            assertTrue("stop_task must be accepted during STARTING/gate pause", accepted)
            val after = h.taskEngine.statusFor(before.taskId)
            assertEquals("cancelled", after?.status)
            assertTrue("terminal receipt required", after?.terminal == true)
            releaseHook.countDown()
            assertTrue("drain must finish", drainDone.await(3, TimeUnit.SECONDS))
            drain.join(2_000)
            assertFalse(drain.isAlive)
            assertTrue("no device action after cancel: ${h.service.actions}", h.service.actions.isEmpty())
            assertEquals(0, h.provider.decideCalls.get())
            assertFalse("execution gate must be released", h.gate.isHeld())
            assertEquals("cancelled", h.taskEngine.statusFor("t_auto_h503")?.status)
            assertTrue(h.taskEngine.statusFor("t_auto_h503")?.terminal == true)
        } finally {
            h.runner.beforeGateCheckHook = null
            releaseHook.countDown()
        }
    }

    // ------------------------------------------------------------------
    // H5-06: accessibility collector exception paths mark read incomplete
    // ------------------------------------------------------------------

    @Test
    fun h506AccessibilityCollectorMarksPartialWindowReadsIncomplete() {
        val h = harness(ScriptedProvider(listOf({ finishDecision() })))
        val appType = android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
        val overlayType = android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        val ok = h.service.readVisibleWindows(
            listOf(
                DroidCueAccessibilityService.VisibleWindowProbe({ appType }, { "com.example.a" }),
                DroidCueAccessibilityService.VisibleWindowProbe({ overlayType }, { throw RuntimeException("overlay root") }),
            ),
        )
        assertTrue(ok.readOk)
        assertEquals(listOf("com.example.a"), ok.packages)
        val typeFailure = h.service.readVisibleWindows(
            listOf(DroidCueAccessibilityService.VisibleWindowProbe({ throw RuntimeException("type") }, { "com.example.a" })),
        )
        assertFalse("window.type exception must mark read incomplete", typeFailure.readOk)
        val rootFailure = h.service.readVisibleWindows(
            listOf(DroidCueAccessibilityService.VisibleWindowProbe({ appType }, { throw RuntimeException("root") })),
        )
        assertFalse("window.root exception must mark read incomplete", rootFailure.readOk)
        val blankPackage = h.service.readVisibleWindows(
            listOf(DroidCueAccessibilityService.VisibleWindowProbe({ appType }, { "   " })),
        )
        assertFalse("blank root package must mark read incomplete", blankPackage.readOk)
        val activeReadable = DroidCueAccessibilityService.VisibleWindowProbe(
            { appType }, { "com.huawei.browser" }, active = { true }, focused = { true },
        )
        val rootlessBackground = DroidCueAccessibilityService.VisibleWindowProbe(
            { appType }, { null }, active = { false }, focused = { false },
        )
        val withGhost = h.service.readVisibleWindows(listOf(rootlessBackground, activeReadable))
        assertTrue("inactive rootless background ghost must not poison a readable foreground", withGhost.readOk)
        assertEquals(listOf("com.huawei.browser"), withGhost.packages)
        val activeRootless = DroidCueAccessibilityService.VisibleWindowProbe(
            { appType }, { null }, active = { true }, focused = { false },
        )
        assertFalse(
            "active rootless window must still fail closed",
            h.service.readVisibleWindows(listOf(activeRootless, activeReadable)).readOk,
        )
    }

    // ------------------------------------------------------------------
    // H5-07: independent deadline sources, outer pending merge, onFail=continue
    // ------------------------------------------------------------------

    private fun repairedRepairRunner(onRepair: () -> Unit = {}): WorkflowAiRepairRunner =
        object : WorkflowAiRepairRunner {
            override suspend fun repair(
                request: WorkflowRepairRequest,
                callbacks: WorkflowRepairCallbacks,
            ): WorkflowRepairOutcome {
                onRepair()
                return WorkflowRepairOutcome.Repaired("已修复", "通过", 1)
            }
        }

    @Test
    fun h507RepeatBlockKeepsIndependentDeadlineSoRepairTimeoutWins() {
        val clock = AtomicLong(1_000_000L)
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = { clock.get() },
            pause = { ms -> clock.addAndGet(ms) },
            repairRunnerOverride = repairedRepairRunner(),
        )
        val wf = WorkflowDefinition(
            id = "wf_h507_tie", name = "并列来源",
            policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 15_000L),
            steps = listOf(
                WorkflowStep(id = "fail", type = "tap", target = Selector(text = "缺失"), retry = 0),
                WorkflowStep(id = "wait", type = "press_key", key = "back", waitAfterMs = 10_000, retry = 0),
                WorkflowStep(
                    id = "block", type = "repeat", label = "块",
                    repeat = RepeatSpec(mode = "count", count = 1, timeoutMs = 30_000),
                    steps = listOf(
                        WorkflowStep(id = "child", type = "press_key", key = "home", waitAfterMs = 10_000, retry = 0),
                    ),
                ),
            ),
        )
        val finished = CompletableDeferred<ActiveRunState>()
        val start = h.runner.run(
            workflow = wf,
            recordRun = false,
            maxDurationMs = 70_000L,
            onFinished = { finished.complete(it) },
        )
        assertTrue("start=$start", start is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals(TaskStatus.FAILED, state.status)
        assertEquals("repair deadline (5s remaining) is earlier than block (30s)", "ai_repair_timeout", state.errorCode)
        assertTrue("dispatched child must stay pending: ${state.error}", state.pendingVerify)
    }

    @Test
    fun h507OuterUntilExitUsesEarliestRepairDeadlineInsteadOfTaskTimeout() {
        val clock = AtomicLong(3_000_000L)
        val armAdvance = AtomicBoolean(false)
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = { clock.get() },
            pause = { ms -> clock.addAndGet(ms) },
            repairRunnerOverride = repairedRepairRunner { armAdvance.set(true) },
        )
        h.service.captureOverride = {
            if (armAdvance.compareAndSet(true, false)) clock.addAndGet(70_000L)
            CaptureResult.Ok(h.service.current)
        }
        val wf = WorkflowDefinition(
            id = "wf_h507_outer", name = "外层来源",
            policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 35_000L),
            steps = listOf(
                WorkflowStep(id = "fail", type = "tap", target = Selector(text = "缺失"), retry = 0),
            ),
        )
        val manual = ManualRepeatSpec(
            mode = "until",
            until = Feature(type = "visible_text", text = "永不出现"),
            maxIterations = 5,
            timeoutMs = 120_000,
            intervalMs = 0,
        )
        val finished = CompletableDeferred<ActiveRunState>()
        val start = h.runner.run(
            workflow = wf,
            manualRun = manual,
            recordRun = false,
            maxDurationMs = 60_000L,
            onFinished = { finished.complete(it) },
        )
        assertTrue("start=$start", start is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals(TaskStatus.FAILED, state.status)
        assertEquals("earliest source is post-repair deadline, not task timeout", "ai_repair_timeout", state.errorCode)
    }

    @Test
    fun h507OuterMaxAttemptsExitCarriesAccumulatedContinuePending() {
        val clock = AtomicLong(4_000_000L)
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = { clock.get() },
            pause = { ms -> clock.addAndGet(ms) },
        )
        h.service.actionFailure = { kind ->
            if (kind == "key:back") {
                ActionResult.Failure("已派发但结果未知", uncertain = true, dispatched = true)
            } else null
        }
        val wf = WorkflowDefinition(
            id = "wf_h507_continue", name = "继续步骤",
            steps = listOf(
                WorkflowStep(id = "s1", type = "press_key", key = "back", onFail = "continue", retry = 0),
            ),
        )
        val manual = ManualRepeatSpec(
            mode = "until",
            until = Feature(type = "visible_text", text = "永不出现"),
            maxIterations = 1,
            timeoutMs = 30_000,
            intervalMs = 0,
        )
        val finished = CompletableDeferred<ActiveRunState>()
        val start = h.runner.run(
            workflow = wf,
            manualRun = manual,
            recordRun = false,
            maxDurationMs = 60_000L,
            onFinished = { finished.complete(it) },
        )
        assertTrue("start=$start", start is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals(TaskStatus.FAILED, state.status)
        assertEquals("repeat_condition_not_met", state.errorCode)
        assertTrue("onFail=continue dispatched fact must reach outer exit", state.pendingVerify)
        assertTrue("pending hint missing: ${state.error}", state.error?.contains("人工核实") == true)
    }

    @Test
    fun h507OuterCancelExitCarriesAccumulatedContinuePending() {
        val clock = AtomicLong(5_000_000L)
        val pauseEntered = CountDownLatch(1)
        val allowResume = CountDownLatch(1)
        var hRef: Harness? = null
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = { clock.get() },
            pause = { ms ->
                clock.addAndGet(ms)
                if (ms >= 100L) {
                    pauseEntered.countDown()
                    if (!allowResume.await(5, TimeUnit.SECONDS)) error("resume timeout")
                }
            },
        )
        hRef = h
        h.service.actionFailure = { kind ->
            if (kind == "key:back") {
                ActionResult.Failure("已派发但结果未知", uncertain = true, dispatched = true)
            } else null
        }
        val wf = WorkflowDefinition(
            id = "wf_h507_cancel_pending", name = "外层取消",
            steps = listOf(
                WorkflowStep(id = "s1", type = "press_key", key = "back", onFail = "continue", retry = 0),
            ),
        )
        val finished = CompletableDeferred<ActiveRunState>()
        val startResult = AtomicReference<RunStart?>(null)
        val runnerThread = Thread({
            startResult.set(h.runner.run(
                workflow = wf,
                manualRun = ManualRepeatSpec(mode = "count", count = 2, intervalMs = 100),
                recordRun = false,
                maxDurationMs = 60_000L,
                onFinished = { finished.complete(it) },
            ))
        }, "runner-h507-cancel").apply { isDaemon = true; start() }
        assertTrue("must pause in outer interval", pauseEntered.await(3, TimeUnit.SECONDS))
        assertTrue("current run must be active", h.runner.current.value?.isActive == true)
        assertTrue(h.runner.cancel("mcp_stop"))
        allowResume.countDown()
        runnerThread.join(3_000)
        assertTrue("start=${startResult.get()}", startResult.get() is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals(TaskStatus.CANCELLED, state.status)
        assertTrue("outer cancel exit must carry pending", state.pendingVerify)
        assertTrue("pending hint missing: ${state.resultSummary} ${state.error}", state.resultSummary?.contains("人工核实") == true)
        assertNotNull(hRef)
    }

    @Test
    fun h507OnFailContinuePendingSurvivesAcrossOuterRounds() {
        val clock = AtomicLong(6_000_000L)
        val h = harness(
            ScriptedProvider(listOf({ finishDecision() })),
            elapsedClock = { clock.get() },
            pause = { ms -> clock.addAndGet(ms) },
        )
        val calls = AtomicInteger(0)
        h.service.actionFailure = { kind ->
            if (kind == "key:back" && calls.incrementAndGet() == 1) {
                ActionResult.Failure("已派发但结果未知", uncertain = true, dispatched = true)
            } else null
        }
        val wf = WorkflowDefinition(
            id = "wf_h507_rounds", name = "跨轮",
            steps = listOf(
                WorkflowStep(id = "s1", type = "press_key", key = "back", onFail = "continue", retry = 0),
            ),
        )
        val finished = CompletableDeferred<ActiveRunState>()
        val start = h.runner.run(
            workflow = wf,
            manualRun = ManualRepeatSpec(mode = "count", count = 2, intervalMs = 0),
            recordRun = false,
            maxDurationMs = 60_000L,
            onFinished = { finished.complete(it) },
        )
        assertTrue("start=$start", start is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals(TaskStatus.SUCCEEDED, state.status)
        assertTrue("pending from round 1 must survive round 2", state.pendingVerify)
        assertTrue("pending hint missing: ${state.resultSummary}", state.resultSummary?.contains("人工核实") == true)
    }

    // ------------------------------------------------------------------
    // M5-02: drainer claim window still blocks direct insertion
    // ------------------------------------------------------------------

    @Test
    fun m502DrainerClaimWindowForcesNewSubmitBehindQueueHead() {
        val h = harness(
            ScriptedProvider(listOf({ finishDecision("A完成") }, { finishDecision("B完成") })),
        )
        assertTrue(h.gate.tryAcquire("blocker"))
        val queuedA = h.taskEngine.submitMcp(
            "任务A",
            queueIfBusy = true,
            preferredTaskId = "t_m502_a",
        )
        assertTrue("queuedA=$queuedA", queuedA is McpSubmitResult.Queued)
        h.gate.onReleased = null
        val claimed = CountDownLatch(1)
        val releaseClaim = CountDownLatch(1)
        try {
            h.taskEngine.afterDrainClaimHook = {
                if (Thread.currentThread().name == "drain-m502") {
                    claimed.countDown()
                    if (!releaseClaim.await(5, TimeUnit.SECONDS)) error("claim release timeout")
                }
            }
            h.gate.release("blocker")
            val drainDone = CountDownLatch(1)
            val drain = Thread({
                try {
                    h.taskEngine.requestMcpQueueDrain()
                } finally {
                    drainDone.countDown()
                }
            }, "drain-m502").apply { isDaemon = true; start() }
            assertTrue(claimed.await(3, TimeUnit.SECONDS))
            val queuedB = h.taskEngine.submitMcp(
                "任务B",
                queueIfBusy = true,
                preferredTaskId = "t_m502_b",
            )
            assertTrue("B must queue behind head A, got=$queuedB", queuedB is McpSubmitResult.Queued)
            assertEquals(2, (queuedB as McpSubmitResult.Queued).position)
            releaseClaim.countDown()
            assertTrue(drainDone.await(5, TimeUnit.SECONDS))
            drain.join(2_000)
            val terminalA = awaitTaskTerminal(h, "t_m502_a", 10_000)
            val terminalB = awaitTaskTerminal(h, "t_m502_b", 10_000)
            assertTrue(terminalA.status == "succeeded" || terminalA.status == "done_unverified")
            assertTrue(terminalB.status == "succeeded" || terminalB.status == "done_unverified")
        } finally {
            h.taskEngine.afterDrainClaimHook = null
            releaseClaim.countDown()
        }
    }

    // ------------------------------------------------------------------
    // M5-03: ordinary B start preserves another instance's accepted appends
    // ------------------------------------------------------------------

    @Test
    fun m503OrdinaryBStartPreservesAcceptedAppendOfFinishedA() {
        val provider = ScriptedProvider(
            listOf({ finishDecision("B完成") }, { finishDecision("追加完成") }),
        )
        val h = harness(provider)
        val wfA = WorkflowDefinition(
            id = "wf_def2", name = "流程追加二",
            steps = listOf(WorkflowStep(id = "sA", type = "press_key", key = "back", label = "返回")),
        )
        h.db.saveWorkflow(wfA)
        val actionEntered = CountDownLatch(1)
        val allowAction = CountDownLatch(1)
        val firstAction = AtomicBoolean(true)
        h.service.actionHook = { kind ->
            if (kind == "key:back" && firstAction.compareAndSet(true, false)) {
                actionEntered.countDown()
                if (!allowAction.await(5, TimeUnit.SECONDS)) error("action release timeout")
            }
        }
        val submitA = Thread({ h.taskEngine.submit("执行 ${wfA.name}", TaskSource.AUTOMATION) }, "submit-A-def2")
            .apply { isDaemon = true; start() }
        assertTrue(actionEntered.await(3, TimeUnit.SECONDS))
        val idA = h.taskEngine.current.value?.id
        assertNotNull(idA)
        assertTrue("append must be accepted while A active", h.taskEngine.appendInstruction(idA, "追加任务"))
        val bResult = AtomicReference<SubmitResult?>(null)
        val releasedIds = java.util.concurrent.CopyOnWriteArrayList<String>()
        val hookError = AtomicReference<Throwable?>(null)
        h.gate.afterOwnerClearHook = { releasedId ->
            releasedIds += releasedId
            if (releasedId.startsWith("run:") && bResult.get() == null) {
                try {
                    bResult.set(h.taskEngine.submit("任务B", TaskSource.APP))
                } catch (t: Throwable) {
                    hookError.set(t)
                }
            }
        }
        try {
            allowAction.countDown()
            waitUntil(5_000L) { releasedIds.any { it.startsWith("run:") } && bResult.get() != null }
            submitA.join(5_000)
            assertFalse("submitA must finish", submitA.isAlive)
            val submittedB = bResult.get()
            assertTrue(
                "ordinary B must start in the release window, got=$submittedB released=$releasedIds err=${hookError.get()}",
                submittedB is SubmitResult.Started,
            )
            val idB = (submittedB as SubmitResult.Started).taskId
            waitUntil(10_000L) {
                val bTerminal = h.db.getTask(idB)?.status?.isTerminal == true
                val appendTerminal = h.db.listTasks().any {
                    it.instruction == "追加任务" && it.status.isTerminal
                }
                bTerminal && appendTerminal
            }
            val bTask = h.db.getTask(idB)!!
            assertTrue("B terminal=${bTask.status}", bTask.status == TaskStatus.SUCCEEDED || bTask.status == TaskStatus.DONE_UNVERIFIED)
            val deferredTask = h.db.listTasks().first { it.instruction == "追加任务" }
            assertTrue(
                "A's accepted append must be preserved and run, status=${deferredTask.status}",
                deferredTask.status == TaskStatus.SUCCEEDED || deferredTask.status == TaskStatus.DONE_UNVERIFIED,
            )
            assertEquals(2, provider.decideCalls.get())
        } finally {
            h.gate.afterOwnerClearHook = null
            allowAction.countDown()
        }
    }

    // ------------------------------------------------------------------
    // M5-06: TextPlanner canonical launch summary/error/recording
    // ------------------------------------------------------------------

    @Test
    fun m506TextPlannerVerifiedLaunchDropsUnverifiedExtraAppFromSummaryStepsAndRecording() {
        val context = app()
        addLauncherActivity(context, "com.android.settings")
        val planJson = """{"needs_vision":false,"reason":"","steps":[{"action":"launch_app","package":"com.android.settings","app":"TOPSECRET"}]}"""
        val provider = ScriptedProvider(
            script = listOf({ error("visual loop must not run") }),
            completeScript = listOf({ planJson }),
        )
        val events = java.util.concurrent.CopyOnWriteArrayList<dev.droidcue.app.record.RecordedStepEvent>()
        val h = harness(provider, onStepRecorded = { events += it })
        val submitted = h.taskEngine.submit("打开设置，查看详情", TaskSource.APP)
        assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        awaitTerminal(h, id, 10)
        assertTrue("TextPlanner complete must be called", provider.completeCalls.get() >= 1)
        val saved = h.db.getTask(id)!!
        val combined = buildString {
            append(saved.error.orEmpty()).append('\n')
            append(saved.resultSummary.orEmpty()).append('\n')
            saved.steps.forEach { step ->
                append(step.actionJson).append('|')
                append(step.actionSummary).append('|')
                append(step.targetSummary).append('|')
                append(step.error.orEmpty()).append('\n')
            }
            events.forEach { event ->
                append(event.argsJson.orEmpty()).append('|')
                append(event.summary).append('|')
                append(event.targetSummary).append('|')
                append(event.packageName.orEmpty()).append('|')
                append(event.workflowStep?.label.orEmpty()).append('\n')
            }
        }
        assertFalse("unverified extra app leaked: $combined", combined.contains("TOPSECRET"))
        val launchStep = saved.steps.firstOrNull { it.actionJson.contains("launch_app") }
        assertNotNull("launch step missing: ${saved.steps}", launchStep)
        assertTrue("canonical package must persist", launchStep!!.actionJson.contains("com.android.settings"))
        assertFalse("extra unverified app key must not persist", launchStep.actionJson.contains("\"app\""))
        assertTrue("summary must be canonical: ${saved.resultSummary}", saved.resultSummary?.contains("已打开") == true)
        val recorded = events.firstOrNull { it.tool == "launch_app" }
        assertNotNull("recording event missing: $events", recorded)
        assertTrue("recording args must keep canonical package", recorded!!.argsJson?.contains("com.android.settings") == true)
        assertEquals("com.android.settings", recorded.packageName)
    }

    @Test
    fun m506TextPlannerAmbiguousDuplicateNameFailureUsesFixedTemplateWithoutRawQuery() {
        val context = app()
        addLauncherActivity(context, "com.example.dup1", label = "TOPSECRET")
        addLauncherActivity(context, "com.example.dup2", label = "TOPSECRET")
        val planJson = """{"needs_vision":false,"reason":"","steps":[{"action":"launch_app","app":"TOPSECRET"}]}"""
        val provider = ScriptedProvider(
            script = listOf({ error("visual loop must not run") }),
            completeScript = listOf({ planJson }),
        )
        val h = harness(provider)
        val submitted = h.taskEngine.submit("打开TOPSECRET，查看详情", TaskSource.APP)
        assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
        val id = (submitted as SubmitResult.Started).taskId
        awaitTerminal(h, id, 10)
        assertEquals(0, provider.decideCalls.get())
        val saved = h.db.getTask(id)!!
        assertEquals(TaskStatus.FAILED, saved.status)
        val combined = buildString {
            append(saved.error.orEmpty()).append('\n')
            append(saved.resultSummary.orEmpty()).append('\n')
            saved.steps.forEach { step ->
                append(step.actionJson).append('|').append(step.actionSummary).append('|')
                append(step.targetSummary).append('|').append(step.error.orEmpty()).append('\n')
            }
        }
        assertFalse("raw duplicate query leaked: $combined", combined.contains("TOPSECRET"))
        assertTrue("fixed template expected: $combined", combined.contains("无法唯一确定") || combined.contains("已隐藏"))
    }

    // ------------------------------------------------------------------
    // M5-08: NEEDS_USER cancel race with stale finalize save
    // ------------------------------------------------------------------

    @Test
    fun m508CancelBetweenPublishAndSaveKeepsCancelledStatusEverywhere() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        h.service.current = snapshot().copy(hasSensitiveField = true)
        val atSave = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        h.taskEngine.beforeFinalizeSaveHook = {
            atSave.countDown()
            if (!releaseSave.await(5, TimeUnit.SECONDS)) error("save hook timeout")
        }
        try {
            val submitted = h.taskEngine.submit("执行敏感页任务", TaskSource.APP)
            assertTrue("submitted=$submitted", submitted is SubmitResult.Started)
            val id = (submitted as SubmitResult.Started).taskId
            assertTrue("finalize save hook must be reached", atSave.await(3, TimeUnit.SECONDS))
            assertEquals(TaskStatus.NEEDS_USER, h.taskEngine.current.value?.status)
            assertTrue("NEEDS_USER cancel must be accepted in publish->save window", h.taskEngine.cancelTaskById(id, "mcp_stop"))
            releaseSave.countDown()
            waitUntil(5_000L) { !h.gate.isHeld() }
            assertEquals("DB must stay CANCELLED after finalize resumes", TaskStatus.CANCELLED, h.db.getTask(id)?.status)
            assertNull("cancelled NEEDS_USER must clear current memory state", h.taskEngine.current.value)
            val status = h.taskEngine.statusFor(id)
            assertEquals("cancelled", status?.status)
            assertTrue(status?.terminal == true)
        } finally {
            h.taskEngine.beforeFinalizeSaveHook = null
            releaseSave.countDown()
        }
    }

    // ------------------------------------------------------------------
    // M6-01: recovery retry only terminalizes old-process snapshot
    // ------------------------------------------------------------------

    @Test
    fun m601RecoveryRetryDoesNotTouchNewInProcessTask() {
        val context = app()
        val db = AppDatabase(context)
        db.saveTask(
            TaskRecord(
                id = "t_orphan_m601", source = TaskSource.MCP.wire, instruction = "孤儿任务",
                status = TaskStatus.RUNNING, createdAt = 1L, startedAt = 1L,
            )
        )
        db.saveRun(
            RunRecord(
                id = "run_orphan_m601", workflowId = "wf", workflowVersion = 1, workflowName = "旧流程",
                triggerType = "instruction", status = TaskStatus.RUNNING, startedAt = 1L,
            )
        )
        db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_recovery_m601 BEFORE UPDATE ON tasks WHEN OLD.id = 't_orphan_m601' " +
                "BEGIN SELECT RAISE(ABORT, 'db busy'); END"
        )
        val decideEntered = CountDownLatch(1)
        val allowDecide = CountDownLatch(1)
        val provider = ScriptedProvider(listOf({
            decideEntered.countDown()
            if (!allowDecide.await(5, TimeUnit.SECONDS)) error("decide release timeout")
            finishDecision("B完成")
        }))
        val h = harness(provider, database = db)
        assertNotNull("initial recovery must fail", h.taskEngine.startupRecoveryUnavailable())
        val submittedRef = AtomicReference<SubmitResult?>(null)
        val submitThread = Thread({
            submittedRef.set(h.taskEngine.submit("普通任务B", TaskSource.APP))
        }, "submit-m601-B").apply { isDaemon = true; start() }
        assertTrue(decideEntered.await(3, TimeUnit.SECONDS))
        val idB = h.taskEngine.current.value?.id
        assertNotNull("ordinary app task B must be published before suspending", idB)
        assertEquals(TaskStatus.RUNNING, db.getTask(idB!!)?.status)
        assertEquals(TaskStatus.RUNNING, h.taskEngine.current.value?.status)
        db.writableDatabase.execSQL("DROP TRIGGER fail_recovery_m601")
        val oracle = h.taskEngine.statusFor("t_orphan_m601")
        assertNotNull(oracle)
        assertEquals("failed", oracle!!.status)
        assertEquals("interrupted", oracle.errorCode)
        assertEquals("new in-process B must stay RUNNING", TaskStatus.RUNNING, db.getTask(idB)?.status)
        assertEquals(idB, h.taskEngine.current.value?.id)
        assertEquals(TaskStatus.FAILED, db.getRun("run_orphan_m601")?.status)
        allowDecide.countDown()
        submitThread.join(3_000)
        val submitted = submittedRef.get()
        assertTrue("ordinary app task must start while recovery failed, got=$submitted", submitted is SubmitResult.Started)
        assertEquals(idB, (submitted as SubmitResult.Started).taskId)
        val terminalB = awaitTerminal(h, idB, 8)
        assertTrue(terminalB?.terminal == true)
        assertTrue(terminalB!!.status == "succeeded" || terminalB.status == "done_unverified")
    }

    // ------------------------------------------------------------------
    // M6-02: late cancel notification update cannot overwrite successor B
    // ------------------------------------------------------------------

    @Test
    fun m602LateCancelUpdateDoesNotOverwriteBWorkflowNotification() {
        val h = harness(ScriptedProvider(listOf({ finishDecision() })))
        val wfA = WorkflowDefinition(
            id = "wf_n62_a", name = "通知A",
            steps = listOf(WorkflowStep(id = "sA", type = "press_key", key = "back", label = "返回")),
        )
        val wfB = WorkflowDefinition(
            id = "wf_n62_b", name = "通知B",
            steps = listOf(WorkflowStep(id = "sB", type = "press_key", key = "home", label = "桌面")),
        )
        h.db.saveWorkflow(wfA)
        h.db.saveWorkflow(wfB)
        val actionEntered = CountDownLatch(1)
        val allowAction = CountDownLatch(1)
        val bActionEntered = CountDownLatch(1)
        val allowBAction = CountDownLatch(1)
        val firstAction = AtomicBoolean(true)
        val firstBAction = AtomicBoolean(true)
        h.service.actionHook = { kind ->
            if (kind == "key:back" && firstAction.compareAndSet(true, false)) {
                actionEntered.countDown()
                if (!allowAction.await(5, TimeUnit.SECONDS)) error("action release timeout")
            }
            if (kind == "key:home" && firstBAction.compareAndSet(true, false)) {
                bActionEntered.countDown()
                if (!allowBAction.await(5, TimeUnit.SECONDS)) error("B action release timeout")
            }
        }
        val submitA = Thread({ h.taskEngine.submit("执行 ${wfA.name}", TaskSource.AUTOMATION) }, "submit-n62-A")
            .apply { isDaemon = true; start() }
        assertTrue(actionEntered.await(3, TimeUnit.SECONDS))
        val idA = h.taskEngine.current.value?.id
        assertNotNull(idA)
        val cancelUpdateEntered = CountDownLatch(1)
        val releaseCancelUpdate = CountDownLatch(1)
        val pauseOnce = AtomicBoolean(true)
        TaskForegroundService.beforeNotifyHook = {
            if (pauseOnce.compareAndSet(true, false)) {
                cancelUpdateEntered.countDown()
                if (!releaseCancelUpdate.await(5, TimeUnit.SECONDS)) error("notify hook timeout")
            }
        }
        try {
            val cancelThread = Thread({ h.taskEngine.cancelTaskById(idA!!, "mcp_stop") }, "cancel-n62-A")
                .apply { isDaemon = true; start() }
            assertTrue("cancel notification update must pause", cancelUpdateEntered.await(3, TimeUnit.SECONDS))
            allowAction.countDown()
            waitUntil(5_000L) {
                val cur = h.taskEngine.current.value
                cur != null && cur.id == idA && !cur.isActive && !h.gate.isHeld()
            }
            val submitB = Thread({ h.taskEngine.submit("执行 ${wfB.name}", TaskSource.AUTOMATION) }, "submit-n62-B")
                .apply { isDaemon = true; start() }
            assertTrue("B action must be reached", bActionEntered.await(3, TimeUnit.SECONDS))
            val idB = h.taskEngine.current.value?.id
            assertNotNull(idB)
            waitUntil(5_000L) {
                TaskForegroundService.currentOwner() == idB &&
                    TaskForegroundService.lastNotifiedOwner == idB
            }
            val bText = TaskForegroundService.lastNotifiedText
            releaseCancelUpdate.countDown()
            cancelThread.join(3_000)
            assertFalse(cancelThread.isAlive)
            assertEquals("late A cancel update must be dropped; owner stays B", idB, TaskForegroundService.currentOwner())
            assertEquals("B notification owner must stay current", idB, TaskForegroundService.lastNotifiedOwner)
            assertEquals("B notification text must not be overwritten", bText, TaskForegroundService.lastNotifiedText)
            allowBAction.countDown()
            submitB.join(3_000)
            waitUntil(5_000L) { h.db.getTask(idB!!)?.status?.isTerminal == true }
            val terminalB = h.db.getTask(idB!!)!!
            assertTrue(terminalB.status == TaskStatus.SUCCEEDED || terminalB.status == TaskStatus.DONE_UNVERIFIED)
        } finally {
            TaskForegroundService.beforeNotifyHook = null
            releaseCancelUpdate.countDown()
            allowAction.countDown()
            allowBAction.countDown()
        }
    }

    // ------------------------------------------------------------------
    // H6-01: clear all data revokes drained STARTING task before final commit
    // ------------------------------------------------------------------

    @Test
    fun h601ClearAllDataRevokesQueuedStartBeforeFinalCommit() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        assertTrue(h.gate.tryAcquire("blocker"))
        val queued = h.taskEngine.submitMcp(
            "执行任务",
            queueIfBusy = true,
            preferredTaskId = "t_h601",
        )
        assertTrue("queued=$queued", queued is McpSubmitResult.Queued)
        h.gate.onReleased = null
        h.gate.release("blocker")
        val atCommit = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        try {
            h.taskEngine.beforeStartCommitHook = {
                if (Thread.currentThread().name == "drain-h601") {
                    atCommit.countDown()
                    if (!releaseCommit.await(5, TimeUnit.SECONDS)) error("commit hook timeout")
                }
            }
            val drainDone = CountDownLatch(1)
            val drain = Thread({
                try {
                    h.taskEngine.requestMcpQueueDrain()
                } finally {
                    drainDone.countDown()
                }
            }, "drain-h601").apply { isDaemon = true; start() }
            assertTrue("must pause before final commit", atCommit.await(3, TimeUnit.SECONDS))
            h.taskEngine.resetAfterDataCleared()
            h.db.clearAllData()
            releaseCommit.countDown()
            assertTrue("drain must finish", drainDone.await(3, TimeUnit.SECONDS))
            drain.join(2_000)
            assertFalse(drain.isAlive)
            assertTrue("no device action after clear: ${h.service.actions}", h.service.actions.isEmpty())
            assertEquals(0, h.provider.decideCalls.get())
            assertFalse("gate must be released", h.gate.isHeld())
            assertNull("cleared task must not stay queryable", h.taskEngine.statusFor("t_h601"))
            assertNull(h.taskEngine.current.value)
        } finally {
            h.taskEngine.beforeStartCommitHook = null
            releaseCommit.countDown()
        }
    }

    // ------------------------------------------------------------------
    // H6-02: cancel during direct-start DB pre-publish window stays CANCELLED
    // ------------------------------------------------------------------

    @Test
    fun homeKeyWorkflowRunsFromDroidCueSelfScreenWithoutSelfAppFailure() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val selfPkg = h.service.packageName
        h.service.current = snapshot(packageName = selfPkg, pageText = "自动化")
        h.service.captureOverride = {
            CaptureResult.Blocked(
                selfPkg,
                ScreenAccessPolicy.CODE_SELF_APP,
                "DroidCue 自身界面不会被采集或操作；请返回目标应用后继续。",
            )
        }
        val wf = WorkflowDefinition(
            id = "wf_home_self",
            name = "返回桌面",
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "press_key", key = "home", label = "返回桌面", packageName = selfPkg,
                ),
                WorkflowStep(
                    id = "s2", type = "launch_app", packageName = "com.android.settings", label = "打开设置",
                ),
            ),
        )
        val finished = CompletableDeferred<ActiveRunState>()
        assertTrue(h.runner.run(wf, recordRun = false, onFinished = { finished.complete(it) }) is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals("err=${state.error} code=${state.errorCode} steps=${state.steps}", TaskStatus.SUCCEEDED, state.status)
        assertTrue("home key must be dispatched: ${h.service.actions}", h.service.actions.contains("key:home"))
        assertTrue(
            "launch after navigation must be dispatched: ${h.service.actions}",
            h.service.actions.contains("launch:com.android.settings"),
        )
    }

    @Test
    fun boundAppWorkflowAutoLaunchesTargetWhenStartedFromDroidCueSelfScreen() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val selfPkg = h.service.packageName
        val targetPkg = "com.example.target"
        h.service.current = snapshot(packageName = selfPkg, pageText = "设置")
        h.service.captureOverride = {
            if (h.service.current.packageName == selfPkg) {
                CaptureResult.Blocked(
                    selfPkg,
                    ScreenAccessPolicy.CODE_SELF_APP,
                    "DroidCue 自身界面不会被采集或操作；请返回目标应用后继续。",
                )
            } else {
                CaptureResult.Ok(h.service.current)
            }
        }
        val wf = WorkflowDefinition(
            id = "wf_auto_launch",
            name = "打开目标应用并等待",
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "wait_for", label = "等待设置页", packageName = targetPkg,
                    expect = Feature(type = "visible_text", text = "设置"), timeoutMs = 1000, retry = 0,
                )
            ),
        )
        val finished = CompletableDeferred<ActiveRunState>()
        assertTrue(h.runner.run(wf, recordRun = false, onFinished = { finished.complete(it) }) is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals("err=${state.error} code=${state.errorCode} steps=${state.steps}", TaskStatus.SUCCEEDED, state.status)
        assertTrue("bound app must be launched: ${h.service.actions}", h.service.actions.contains("launch:$targetPkg"))
    }

    @Test
    fun completedLastStepIsNotFailedByDynamicPostActionReadback() {
        // Device regression (Huawei browser home): press home then launch browser. The browser's
        // dynamic feed contains a visible FrameLayout with temporarily unreadable children, so a
        // post-action full scan reports sensitiveScanIncomplete. Both actions already dispatched;
        // post-action readback is informational only and the last step needs no readback at all.
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val selfPkg = h.service.packageName
        val browserPkg = "com.huawei.browser"
        h.service.current = snapshot(packageName = selfPkg, pageText = "自动化")
        h.service.captureOverride = {
            CaptureResult.Ok(
                snapshot(packageName = browserPkg, pageText = "浏览器", fingerprint = "fp-incomplete")
                    .copy(sensitiveScanIncomplete = true),
            )
        }
        val wf = WorkflowDefinition(
            id = "wf_home_browser",
            name = "返回桌面",
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "press_key", key = "home", label = "返回桌面", packageName = selfPkg,
                ),
                WorkflowStep(
                    id = "s2", type = "launch_app", packageName = browserPkg, label = "打开 App $browserPkg",
                ),
            ),
        )
        val finished = CompletableDeferred<ActiveRunState>()
        assertTrue(h.runner.run(wf, recordRun = false, onFinished = { finished.complete(it) }) is RunStart.Started)
        val state = runBlocking { withTimeout(10_000) { finished.await() } }
        assertEquals("err=${state.error} code=${state.errorCode} steps=${state.steps}", TaskStatus.SUCCEEDED, state.status)
        assertFalse("post-action readback must not mark a pending side effect", state.pendingVerify)
        assertTrue("home key must be dispatched: ${h.service.actions}", h.service.actions.contains("key:home"))
        assertTrue(
            "launch must be dispatched: ${h.service.actions}",
            h.service.actions.contains("launch:$browserPkg"),
        )
        // Only the non-final step's best-effort readback capture runs; the final step skips it.
        assertEquals("unexpected post-readback captures", 1, h.service.captureCount.get())
    }

    @Test
    fun h602StopTaskOmittedIdDuringDirectStartPrePublishStaysCancelled() {
        val h = harness(ScriptedProvider(listOf({ finishDecision("不应执行") })))
        val secure = SecureStore(h.context)
        val mcp = McpServer(h.db, h.taskEngine, h.settings, secure, h.idempotency)
        val atBind = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        h.taskEngine.beforeIdempotencyBindHook = {
            atBind.countDown()
            if (!releaseBind.await(5, TimeUnit.SECONDS)) error("bind hook timeout")
        }
        val submitResult = AtomicReference<String?>()
        val submitThread = Thread({
            submitResult.set(reserveAndSubmit(h, "K_h602", "执行任务", queueIfBusy = false))
        }, "submit-h602").apply { isDaemon = true; start() }
        try {
            assertTrue("must pause in DB pre-publish window", atBind.await(3, TimeUnit.SECONDS))
            val before = h.taskEngine.statusFor(null)
            assertNotNull("latest DB row must be visible", before)
            assertEquals("running", before!!.status)
            val receipt = mcp.stopTaskForTest(null)
            assertTrue("receipt=$receipt", receipt.contains("\"cancel_accepted\":true"))
            assertTrue("receipt=$receipt", receipt.contains("\"status\":\"cancelled\""))
            assertTrue("receipt=$receipt", receipt.contains("\"terminal\":true"))
            releaseBind.countDown()
            submitThread.join(5_000)
            assertFalse(submitThread.isAlive)
            assertTrue("no device action: ${h.service.actions}", h.service.actions.isEmpty())
            assertEquals(0, h.provider.decideCalls.get())
            assertFalse("gate must be released", h.gate.isHeld())
            assertEquals(TaskStatus.CANCELLED, h.db.getTask(before.taskId)?.status)
            val after = h.taskEngine.statusFor(before.taskId)
            assertEquals("cancelled", after?.status)
            assertTrue(after?.terminal == true)
        } finally {
            h.taskEngine.beforeIdempotencyBindHook = null
            releaseBind.countDown()
        }
    }
}
