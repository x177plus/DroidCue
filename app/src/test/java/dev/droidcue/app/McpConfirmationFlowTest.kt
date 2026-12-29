package dev.droidcue.app

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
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
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.LiveWindowObservation
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.execution.RelockController
import dev.droidcue.app.execution.UnlockExecutor
import dev.droidcue.app.mcp.DbMcpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.mcp.McpServer
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.service.TaskForegroundService
import dev.droidcue.app.task.ConfirmationChannel
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationSource
import dev.droidcue.app.task.DbMcpTaskAliasStore
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.SharedPrefsCancelMarkerJournal
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.workflow.WorkflowRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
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

private fun confirmationTestSnapshot(): UiSnapshot = UiSnapshot(
    id = "s1",
    packageName = "com.android.settings",
    windowPackages = listOf("com.android.settings"),
    width = 1000,
    height = 1000,
    rotation = 0,
    timestamp = 1L,
    elements = listOf(
        ScreenElement(
            id = 1,
            text = "发送",
            description = "",
            hint = "",
            viewId = "id/send",
            className = "android.widget.Button",
            bounds = Rect(100, 100, 300, 180),
            clickable = true,
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = "com.android.settings",
            source = "tree",
            windowIdentity = "id=1|title=Main|class=MainActivity",
        ),
    ),
    pageText = "发送",
    fingerprint = "fp-send",
    busy = false,
    hasSensitiveField = false,
    secureProbed = true,
    windowIdentity = "id=1|title=Main|class=MainActivity",
    windowVersion = 1L,
    contentVersion = 1L,
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class McpConfirmationFlowTest {
    private val createdScopes = mutableListOf<CoroutineScope>()
    private val createdDbs = mutableListOf<AppDatabase>()

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
        createdScopes.forEach { runCatching { it.cancel() } }
        createdDbs.forEach { runCatching { it.close() } }
        TaskForegroundService.resetStateForTest()
        clearAllTestPrefs(RuntimeEnvironment.getApplication())
        runCatching { RuntimeEnvironment.getApplication().deleteDatabase("droidcue.db") }
    }

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private fun clearAllTestPrefs(context: Context) {
        listOf(
            "droidcue_settings",
            SharedPrefsCancelMarkerJournal.PREFS_NAME,
        ).forEach { name ->
            runCatching { context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit() }
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) error("condition timeout after ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }

    private fun tapSendDecision(): ModelDecision = ModelDecision(
        null,
        listOf(
            ModelToolCall(
                id = "tap_send",
                name = "tap",
                arguments = buildJsonObject {
                    put("snapshotId", "s1")
                    put("elementId", 1)
                },
            ),
        ),
    )

    private fun finishDecision(summary: String, evidence: String? = "发送"): ModelDecision =
        ModelDecision(
            null,
            listOf(
                ModelToolCall(
                    id = "finish_1",
                    name = "finish",
                    arguments = buildJsonObject {
                        put("summary", summary)
                        if (evidence != null) put("evidence", evidence)
                    },
                ),
            ),
        )

    private class ScriptedProvider(
        private val script: List<() -> ModelDecision>,
    ) : ModelProvider {
        override val displayName: String = "scripted"
        private val index = AtomicInteger(0)
        val decideCalls = AtomicInteger(0)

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
        ): String = error("complete not configured")
    }

    private class TestService : DroidCueAccessibilityService() {
        @Volatile
        var current: UiSnapshot = confirmationTestSnapshot()

        val actions = CopyOnWriteArrayList<String>()

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String = current.packageName
        override fun visibleWindowPackages(): List<String> = current.windowPackages
        override fun readVisibleWindowPackages(): dev.droidcue.app.accessibility.VisibleWindowPackages =
            dev.droidcue.app.accessibility.VisibleWindowPackages(true, current.windowPackages)

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult = CaptureResult.Ok(current)

        override suspend fun resolveLiveTargetScope(selector: Selector?): LiveTargetScope {
            val snap = current
            return LiveTargetScope(
                status = TargetLookupStatus.NOT_FOUND,
                target = null,
                elements = snap.elements,
                packageName = snap.packageName,
                windowVersion = snap.windowVersion,
                contentVersion = snap.contentVersion,
                windowIdentity = snap.windowIdentity,
            )
        }

        override suspend fun observePageContextEvidence(
            expectedPackage: String,
            target: ElementTargetSpec?,
        ): PageContextEvidence? {
            val snap = current
            if (expectedPackage.isNotBlank() && snap.packageName != expectedPackage) return null
            return pageContextEvidence(snap.packageName, snap.elements, target, true)
        }

        override fun observeLiveWindowIdentity(expectedPackage: String): LiveWindowObservation? {
            val snap = current
            if (expectedPackage.isNotBlank() && snap.packageName != expectedPackage) return null
            return LiveWindowObservation(
                snap.packageName,
                snap.windowIdentity.ifBlank { "id=1|title=Main|class=MainActivity" },
            )
        }

        override suspend fun performTapElement(
            element: ScreenElement,
            preferGesture: Boolean,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            guard?.isCancelled?.invoke()?.let {
                if (it) return ActionResult.Failure("动作已取消，未派发。", cancelled = true)
            }
            guard?.isBudgetExpired?.invoke()?.let {
                if (it) return ActionResult.Failure("任务超时，未派发。", cancelled = true)
            }
            actions += "tap:${element.readableName}"
            guard?.onDispatched?.invoke()
            return ActionResult.Success("已点击 ${element.readableName}", dispatched = true)
        }

        override suspend fun returnToForeground(
            packageName: String,
            timeoutMs: Long,
            guard: ActionDispatchGuard?,
            deadlineElapsedMs: Long?,
        ): Boolean = true
    }

    private class NoRelock : RelockController {
        override fun isAdminActive(): Boolean = false
        override fun lockNow(): Boolean = false
    }

    private data class Harness(
        val context: Application,
        val db: AppDatabase,
        val settings: SettingsStore,
        val secure: SecureStore,
        val confirmation: ConfirmationManager,
        val gate: ExecutionGate,
        val provider: ScriptedProvider,
        val agent: AgentEngine,
        val runner: WorkflowRunner,
        val taskEngine: TaskEngine,
        val idempotency: McpIdempotencyStore,
        val mcpServer: McpServer,
        val service: TestService,
    )

    private fun harness(provider: ScriptedProvider): Harness {
        val context = app()
        val db = AppDatabase(context)
        createdDbs += db
        val settings = SettingsStore(context)
        val secure = SecureStore(context)
        val confirmation = ConfirmationManager(clock = { SystemClock.elapsedRealtime() })
        val gate = ExecutionGate()
        val lockManager = LockCredentialManager(context, secure, settings, db)
        val unlock = UnlockExecutor(context, lockManager)
        val service = Robolectric.buildService(TestService::class.java).create().get()
        service.current = confirmationTestSnapshot()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val agent = AgentEngine(settings, secure, SafetyGate(), factory, null)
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
        )
        val aliasStore = DbMcpTaskAliasStore(db)
        val idempotency = McpIdempotencyStore(persistence = DbMcpIdempotencyPersistence(db))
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
            cancelMarkerJournal = SharedPrefsCancelMarkerJournal(context),
        )
        runner.onRunFinalized = { taskEngine.requestMcpQueueDrain() }
        runner.onDismissed = { taskEngine.requestMcpQueueDrain() }
        gate.onReleased = { taskEngine.requestMcpQueueDrain() }
        val mcpServer = McpServer(db, taskEngine, settings, secure, idempotency)
        return Harness(
            context = context,
            db = db,
            settings = settings,
            secure = secure,
            confirmation = confirmation,
            gate = gate,
            provider = provider,
            agent = agent,
            runner = runner,
            taskEngine = taskEngine,
            idempotency = idempotency,
            mcpServer = mcpServer,
            service = service,
        )
    }

    private fun envelope(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    private fun toolPayload(raw: String): JsonObject {
        val env = envelope(raw)
        val result = env["result"]?.jsonObject ?: error("missing MCP result in $raw")
        return result["structuredContent"]?.jsonObject
            ?: error("missing structuredContent in $raw")
    }

    private fun runTask(
        h: Harness,
        instruction: String,
        onBusy: String? = null,
        idempotencyKey: String? = null,
    ): JsonObject {
        val args = buildJsonObject {
            put("instruction", instruction)
            if (onBusy != null) put("on_busy", onBusy)
            if (idempotencyKey != null) put("idempotency_key", idempotencyKey)
        }
        return toolPayload(h.mcpServer.runTaskForTest(args, "test-client"))
    }

    private fun dispatchJsonRpc(
        server: McpServer,
        id: Int,
        method: String,
        params: JsonObject,
    ): JsonObject {
        val dispatch = McpServer::class.java.getDeclaredMethod(
            "dispatch",
            JsonElement::class.java,
            String::class.java,
            JsonObject::class.java,
            String::class.java,
            String::class.java,
        )
        dispatch.isAccessible = true
        val raw = dispatch.invoke(server, JsonPrimitive(id), method, params, "test-client", null) as String
        return Json.parseToJsonElement(raw).jsonObject
    }

    private fun setServerRunning(server: McpServer, value: Boolean) {
        val field = McpServer::class.java.getDeclaredField("running")
        field.isAccessible = true
        (field.get(server) as AtomicBoolean).set(value)
    }

    private fun taskIdOf(payload: JsonObject): String =
        payload["task_id"]?.jsonPrimitive?.contentOrNull ?: error("missing task_id in $payload")

    @Test
    fun waitingConfirmationGetTaskAndMcpCannotApprove() {
        val h = harness(
            ScriptedProvider(
                listOf(
                    { tapSendDecision() },
                    { finishDecision("已发送", "发送") },
                ),
            ),
        )
        val submitted = runTask(h, "看看屏幕上的发送按钮并点击它")
        val taskId = taskIdOf(submitted)
        assertEquals("running", submitted["status"]?.jsonPrimitive?.contentOrNull)

        waitUntil(5_000L) { h.confirmation.pending.value != null }
        val pending = h.confirmation.pending.value ?: error("confirmation pending missing")
        assertEquals(taskId, pending.taskId)
        assertEquals(ConfirmationSource.TASK, pending.source)
        assertEquals("发送", pending.riskLabel)
        assertEquals(1, h.provider.decideCalls.get())
        assertTrue("tap must not dispatch before approval: ${h.service.actions}", h.service.actions.isEmpty())

        val waiting = toolPayload(h.mcpServer.getTaskForTest(taskId, waitSeconds = 0))
        assertEquals("running", waiting["status"]?.jsonPrimitive?.contentOrNull)
        val pendingAction = waiting["pending_user_action"] as? JsonObject
            ?: error("get_task must expose the confirmation wait as pending_user_action: $waiting")
        assertEquals("confirmation", pendingAction["type"]?.jsonPrimitive?.contentOrNull)
        assertTrue(
            "pending confirmation message must name the action: $pendingAction",
            pendingAction["message"]?.jsonPrimitive?.contentOrNull.orEmpty().contains("等待你确认"),
        )
        val lastAction = waiting["progress"]?.jsonObject?.get("last_action")?.jsonPrimitive?.contentOrNull.orEmpty()
        assertTrue("waiting confirmation must be visible in last_action: $waiting", lastAction.contains("等待你确认"))

        try {
            setServerRunning(h.mcpServer, true)
            val toolsList = dispatchJsonRpc(h.mcpServer, 1, "tools/list", buildJsonObject { })
            val names = toolsList["result"]?.jsonObject?.get("tools")?.jsonArray
                ?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }
                ?: error("tools/list result missing: $toolsList")
            assertEquals(listOf("run_task", "get_task", "stop_task", "send_instruction"), names)
            assertTrue(
                "MCP must not expose confirmation tools: $names",
                names.none {
                    it.contains("confirm", ignoreCase = true) ||
                        it.contains("approve", ignoreCase = true) ||
                        it.contains("deny", ignoreCase = true)
                },
            )
            listOf("confirm", "approve", "deny").forEach { unknown ->
                val callResponse = dispatchJsonRpc(
                    h.mcpServer,
                    2,
                    "tools/call",
                    buildJsonObject {
                        put("name", unknown)
                        putJsonObject("arguments") { }
                    },
                )
                val error = callResponse["error"]?.jsonObject ?: error("unknown tool $unknown must fail: $callResponse")
                assertEquals("unknown tool $unknown error code", -32602, error["code"]?.jsonPrimitive?.contentOrNull?.toInt())
                assertTrue(
                    "unknown tool $unknown error message: $error",
                    error["message"]?.jsonPrimitive?.contentOrNull?.contains("Unknown tool") == true,
                )
            }
            assertEquals(
                "MCP must not resolve or replace the pending confirmation",
                pending.instanceId,
                h.confirmation.pending.value?.instanceId,
            )
        } finally {
            setServerRunning(h.mcpServer, false)
        }

        assertTrue(
            "phone overlay approval must resolve confirmation",
            h.confirmation.approve(instanceId = pending.instanceId, channel = ConfirmationChannel.OVERLAY_BUTTON),
        )
        val done = toolPayload(h.mcpServer.getTaskForTest(taskId, waitSeconds = 5))
        assertEquals("succeeded", done["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals("已发送", done["result"]?.jsonObject?.get("summary")?.jsonPrimitive?.contentOrNull)
        assertTrue("approved tap must dispatch once: ${h.service.actions}", h.service.actions.contains("tap:发送"))
        assertNull("approval must clear pending confirmation", h.confirmation.pending.value)
        assertEquals(2, h.provider.decideCalls.get())
    }

    @Test
    fun busyHoldRejectsOrQueuesAndApprovalAutoDrainsQueue() {
        val h = harness(
            ScriptedProvider(
                listOf(
                    { tapSendDecision() },
                    { finishDecision("发送完成", "发送") },
                    { finishDecision("排队任务完成", "发送") },
                ),
            ),
        )
        val submitted = runTask(h, "看看屏幕上的发送按钮并点击它")
        val firstId = taskIdOf(submitted)
        waitUntil(5_000L) { h.confirmation.pending.value != null }
        val pending = h.confirmation.pending.value ?: error("confirmation pending missing")
        assertEquals(1, h.provider.decideCalls.get())

        val rejected = runTask(h, "不应执行", onBusy = "reject")
        assertEquals("failed", rejected["status"]?.jsonPrimitive?.contentOrNull)
        assertTrue("task_id must be null: $rejected", rejected["task_id"] is JsonNull)
        val rejectResult = rejected["result"]?.jsonObject ?: error("missing result: $rejected")
        assertEquals("busy", rejectResult["error_code"]?.jsonPrimitive?.contentOrNull)
        val rejectSummary = rejectResult["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
        assertTrue(
            "busy summary must mention busy/user takeover: $rejectSummary",
            rejectSummary.contains("正忙") && rejectSummary.contains("等待用户接管"),
        )

        val queued = runTask(h, "排队任务", onBusy = "queue")
        val queuedId = taskIdOf(queued)
        assertEquals("queued", queued["status"]?.jsonPrimitive?.contentOrNull)
        assertTrue(
            "queued last_action: $queued",
            queued["progress"]?.jsonObject?.get("last_action")?.jsonPrimitive?.contentOrNull?.contains("排队中") == true,
        )
        Thread.sleep(250)
        assertEquals("queued task must not run while confirmation is pending", 1, h.provider.decideCalls.get())
        assertTrue("queued task must not touch device while pending: ${h.service.actions}", h.service.actions.isEmpty())
        val stillQueued = toolPayload(h.mcpServer.getTaskForTest(queuedId, waitSeconds = 0))
        assertEquals("queued", stillQueued["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(pending.instanceId, h.confirmation.pending.value?.instanceId)

        assertTrue(
            h.confirmation.approve(instanceId = pending.instanceId, channel = ConfirmationChannel.PHONE_DIALOG),
        )
        val firstDone = toolPayload(h.mcpServer.getTaskForTest(firstId, waitSeconds = 10))
        assertEquals("succeeded", firstDone["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals("发送完成", firstDone["result"]?.jsonObject?.get("summary")?.jsonPrimitive?.contentOrNull)
        val queuedDone = toolPayload(h.mcpServer.getTaskForTest(queuedId, waitSeconds = 10))
        assertEquals("succeeded", queuedDone["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals("排队任务完成", queuedDone["result"]?.jsonObject?.get("summary")?.jsonPrimitive?.contentOrNull)
        assertEquals(3, h.provider.decideCalls.get())
        assertNull(h.confirmation.pending.value)
    }

    @Test
    fun phoneDenyCancelsTaskClearsPendingAndAllowsNextMcpTask() {
        val h = harness(
            ScriptedProvider(
                listOf(
                    { tapSendDecision() },
                    { finishDecision("恢复完成", "发送") },
                ),
            ),
        )
        val submitted = runTask(h, "看看屏幕上的发送按钮并点击它")
        val firstId = taskIdOf(submitted)
        waitUntil(5_000L) { h.confirmation.pending.value != null }
        val pending = h.confirmation.pending.value ?: error("confirmation pending missing")
        assertEquals(1, h.provider.decideCalls.get())

        assertTrue(
            h.confirmation.deny(instanceId = pending.instanceId, channel = ConfirmationChannel.PHONE_DIALOG),
        )
        val denied = toolPayload(h.mcpServer.getTaskForTest(firstId, waitSeconds = 5))
        assertEquals("cancelled", denied["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(
            "confirmation_rejected",
            denied["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull,
        )
        assertTrue("denied task must not dispatch tap: ${h.service.actions}", h.service.actions.isEmpty())
        waitUntil(2_000L) { h.confirmation.pending.value == null }
        assertNull("deny must clear pending confirmation", h.confirmation.pending.value)
        assertEquals(1, h.provider.decideCalls.get())

        val next = runTask(h, "执行下一个任务", onBusy = "reject")
        val nextId = next["task_id"]?.jsonPrimitive?.contentOrNull
            ?: error("next MCP task must start directly, got=$next")
        assertTrue(
            "next MCP task must not be rejected busy: $next",
            next["status"]?.jsonPrimitive?.contentOrNull != "failed",
        )
        val nextDone = toolPayload(h.mcpServer.getTaskForTest(nextId, waitSeconds = 5))
        assertEquals("succeeded", nextDone["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals("恢复完成", nextDone["result"]?.jsonObject?.get("summary")?.jsonPrimitive?.contentOrNull)
        assertEquals(2, h.provider.decideCalls.get())
    }

    @Test
    fun stopTaskWhileWaitingConfirmationCancelsTerminalAndClearsPending() {
        val h = harness(
            ScriptedProvider(
                listOf(
                    { tapSendDecision() },
                    { finishDecision("不应执行", "发送") },
                ),
            ),
        )
        val submitted = runTask(h, "看看屏幕上的发送按钮并点击它")
        val taskId = taskIdOf(submitted)
        waitUntil(5_000L) { h.confirmation.pending.value != null }
        val pending = h.confirmation.pending.value ?: error("confirmation pending missing")

        val stop = toolPayload(h.mcpServer.stopTaskForTest(taskId))
        assertEquals(
            "stop_task must accept cancel while confirmation is pending: $stop",
            "true",
            stop["cancel_accepted"]?.jsonPrimitive?.contentOrNull,
        )
        // H16-02: cancellation is accepted before the durable record lands; stop_task reports the
        // transient non-terminal "running / 正在取消" receipt until persistence completes.
        val stopStatus = stop["status"]?.jsonPrimitive?.contentOrNull
        assertTrue(
            "stop_task must report cancelled or cancelling: $stop",
            stopStatus == "cancelled" || stopStatus == "running",
        )
        if (stopStatus != "cancelled") {
            assertEquals("false", stop["terminal"]?.jsonPrimitive?.contentOrNull)
            val stopLast = stop["progress"]?.jsonObject?.get("last_action")?.jsonPrimitive?.contentOrNull.orEmpty()
            assertTrue("cancelling receipt must explain persistence wait: $stop", stopLast.contains("正在取消"))
        }
        waitUntil(5_000L) { h.confirmation.pending.value == null }
        assertTrue("stopped task must not dispatch tap: ${h.service.actions}", h.service.actions.isEmpty())
        assertEquals(1, h.provider.decideCalls.get())
        assertTrue("cancelled confirmation must stay cancelled for the same request instance",
            h.confirmation.pending.value == null && pending.instanceId.isNotBlank())
        val after = toolPayload(h.mcpServer.getTaskForTest(taskId, waitSeconds = 5))
        assertEquals("cancelled", after["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals("mcp_stop", after["result"]?.jsonObject?.get("cancel_reason")?.jsonPrimitive?.contentOrNull)
    }
}
