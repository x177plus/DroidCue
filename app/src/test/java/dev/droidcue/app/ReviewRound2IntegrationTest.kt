package dev.droidcue.app

import dev.droidcue.app.accessibility.ClipboardRestorePolicy
import dev.droidcue.app.accessibility.ElementBounds
import dev.droidcue.app.accessibility.ElementResolveResult
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.LiveFrameSafetyState
import dev.droidcue.app.agent.ExternalToolApproval
import dev.droidcue.app.agent.elementIdentity
import dev.droidcue.app.agent.externalApprovalAllowsExecution
import dev.droidcue.app.agent.mapVisionRefinePoint
import dev.droidcue.app.agent.runModelCallWithTimeout
import dev.droidcue.app.agent.runVisionAssistantCall
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.execution.ActionDispatchBoundary
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.ElementActionPolicy
import dev.droidcue.app.execution.ElementGestureExecutor
import dev.droidcue.app.execution.GestureDispatchState
import dev.droidcue.app.provider.AnthropicProvider
import dev.droidcue.app.provider.GeminiProvider
import dev.droidcue.app.provider.ModelStreamException
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.OpenAiCompatibleProvider
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.realtime.AudioWritePolicy
import dev.droidcue.app.realtime.GeminiLiveProtocol
import dev.droidcue.app.realtime.GeminiLiveSession
import dev.droidcue.app.realtime.LiveActionExecutor
import dev.droidcue.app.realtime.LiveBatchTracker
import dev.droidcue.app.realtime.LiveBounds
import dev.droidcue.app.realtime.LiveCallCoordinator
import dev.droidcue.app.realtime.LiveExecutionResult
import dev.droidcue.app.realtime.LiveFrameGuard
import dev.droidcue.app.realtime.LiveReceiptPolicy
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveTakeOverState
import dev.droidcue.app.realtime.LiveToolBridge
import dev.droidcue.app.realtime.LiveToolContext
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.RealtimeConnectionState
import dev.droidcue.app.realtime.RealtimeSession
import dev.droidcue.app.realtime.RealtimeSessionConfig
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.realtime.RealtimeToolElement
import dev.droidcue.app.safety.RiskAssessment
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.LockWindowBinding
import dev.droidcue.app.safety.LockWindowIdentity
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.safety.UnlockWindowPolicy
import dev.droidcue.app.task.ConfirmationChannel
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.LiveSessionAdmission
import dev.droidcue.app.task.LiveSessionReservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Round-2 cross-layer integration tests: real ConfirmationManager / LiveToolBridge / providers /
 * GeminiLiveSession / coordinators, covering the security timing windows identified by the review.
 */
class ReviewRound2IntegrationTest {
    private val settingsAllOn = AppSettings(
        confirmSend = true,
        confirmSecurity = true,
        confirmChange = true,
        confirmDelete = true,
        confirmMoney = true,
    )

    private fun okClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private fun turn(): ModelTurn = ModelTurn(
        instruction = "点击",
        snapshotPrompt = "界面",
        lastActionResult = null,
        screenshotBase64 = null,
        screenshotWidth = 0,
        screenshotHeight = 0,
        step = 1,
        maxSteps = 1,
    )

    private fun toolSpec(name: String = "tap", required: List<String> = listOf("snapshotId", "elementId")): ToolSpec =
        ToolSpec(
            name = name,
            description = "测试工具",
            parameters = Json.parseToJsonElement(
                """{"type":"object","properties":{"snapshotId":{"type":"string"},"elementId":{"type":"integer"},"text":{"type":"string"}},"required":${required.joinToString(",", "[", "]") { "\"$it\"" }},"additionalProperties":false}""",
            ).jsonObject,
        )

    private fun liveElement(
        id: Int,
        label: String,
        text: String = label,
        left: Int = 0,
        top: Int = 0,
        right: Int = 100,
        bottom: Int = 100,
        checkable: Boolean = false,
        checked: Boolean = false,
        editable: Boolean = false,
        clickable: Boolean = true,
        viewId: String = "",
        className: String = "Button",
    ) = RealtimeToolElement(
        id = id,
        label = label,
        checkable = checkable,
        checked = checked,
        editable = editable,
        source = "tree",
        bounds = LiveBounds(left, top, right, bottom),
        clickable = clickable,
        viewId = viewId,
        className = className,
        text = text,
    )

    private fun liveSnapshot(
        snapshotId: String = "A1",
        packageName: String = "com.example.app",
        fingerprint: String = "fp1",
        elements: List<RealtimeToolElement> = listOf(liveElement(0, "发送")),
    ) = LiveScreenSnapshot(
        snapshotId = snapshotId,
        packageName = packageName,
        fingerprint = fingerprint,
        hasSensitiveField = false,
        secureBlocked = false,
        summary = "[界面快照] snapshot_id=$snapshotId 前台=$packageName",
        elements = elements,
        width = 1000,
        height = 1000,
        windowPackages = listOf(packageName),
        riskElements = elements,
    )

    private fun request(
        requestId: String,
        sessionId: String = "live-1",
        action: String = "点击「发送」",
        timeoutMs: Long = 3_000,
    ) = ConfirmationRequest(
        title = "要发送这条内容吗？",
        targetApp = "App",
        action = action,
        objectText = "hi",
        riskLabel = "发送",
        riskNote = "note",
        timeoutMs = timeoutMs,
        requestId = requestId,
        sessionId = sessionId,
    )

    // ---------------------------------------------------------------------
    // Scenario 1: confirmation request instance binding + cancel/register race
    // ---------------------------------------------------------------------

    @Test
    fun confirmationAReplacedByBCannotBeApprovedByLateA() = runBlocking {
        val manager = ConfirmationManager()
        val waiterA = async(Dispatchers.Default) { manager.request(request("callA")) }
        val pendingA = withTimeout(2_000) { manager.pending.first { it != null } }!!
        assertTrue(manager.cancelRequest("callA"))
        assertEquals(ConfirmationChoice.CANCELLED, withTimeout(2_000) { waiterA.await() })

        val waiterB = async(Dispatchers.Default) { manager.request(request("callB", action = "点击「删除」")) }
        val pendingB = withTimeout(2_000) { manager.pending.first { it != null } }!!
        assertNotEquals(pendingA.instanceId, pendingB.instanceId)
        // Late click/voice for A (old instance token + old request id) must never approve B.
        assertFalse(manager.approve(ConfirmationChannel.OVERLAY_BUTTON, pendingA.instanceId, pendingA.requestId, pendingA.sessionId))
        assertFalse(manager.deny(ConfirmationChannel.PHONE_DIALOG, pendingA.instanceId, pendingA.requestId, pendingA.sessionId))
        assertFalse(manager.approve(ConfirmationChannel.OVERLAY_BUTTON, pendingB.instanceId, pendingA.requestId, pendingB.sessionId))
        assertFalse(manager.approve(ConfirmationChannel.OVERLAY_BUTTON, "wrong-instance", pendingB.requestId, pendingB.sessionId))
        assertTrue(manager.hasPending())
        assertTrue(manager.approve(ConfirmationChannel.PHONE_DIALOG, pendingB.instanceId, pendingB.requestId, pendingB.sessionId))
        assertEquals(ConfirmationChoice.APPROVED, withTimeout(2_000) { waiterB.await() })
        assertFalse(manager.hasPending())
    }

    @Test
    fun cancelBeforeRegistrationAndRegistrationRaceNeverLeavesPendingConfirmation() = runBlocking {
        repeat(40) {
            val manager = ConfirmationManager()
            val cancelledFlag = AtomicBoolean(false)
            val start = CountDownLatch(1)
            val job = async(Dispatchers.Default) {
                start.await()
                manager.request(
                    request("callRace", timeoutMs = 2_000),
                    cancelCheck = { cancelledFlag.get() },
                )
            }
            val canceller = Thread {
                start.countDown()
                cancelledFlag.set(true)
                manager.cancelRequest("callRace")
            }
            canceller.start()
            canceller.join(2_000)
            val choice = withTimeout(4_000) { job.await() }
            assertEquals(ConfirmationChoice.CANCELLED, choice)
            assertFalse("race left a pending confirmation", manager.hasPending())
        }
    }

    // ---------------------------------------------------------------------
    // Scenario 2: same resourceId controls + approval bound to the hit target
    // ---------------------------------------------------------------------

    @Test
    fun sameResourceIdTargetsResolveUniquelyAndApprovalBindsSecondControl() = runBlocking {
        val first = liveElement(
            id = 0, label = "WLAN", text = "WLAN", left = 0, top = 0, right = 100, bottom = 50,
            checkable = true, checked = true, viewId = "com.example:id/row_switch", className = "Switch",
        )
        val second = liveElement(
            id = 1, label = "蓝牙", text = "蓝牙", left = 0, top = 60, right = 100, bottom = 110,
            checkable = true, checked = false, viewId = "com.example:id/row_switch", className = "Switch",
        )
        val firstSpec = ElementTargetSpec(
            bounds = ElementBounds(0, 0, 100, 50), viewId = "com.example:id/row_switch", text = "WLAN",
            className = "Switch", checkable = true, checked = true, clickable = true, editable = false,
            enabled = true, packageName = "com.example.app",
        )
        val secondSpec = ElementTargetSpec(
            bounds = ElementBounds(0, 60, 100, 110), viewId = "com.example:id/row_switch", text = "蓝牙",
            className = "Switch", checkable = true, checked = false, clickable = true, editable = false,
            enabled = true, packageName = "com.example.app",
        )
        val candidates = listOf(firstSpec, secondSpec)
        // Exact bounds+attributes pick the second control, not the first node with the same resource id.
        assertEquals(ElementResolveResult.Unique(1), ElementTargetResolver.resolve(secondSpec, candidates))
        // Without bounds and without a distinguishing text/attr anchor, identical same-id controls
        // are ambiguous: refuse instead of picking the first.
        val duplicateRows = listOf(
            secondSpec.copy(bounds = ElementBounds(0, 0, 100, 50)),
            secondSpec.copy(bounds = ElementBounds(0, 60, 100, 110)),
        )
        assertTrue(
            ElementTargetResolver.resolve(secondSpec.copy(bounds = null), duplicateRows) is ElementResolveResult.Ambiguous,
        )
        // A node whose attributes/semantics changed no longer matches the snapshot element.
        assertEquals(
            ElementResolveResult.NotFound,
            ElementTargetResolver.resolve(secondSpec.copy(text = "旧标签"), candidates),
        )

        val snapshot = liveSnapshot(elements = listOf(first, second))
        var confirmations = 0
        var captured: LiveToolContext? = null
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> confirmations++; ConfirmationChoice.APPROVED },
            executor = LiveActionExecutor { _, ctx, _ ->
                captured = ctx
                LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
        )
        val outcome = bridge.handle(
            RealtimeToolCall("c1", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 1) }),
            LiveToolContext(settings = settingsAllOn, snapshot = snapshot, sessionId = "live-1", connectionGeneration = 7),
        )
        assertTrue(outcome.ok)
        assertEquals(1, confirmations)
        val approval = captured!!.approval!!
        assertEquals(1, approval.elementId)
        assertEquals("蓝牙", approval.elementLabel)
        assertEquals(1, approval.targetElementId)
        val secondIdentity = elementIdentity(
            label = "蓝牙", text = "蓝牙", description = "", hint = "",
            viewId = "com.example:id/row_switch", className = "Switch", bounds = "0,60,100,110",
            checkable = true, checked = false, clickable = true, longClickable = false,
            scrollable = false, editable = false, enabled = true,
        )
        val firstIdentity = elementIdentity(
            label = "WLAN", text = "WLAN", description = "", hint = "",
            viewId = "com.example:id/row_switch", className = "Switch", bounds = "0,0,100,50",
            checkable = true, checked = true, clickable = true, longClickable = false,
            scrollable = false, editable = false, enabled = true,
        )
        // Approval binds the snapshot element plus the real accepting-chain identity AND the
        // coordinate-gesture acceptor at the element center (B2 shared helper).
        val effectiveIdentity = dev.droidcue.app.safety.EffectiveTargetPolicy.resolveExplicitWithGesture(
            elements = listOf(
                dev.droidcue.app.safety.RiskTarget(0, "WLAN", 0, 0, 100, 50, checkable = true, clickable = true),
                dev.droidcue.app.safety.RiskTarget(1, "蓝牙", 0, 60, 100, 110, checkable = true, clickable = true),
            ),
            target = dev.droidcue.app.safety.RiskTarget(1, "蓝牙", 0, 60, 100, 110, checkable = true, clickable = true),
            toggle = true,
            screenWidth = 1000,
            screenHeight = 1000,
            includeGesture = true,
        ).identity
        assertTrue(effectiveIdentity.contains("\u0002gesture="))
        val approvedFingerprint = dev.droidcue.app.agent.approvalTargetFingerprint(secondIdentity, effectiveIdentity)
        assertEquals(approvedFingerprint, approval.targetFingerprint)
        assertTrue(approval.targetFingerprint.contains("|effective="))
        assertFalse(approval.targetFingerprint.contains("WLAN"))

        val mustConfirm = RiskAssessment(RiskLevel.CHANGE, "toggle", mustConfirm = true)
        val snap = dev.droidcue.app.accessibility.UiSnapshot(
            id = "A1", packageName = "com.example.app", windowPackages = listOf("com.example.app"),
            width = 1000, height = 1000, rotation = 0, timestamp = 0L, elements = emptyList(),
            pageText = "", fingerprint = "fp1", busy = false, hasSensitiveField = false,
        )
        val args = buildJsonObject { put("snapshotId", "A1"); put("elementId", 1) }
        // Execution-time check accepts only the second control's identity, never the first node's.
        assertFalse(
            externalApprovalAllowsExecution(
                mustConfirm, approval, "c1", "tap", args, "com.example.app", snap, 1, "蓝牙", firstIdentity, 0,
            ),
        )
        assertTrue(
            externalApprovalAllowsExecution(
                mustConfirm, approval, "c1", "tap", args, "com.example.app", snap, 1, "蓝牙", approvedFingerprint, 1,
            ),
        )
    }

    // ---------------------------------------------------------------------
    // Scenario 3: overlay settle window cancel / app switch => 0 dispatched gestures
    // ---------------------------------------------------------------------

    @Test
    fun overlaySettleCancelOrSwitchToWeChatDispatchesZeroGestures() = runBlocking {
        // Cancellation during the 70ms overlay settle window.
        val cancelled = AtomicBoolean(false)
        var gestures = 0
        val cancelBoundary = ActionDispatchBoundary(
            state = {
                DispatchCheckState(
                    cancelled = cancelled.get(),
                    deviceLocked = false,
                    activePackage = "com.example.app",
                    windowPackages = listOf("com.example.app"),
                    expectedPackage = "com.example.app",
                )
            },
            suppressOverlay = { block ->
                delay(70)
                cancelled.set(true)
                block()
            },
        )
        val cancelOutcome = cancelBoundary.dispatch { gestures++; true }
        assertEquals(DispatchDenyKind.CANCELLED, cancelOutcome.denied?.kind)
        assertFalse(cancelOutcome.gestureStarted)
        assertEquals(0, gestures)

        // User switches to WeChat during the settle window.
        val activePackage = AtomicReference("com.example.app")
        var wechatGestures = 0
        val wechatBoundary = ActionDispatchBoundary(
            state = {
                DispatchCheckState(
                    activePackage = activePackage.get(),
                    windowPackages = listOf(activePackage.get()),
                    expectedPackage = "com.example.app",
                )
            },
            suppressOverlay = { block ->
                delay(70)
                activePackage.set("com.tencent.mm")
                block()
            },
        )
        val wechatOutcome = wechatBoundary.dispatch { wechatGestures++; true }
        assertEquals(DispatchDenyKind.PROTECTED_APP, wechatOutcome.denied?.kind)
        assertEquals(0, wechatGestures)

        // User switches to another normal app => expected package mismatch denies before dispatch.
        val otherPackage = AtomicReference("com.example.app")
        var otherGestures = 0
        val switchBoundary = ActionDispatchBoundary(
            state = {
                DispatchCheckState(
                    activePackage = otherPackage.get(),
                    windowPackages = listOf(otherPackage.get()),
                    expectedPackage = "com.example.app",
                )
            },
            suppressOverlay = { block ->
                delay(70)
                otherPackage.set("com.other.app")
                block()
            },
        )
        val switchOutcome = switchBoundary.dispatch { otherGestures++; true }
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, switchOutcome.denied?.kind)
        assertEquals(0, otherGestures)

        // Live connection generation going stale during settle also denies without dispatch.
        val connectionStale = AtomicBoolean(false)
        var staleGestures = 0
        val staleBoundary = ActionDispatchBoundary(
            state = {
                DispatchCheckState(
                    connectionStale = connectionStale.get(),
                    activePackage = "com.example.app",
                    expectedPackage = "com.example.app",
                )
            },
            suppressOverlay = { block ->
                delay(70)
                connectionStale.set(true)
                block()
            },
        )
        val staleOutcome = staleBoundary.dispatch { staleGestures++; true }
        assertEquals(DispatchDenyKind.CONNECTION_STALE, staleOutcome.denied?.kind)
        assertEquals(0, staleGestures)

        // With no denial the gesture runs exactly once.
        var okGestures = 0
        val okBoundary = ActionDispatchBoundary(
            state = { DispatchCheckState(activePackage = "com.example.app", expectedPackage = "com.example.app") },
            suppressOverlay = { block -> delay(5); block() },
        )
        val okOutcome = okBoundary.dispatch { okGestures++; true }
        assertNull(okOutcome.denied)
        assertTrue(okOutcome.gestureStarted)
        assertEquals(1, okGestures)
    }

    // ---------------------------------------------------------------------
    // Scenario 4: FLAG_SECURE element scroll failure never degrades to coordinate swipe
    // ---------------------------------------------------------------------

    @Test
    fun flagSecureElementScrollFailureNeverFallsBackToCoordinateSwipe() = runBlocking {
        // Production policy used by performScroll/performSetToggle/performTapElement/longPress.
        val secureFail = ElementActionPolicy.gestureFallback(
            SecureScreenState.SECURE_BLOCKED, nodeActionSucceeded = false, nodeAvailable = true,
        )
        assertTrue(secureFail is ElementActionPolicy.Fallback.Fail)
        assertFalse(ElementActionPolicy.allowGestureFallback(SecureScreenState.SECURE_BLOCKED, false, true))
        assertTrue((secureFail as ElementActionPolicy.Fallback.Fail).message.contains("FLAG_SECURE"))
        val secureMissing = ElementActionPolicy.gestureFallback(SecureScreenState.SECURE_BLOCKED, false, false)
        assertTrue(secureMissing is ElementActionPolicy.Fallback.Fail)
        val secureSuccess = ElementActionPolicy.gestureFallback(SecureScreenState.SECURE_BLOCKED, true, true)
        assertTrue(secureSuccess is ElementActionPolicy.Fallback.Fail) // policy reports no fallback needed

        // Unprobed FLAG_SECURE state: node actions may run, coordinate fallback is forbidden.
        assertTrue(ElementActionPolicy.gestureFallback(SecureScreenState.UNPROBED, false, true) is ElementActionPolicy.Fallback.Fail)
        assertTrue(ElementActionPolicy.gestureFallback(SecureScreenState.UNPROBED, false, false) is ElementActionPolicy.Fallback.Fail)
        assertTrue(ElementActionPolicy.gestureFallback(SecureScreenState.ALLOWED, false, true) is ElementActionPolicy.Fallback.Gesture)

        // Production injectable runner: count REAL gesture executions, not a re-implemented branch.
        var gestures = 0
        val secureBlockedRunner = ElementGestureExecutor(
            nodeAction = { false },
            gestureAction = { gestures++; GestureDispatchState.COMPLETED },
        )
        assertTrue(secureBlockedRunner.execute(SecureScreenState.SECURE_BLOCKED, true) is ElementGestureExecutor.Result.Failed)
        assertTrue(secureBlockedRunner.execute(SecureScreenState.SECURE_BLOCKED, false) is ElementGestureExecutor.Result.Failed)
        assertTrue(secureBlockedRunner.execute(SecureScreenState.UNPROBED, true) is ElementGestureExecutor.Result.Failed)
        assertEquals(0, gestures)

        val allowedRunner = ElementGestureExecutor(
            nodeAction = { false },
            gestureAction = { gestures++; GestureDispatchState.COMPLETED },
        )
        val allowedOutcome = allowedRunner.execute(SecureScreenState.ALLOWED, true)
        assertTrue(allowedOutcome is ElementGestureExecutor.Result.GestureAttempted)
        assertEquals(1, gestures)

        val nodeRunner = ElementGestureExecutor(
            nodeAction = { true },
            gestureAction = { gestures++; GestureDispatchState.COMPLETED },
        )
        assertEquals(ElementGestureExecutor.Result.NodeCompleted, nodeRunner.execute(SecureScreenState.UNPROBED, true))
        assertEquals(1, gestures)

        // OCR "elements" are coordinate gestures, so a scroll with only an OCR/unknown target is still blocked.
        assertTrue(dev.droidcue.app.safety.ActionRiskPolicy.isCoordinateAction("scroll", false))
        assertFalse(dev.droidcue.app.safety.ActionRiskPolicy.isCoordinateAction("scroll", true))
    }

    // ---------------------------------------------------------------------
    // Scenario 5: complete JSON terminal states (SSE / direct JSON / fallback / non-stream)
    // ---------------------------------------------------------------------

    @Test
    fun completeJsonTerminalStatesNeverExecuteActions() = runBlocking {
        val client = okClient()
        val server = MockWebServer()
        server.start()
        try {
            val decisionTurn = turn()
            val tool = toolSpec()
            val tools = listOf(tool)
            // Real production execution boundary with a counting action executor: a decision only
            // reaches this counter if it passes real schema validation and the Live bridge.
            val executions = AtomicInteger(0)
            val countingBridge = LiveToolBridge(
                safetyGate = SafetyGate(),
                awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
                executor = LiveActionExecutor { _, _, _ ->
                    executions.incrementAndGet()
                    LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
                },
            )
            suspend fun dev.droidcue.app.provider.ModelProvider.decideAndDispatch(
                turn: dev.droidcue.app.provider.ModelTurn,
                tools: List<dev.droidcue.app.provider.ToolSpec>,
            ) {
                val decision = dev.droidcue.app.agent.runModelCallWithTimeout(this, 120_000L, "模型决策") {
                    decide("sys", turn, tools)
                } ?: throw ModelStreamException("模型决策超时")
                decision.toolCalls.forEach { call ->
                    countingBridge.handle(
                        RealtimeToolCall(call.id, call.name, call.arguments),
                        LiveToolContext(settings = settingsAllOn, snapshot = liveSnapshot(snapshotId = "A1")),
                    )
                }
            }

            // Positive control: the SAME group/input (snapshot A1 element 0) with a valid complete
            // JSON tool_calls terminal reaches the real bridge/executor exactly once.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"choices":[{"finish_reason":"tool_calls","message":{"content":null,"tool_calls":[{"id":"ok1","type":"function","function":{"name":"tap","arguments":"{\"snapshotId\":\"A1\",\"elementId\":0}"}}]}}]}""",
                ),
            )
            val positive = OpenAiCompatibleProvider(client, server.url("/v1").toString(), "gpt-4o-mini", "k", streaming = true)
            positive.decideAndDispatch(decisionTurn, tools)
            assertEquals(1, executions.get())

            // OpenAI direct JSON (Content-Type: application/json on the stream request) with length.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"choices":[{"finish_reason":"length","message":{"content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"tap","arguments":"{\"snapshotId\":\"A1\",\"elementId\":0}"}}]}}]}""",
                ),
            )
            val openAi = OpenAiCompatibleProvider(client, server.url("/v1").toString(), "gpt-4o-mini", "k", streaming = true)
            val openAiLengthOutcome = runCatching { openAi.decideAndDispatch(decisionTurn, tools) }
            val openAiLength = openAiLengthOutcome.exceptionOrNull()
            assertTrue("OpenAI length JSON must be terminal: $openAiLength", openAiLength is ModelStreamException)
            // OpenAI refusal field on a complete JSON response.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"choices":[{"finish_reason":"stop","message":{"content":null,"refusal":"不能帮助","tool_calls":[{"id":"c1","type":"function","function":{"name":"tap","arguments":"{\"snapshotId\":\"A1\",\"elementId\":0}"}}]}}]}""",
                ),
            )
            val openAiRefusalOutcome = runCatching { openAi.decideAndDispatch(decisionTurn, tools) }
            val openAiRefusal = openAiRefusalOutcome.exceptionOrNull()
            assertTrue(openAiRefusal is ModelStreamException)
            // Non-streaming (fallback JSON) OpenAI length.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"choices":[{"finish_reason":"length","message":{"content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"tap","arguments":"{\"snapshotId\":\"A1\",\"elementId\":0}"}}]}}]}""",
                ),
            )
            val openAiNonStream = OpenAiCompatibleProvider(client, server.url("/v1").toString(), "gpt-4o-mini", "k", streaming = false)
            val nonStreamOutcome = runCatching { openAiNonStream.decideAndDispatch(decisionTurn, tools) }
            val nonStreamError = nonStreamOutcome.exceptionOrNull()
            assertTrue(nonStreamError is ModelStreamException)
            // Anthropic complete JSON with max_tokens and complete tool_use input.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"stop_reason":"max_tokens","content":[{"type":"tool_use","id":"toolu_1","name":"tap","input":{"snapshotId":"A1","elementId":0}}]}""",
                ),
            )
            val anthropic = AnthropicProvider(client, server.url("/").toString(), "claude-sonnet-4", "k", streaming = true)
            val anthropicMaxOutcome = runCatching { anthropic.decideAndDispatch(decisionTurn, tools) }
            val anthropicMax = anthropicMaxOutcome.exceptionOrNull()
            assertTrue("Anthropic max_tokens JSON must be terminal", anthropicMax is ModelStreamException)
            // Anthropic refusal stop reason.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"stop_reason":"refusal","content":[{"type":"tool_use","id":"toolu_1","name":"tap","input":{"snapshotId":"A1","elementId":0}}]}""",
                ),
            )
            val anthropicRefusalOutcome = runCatching { anthropic.decideAndDispatch(decisionTurn, tools) }
            val anthropicRefusal = anthropicRefusalOutcome.exceptionOrNull()
            assertTrue(anthropicRefusal is ModelStreamException)
            // Gemini complete JSON MAX_TOKENS and SAFETY block.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"functionCall":{"name":"tap","args":{"snapshotId":"A1","elementId":0}}}]}}]}""",
                ),
            )
            val gemini = GeminiProvider(client, server.url("/").toString(), "gemini-2.0-flash", "k", streaming = true)
            val geminiMaxOutcome = runCatching { gemini.decideAndDispatch(decisionTurn, tools) }
            val geminiMax = geminiMaxOutcome.exceptionOrNull()
            assertTrue("Gemini MAX_TOKENS JSON must be terminal", geminiMax is ModelStreamException)
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"promptFeedback":{"blockReason":"SAFETY"},"candidates":[]}""",
                ),
            )
            val geminiSafetyOutcome = runCatching { gemini.decideAndDispatch(decisionTurn, tools) }
            val geminiSafety = geminiSafetyOutcome.exceptionOrNull()
            assertTrue(geminiSafety is ModelStreamException)
            // No terminal response may execute an action beyond the single positive control.
            assertEquals(1, executions.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun wrongContentTypeAndBomFullJsonIsReusedWithoutSecondRequest() = runBlocking {
        val client = okClient()
        val server = MockWebServer()
        server.start()
        try {
            val body = "\uFEFF \n\t" + """{"choices":[{"finish_reason":"stop","message":{"content":"直接返回"}}]}"""
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(body),
            )
            val provider = OpenAiCompatibleProvider(client, server.url("/v1").toString(), "gpt-4o-mini", "k", streaming = true)
            assertEquals("直接返回", provider.complete("sys", "你好"))
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // ---------------------------------------------------------------------
    // Scenario 6: vision refine partial stream timeout => no coarse coordinate execution
    // ---------------------------------------------------------------------

    @Test
    fun visionRefinePartialStreamTimeoutNeverExecutesCoarseCoordinates() = runBlocking {
        val client = okClient()
        val server = MockWebServer()
        server.start()
        try {
            val firstEvent = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"tap","arguments":"{\"elementId\":"}}]}}]}"""
            val body = firstEvent + "\n\n: " + "x".repeat(4000) + "\n\n"
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(body)
                    .throttleBody(8, 4, TimeUnit.MILLISECONDS),
            )
            val provider = OpenAiCompatibleProvider(
                client, server.url("/v1").toString(), "gpt-4o-mini", "k",
                streaming = true, requestTimeoutMs = 20_000L,
            )
            val outcome = runCatching {
                runVisionAssistantCall(provider, 1200L, "视觉精修") {
                    provider.decide("sys", turn(), listOf(toolSpec()))
                }
            }
            val error = outcome.exceptionOrNull()
            assertTrue("Expected ModelStreamException on partial timeout, got $error", error is ModelStreamException)
            assertTrue(error!!.message!!.contains("部分内容"))
            // Production wrapper throws on partial-content timeout, so no decision can reach coordinates.
            assertNull(outcome.getOrNull())
        } finally {
            server.shutdown()
        }
    }

    // ---------------------------------------------------------------------
    // Scenario 7: live vs web live concurrent start only one succeeds
    // ---------------------------------------------------------------------

    @Test
    fun liveAndWebLiveConcurrentStartOnlyOneWins() {
        repeat(60) {
            val reservation = LiveSessionReservation()
            val admission = LiveSessionAdmission(reservation)
            val start = CountDownLatch(1)
            val successes = AtomicReference(mutableListOf<LiveSessionReservation.Kind>())
            val lock = Any()
            val realtime = Thread {
                start.await()
                if (admission.tryAcquire(LiveSessionReservation.Kind.REALTIME) { null } is LiveSessionAdmission.Result.Acquired) {
                    synchronized(lock) { successes.get().add(LiveSessionReservation.Kind.REALTIME) }
                }
            }
            val web = Thread {
                start.await()
                if (admission.tryAcquire(LiveSessionReservation.Kind.WEB_LIVE) { null } is LiveSessionAdmission.Result.Acquired) {
                    synchronized(lock) { successes.get().add(LiveSessionReservation.Kind.WEB_LIVE) }
                }
            }
            realtime.start()
            web.start()
            start.countDown()
            realtime.join(2_000)
            web.join(2_000)
            assertEquals(1, successes.get().size)
            assertTrue(reservation.isHeld())
            // Release lets the other kind acquire.
            reservation.release(successes.get().single())
            assertFalse(reservation.isHeld())
            assertTrue(admission.tryAcquire(LiveSessionReservation.Kind.PHONE_LIVE) { null } is LiveSessionAdmission.Result.Acquired)
        }
        // Precheck failure does not acquire the reservation.
        val reservation = LiveSessionReservation()
        val admission = LiveSessionAdmission(reservation)
        val rejected = admission.tryAcquire(LiveSessionReservation.Kind.WEB_LIVE) { "冲突" }
        assertTrue(rejected is LiveSessionAdmission.Result.Rejected)
        assertFalse(reservation.isHeld())
        assertTrue(admission.tryAcquire(LiveSessionReservation.Kind.REALTIME) { null } is LiveSessionAdmission.Result.Acquired)
    }

    // ---------------------------------------------------------------------
    // Scenario 8: late callback from old connection cannot pollute new queue/confirmations
    // ---------------------------------------------------------------------

    @Test
    fun oldConnectionCallbackCannotPolluteNewQueueOrConfirmation() = runBlocking {
        val coordinator = LiveCallCoordinator()
        coordinator.startSession()
        val session = coordinator.currentSessionGeneration()
        val oldConnection = coordinator.currentConnectionGeneration()
        val snapA = liveSnapshot(snapshotId = "A1")
        coordinator.updateAdvertisedSnapshot(session, oldConnection, snapA)
        assertNotNull(coordinator.enqueue(listOf(RealtimeToolCall("old", "tap", buildJsonObject { })), session, oldConnection))

        // Reconnect opens a new connection generation.
        val newConnection = coordinator.openConnection(session)
        assertTrue(newConnection > oldConnection)
        val snapB = liveSnapshot(snapshotId = "B1", fingerprint = "fpB")
        coordinator.updateAdvertisedSnapshot(session, newConnection, snapB)

        // Late callback carrying the old immutable generation is rejected atomically.
        assertNull(coordinator.enqueue(listOf(RealtimeToolCall("late", "tap", buildJsonObject { })), session, oldConnection))
        assertTrue(coordinator.cancel(listOf("late"), session, oldConnection).isEmpty())
        assertFalse(coordinator.isCallCancelled("late"))
        assertNull(coordinator.enqueue(listOf(RealtimeToolCall("x", "tap", buildJsonObject { })), session - 1, newConnection))
        // Old connection outcome snapshot must not overwrite the new advertised snapshot.
        coordinator.applyToolOutcomeSnapshot(session, oldConnection, snapA, baseSnapshotId = "A1")
        assertEquals("B1", coordinator.advertisedSnapshot()?.snapshotId)
        val fresh = coordinator.enqueue(listOf(RealtimeToolCall("new", "tap", buildJsonObject { })), session, newConnection)!!
        assertEquals("B1", fresh.snapshot?.snapshotId)
        assertEquals(newConnection, fresh.connectionGeneration)

        // Confirmation cancellation is scoped by real LIVE source + session id + request id.
        val manager = ConfirmationManager()
        val liveRequest = ConfirmationRequest(
            title = "确认", targetApp = "App", action = "点击", objectText = "hi",
            riskLabel = "发送", riskNote = "note", timeoutMs = 3_000,
            source = dev.droidcue.app.task.ConfirmationSource.LIVE_REALTIME,
            requestId = "callNew", sessionId = "live-2",
            allowedChannels = ConfirmationRequest.PHONE_ONLY_CHANNELS,
        )
        val waiter = async(Dispatchers.Default) { manager.request(liveRequest) }
        val pending = withTimeout(2_000) { manager.pending.first { it != null } }!!
        // Old session/old call id cannot cancel the new session's confirmation.
        assertFalse(
            manager.cancelWhere {
                it.source == dev.droidcue.app.task.ConfirmationSource.LIVE_REALTIME &&
                    it.sessionId == "live-1" && it.requestId == "callNew"
            },
        )
        assertTrue(manager.hasPending())
        // Web channel cannot approve a phone-only Live confirmation.
        assertFalse(manager.approve(ConfirmationChannel.WEB_API, pending.instanceId, pending.requestId, pending.sessionId))
        assertTrue(manager.approve(ConfirmationChannel.OVERLAY_BUTTON, pending.instanceId, pending.requestId, pending.sessionId))
        assertEquals(ConfirmationChoice.APPROVED, withTimeout(2_000) { waiter.await() })
    }

    // ---------------------------------------------------------------------
    // Scenario 9: self UI / protected page / readback failure => no stale summary in receipt
    // ---------------------------------------------------------------------

    @Test
    fun postActionSelfProtectedOrReadbackFailureNeverEchoesStaleSummary() = runBlocking {
        val baseSnap = liveSnapshot(snapshotId = "A1", elements = listOf(liveElement(0, "发送")))
        val baseCtx = LiveToolContext(
            settings = settingsAllOn,
            snapshot = baseSnap,
            sessionId = "live-1",
            connectionGeneration = 3L,
        )

        // 1) Action lands on DroidCue's own UI: it is now a normal readable/operable screen, so the
        // fresh screenshot/summary is kept and the batch continues.
        val selfTracker = LiveBatchTracker(selfPackage = "com.x177plus.droidcue")
        val selfSnap = liveSnapshot(
            snapshotId = "A2",
            packageName = "com.x177plus.droidcue",
            elements = listOf(liveElement(0, "Live 会话转写文本")),
        )
        val selfOutcome = LiveToolOutcome(
            callId = "c1", name = "launch_app", ok = true, status = LiveToolOutcome.STATUS_OK, message = "已打开",
            screenSummary = selfSnap.summary, screenSnapshot = selfSnap, freshObservation = true,
        )
        val selfObs = selfTracker.observe(selfOutcome)
        assertFalse(selfObs.selfApp)
        assertEquals(selfSnap.summary, selfObs.outcome.screenSummary)
        assertEquals(selfSnap, selfObs.outcome.screenSnapshot)
        val afterSelf = selfTracker.contextFor(baseCtx)
        assertEquals(baseSnap, afterSelf.snapshot)
        assertNull(afterSelf.blockedCode)

        // 2) Protected page / sender message: remaining calls blocked and finish carries no old summary.
        val tracker = LiveBatchTracker(selfPackage = "com.x177plus.droidcue")
        val protectedOutcome = LiveToolOutcome(
            callId = "c2", name = "tap", ok = false, status = LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
            message = "受保护", screenSummary = baseSnap.summary, screenSnapshot = baseSnap,
            screenBlockCode = LiveToolOutcome.STATUS_BLOCKED_PROTECTED, screenBlockMessage = "微信硬保护",
        )
        val obs = tracker.observe(protectedOutcome)
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, obs.blockCode)
        assertNull(obs.outcome.screenSummary)
        assertNull(obs.outcome.screenSnapshot)
        val nextCtx = tracker.contextFor(baseCtx)
        assertNull(nextCtx.snapshot)
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, nextCtx.blockedCode)

        var executed = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = LiveActionExecutor { _, _, _ ->
                executed++
                LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
        )
        val secondCall = bridge.handle(
            RealtimeToolCall("c3", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 0) }),
            nextCtx,
        )
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, secondCall.status)
        assertNull(secondCall.screenSummary)
        assertNull(secondCall.screenSnapshot)
        val finishCall = bridge.handle(
            RealtimeToolCall("c4", "finish", buildJsonObject { put("summary", "完成") }),
            nextCtx,
        )
        assertTrue(finishCall.ok)
        assertNull(finishCall.screenSummary)
        assertNull(finishCall.screenSnapshot)
        assertEquals(0, executed)

        // 3) Post-action readback failure sets screen_unavailable and never falls back to the old snapshot.
        val failTracker = LiveBatchTracker(selfPackage = "com.x177plus.droidcue")
        val readFail = LiveToolOutcome(
            callId = "c5", name = "tap", ok = true, status = LiveToolOutcome.STATUS_OK,
            message = "已点击；最新界面读取失败：timeout",
            screenSummary = null, screenSnapshot = null,
            screenBlockCode = "screen_unavailable", screenBlockMessage = "timeout",
        )
        val failObs = failTracker.observe(readFail)
        assertEquals("screen_unavailable", failObs.blockCode)
        assertNull(failObs.outcome.screenSummary)
        assertNull(failObs.outcome.screenSnapshot)
        val afterFail = failTracker.contextFor(baseCtx)
        assertNull(afterFail.snapshot)
        assertEquals("screen_unavailable", afterFail.blockedCode)

        // Bridge itself never echoes the context snapshot when the executor could not produce a fresh one.
        val noFreshBridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = LiveActionExecutor { _, _, _ ->
                LiveExecutionResult(ok = true, status = LiveToolOutcome.STATUS_OK, message = "ok", screenSummary = null, screenSnapshot = null)
            },
        )
        val noFresh = noFreshBridge.handle(
            RealtimeToolCall("c6", "press_key", buildJsonObject { put("snapshotId", "A1"); put("key", "back") }),
            baseCtx,
        )
        assertTrue(noFresh.ok)
        assertNull(noFresh.screenSummary)
        assertNull(noFresh.screenSnapshot)
    }

    // ---------------------------------------------------------------------
    // Scenario 10: WebSocket backpressure separates media from tool receipts
    // ---------------------------------------------------------------------

    @Test
    fun wsBackpressureNeverDropsCompletedToolReceipt() {
        val server = MockWebServer()
        val received = LinkedBlockingQueue<String>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {}
                override fun onMessage(webSocket: WebSocket, text: String) {
                    received.offer(text)
                    if (text.contains("\"setup\"")) {
                        webSocket.send("""{"setupComplete":{"sessionId":"s1"}}""")
                    }
                }
            }),
        )
        server.start()
        try {
            val connected = CountDownLatch(1)
            val states = CopyOnWriteArrayList<RealtimeConnectionState>()
            val listener = object : RealtimeSession.Listener {
                override fun onStateChanged(state: RealtimeConnectionState) {
                    states += state
                    if (state == RealtimeConnectionState.CONNECTED) connected.countDown()
                }
            }
            // maxQueuedBytes = -1 forces every droppable media send into the backpressure branch.
            val session = GeminiLiveSession(
                client = okClient(),
                config = RealtimeSessionConfig(
                    apiKey = "k",
                    model = "gemini-live-1",
                    systemInstruction = "sys",
                    endpoint = server.url("/ws/test").toString().replaceFirst("http://", "ws://"),
                ),
                listener = listener,
                maxQueuedBytes = -1L,
            )
            session.connect()
            assertTrue("did not connect", connected.await(5, TimeUnit.SECONDS))
            assertFalse(session.sendAudio(ByteArray(320)))
            assertFalse(session.sendFrame("AAAA"))
            val response = buildJsonObject {
                put("id", "call_1")
                put("name", "tap")
                put("response", buildJsonObject { put("status", "ok") })
            }
            assertTrue("tool receipt must bypass media backpressure", session.sendToolResponse(listOf(response)))
            var sawToolResponse = false
            val deadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < deadline && !sawToolResponse) {
                val text = received.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (text.contains("\"toolResponse\"")) sawToolResponse = true
            }
            assertTrue("server never received the tool receipt", sawToolResponse)
            session.close()

            // Receipt failure classification: explicit uncertain state, never auto-replay.
            assertEquals(LiveReceiptPolicy.SendResult.Uncertain, LiveReceiptPolicy.classify(false))
            assertEquals(LiveReceiptPolicy.SendResult.Delivered, LiveReceiptPolicy.classify(true))
            assertFalse(LiveReceiptPolicy.allowFurtherToolCalls(true))
            assertTrue(LiveReceiptPolicy.uncertainNotice().isNotBlank())
        } finally {
            server.shutdown()
        }
    }

    // ---------------------------------------------------------------------
    // Additional closure checks: scanned unknown, sensitive-field boundaries, unlock scoping,
    // clipboard policy, AudioTrack write policy, Live handshake, H3 snapshot echo, SSE fixes
    // ---------------------------------------------------------------------

    @Test
    fun sensitiveFieldBoundariesAvoidHotpotFalsePositiveButCatchOtpFields() {
        assertFalse(ScreenAccessPolicy.isSensitiveField(false, true, viewId = "com.hotpot.app:id/search_input"))
        assertFalse(ScreenAccessPolicy.isSensitiveField(false, true, text = "hotpot restaurant", hint = "搜索"))
        assertTrue(ScreenAccessPolicy.isSensitiveField(false, true, viewId = "com.app:id/et_otp"))
        assertTrue(ScreenAccessPolicy.isSensitiveField(false, true, viewId = "com.app:id/verify_code"))
        assertTrue(ScreenAccessPolicy.isSensitiveField(false, true, hint = "请输入 6 位验证码"))
        assertTrue(ScreenAccessPolicy.isSensitiveField(false, true, hint = "Enter OTP code"))
        assertTrue(ScreenAccessPolicy.isSensitiveField(true, false))
    }

    @Test
    fun unknownSensitiveScanFailsClosedEverywhere() {
        val state = LiveFrameSafetyState(
            deviceLocked = false,
            activePackage = "com.example.app",
            windowPackages = listOf("com.example.app"),
            windowChangeVersion = 5L,
            sensitiveFieldDetected = false,
            sensitiveScanIncomplete = true,
        )
        assertEquals(LiveFrameGuard.REASON_SCAN_INCOMPLETE, LiveFrameGuard.blockReason("com.example.app", 5L, state))

        val scanSnap = liveSnapshot(snapshotId = "A1").copy(sensitiveScanIncomplete = true)
        val ctx = LiveToolContext(settings = settingsAllOn, snapshot = scanSnap, sessionId = "live-1")
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = LiveActionExecutor { _, _, _ -> error("must not execute on unknown scan") },
        )
        val outcome = runBlocking {
            bridge.handle(
                RealtimeToolCall("c1", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 0) }),
                ctx,
            )
        }
        assertEquals(LiveToolOutcome.STATUS_NEEDS_USER, outcome.status)
        assertTrue(outcome.message.contains("无法确认是否存在密码或验证码"))
        assertNull(outcome.screenSummary)
        assertNull(outcome.screenSnapshot)
    }

    @Test
    fun multiReceiverTakeOverStaysPausedWhileSystemChooserIsOpen() = runBlocking {
        val state = LiveTakeOverState()
        state.begin("com.example.app", now = 0L, receiverCandidates = listOf("com.android.chrome"))
        // System chooser (android), AOSP IntentResolver and unknown OEM chooser packages all pause.
        assertTrue(state.observe("android", listOf("android"), chooserUiHint = true, now = 100L))
        val oemChooser = LiveTakeOverState()
        oemChooser.begin("com.example.app", now = 0L, receiverCandidates = listOf("com.android.chrome"))
        assertTrue(oemChooser.observe("com.oem.intentresolver", listOf("com.oem.intentresolver"), chooserUiHint = false, now = 100L))
        // Still paused while the OEM chooser is foreground.
        assertTrue(oemChooser.observe("com.oem.intentresolver", listOf("com.oem.intentresolver"), chooserUiHint = false, now = 300L))
        // User picked Chrome -> leaves chooser and automation resumes.
        assertFalse(oemChooser.observe("com.android.chrome", listOf("com.android.chrome"), chooserUiHint = false, now = 500L))
        // H5-06: returning to a non-candidate base app is NOT an automatic release exception;
        // only a receiver candidate or explicit user release resumes automation.
        val cancel = LiveTakeOverState()
        cancel.begin("com.example.app", now = 0L)
        assertTrue(cancel.observe("com.ovendor.chooser", listOf("com.ovendor.chooser"), chooserUiHint = false, now = 100L))
        assertTrue(cancel.observe("com.example.app", listOf("com.example.app"), chooserUiHint = false, now = 200L))
        assertTrue(cancel.active)
        assertFalse(cancel.observe("com.example.app", listOf("com.example.app"), chooserUiHint = false, now = 201L, explicitRelease = true))
        assertFalse(cancel.active)
        assertTrue(dev.droidcue.app.realtime.LiveTakeOverPolicy.stillPaused(true, LiveToolOutcome.STATUS_TAKE_OVER))
        assertFalse(dev.droidcue.app.realtime.LiveTakeOverPolicy.stillPaused(false, LiveToolOutcome.STATUS_TAKE_OVER))
        assertFalse(dev.droidcue.app.realtime.LiveTakeOverPolicy.stillPaused(true, LiveToolOutcome.STATUS_OK))

        val snap = liveSnapshot(snapshotId = "A1")
        val tracker = LiveBatchTracker(selfPackage = "com.x177plus.droidcue")
        val takeOver = LiveToolOutcome(
            callId = "c1", name = "open_url", ok = false, status = LiveToolOutcome.STATUS_TAKE_OVER,
            message = "已交给用户选择打开方式，自动操作已暂停",
            screenSummary = snap.summary, screenSnapshot = snap,
        )
        assertFalse(takeOver.retryable)
        val obs = tracker.observe(takeOver)
        assertEquals(LiveToolOutcome.STATUS_TAKE_OVER, obs.blockCode)
        assertNull(obs.outcome.screenSummary)
        assertNull(obs.outcome.screenSnapshot)
        val ctx = tracker.contextFor(
            LiveToolContext(settings = settingsAllOn, snapshot = snap, sessionId = "live-1", connectionGeneration = 1L),
        )
        assertNull(ctx.snapshot)
        assertEquals(LiveToolOutcome.STATUS_TAKE_OVER, ctx.blockedCode)
    }

    @Test
    fun coveredUnlabeledClickableControlForcesConfirmation() {
        val bigContainer = dev.droidcue.app.safety.RiskTarget(
            id = 1, label = "列表项", left = 0, top = 0, right = 100, bottom = 100, clickable = false,
        )
        val smallButton = dev.droidcue.app.safety.RiskTarget(
            id = 2, label = "", left = 40, top = 40, right = 60, bottom = 60, clickable = true,
        )
        val intent = dev.droidcue.app.safety.ActionRiskPolicy.classifyTap(
            listOf(bigContainer, smallButton), 500.0, 500.0, 100, 100,
        )
        assertTrue(intent.forceConfirm)
        assertTrue(intent.forceReason?.contains("无可读标签") == true)

        val ambiguousLeft = dev.droidcue.app.safety.RiskTarget(
            id = 3, label = "删除", left = 0, top = 0, right = 100, bottom = 100, clickable = true,
        )
        val ambiguousRight = dev.droidcue.app.safety.RiskTarget(
            id = 4, label = "发送", left = 0, top = 0, right = 100, bottom = 100, clickable = true,
        )
        val ambiguous = dev.droidcue.app.safety.ActionRiskPolicy.classifyTap(
            listOf(ambiguousLeft, ambiguousRight), 500.0, 500.0, 100, 100,
        )
        assertTrue(ambiguous.forceConfirm)
        assertTrue(ambiguous.forceReason?.contains("重叠") == true)
    }

    @Test
    fun approvalElementLabelIsNeverTruncatedAndSignatureBindsRiskPageTarget() = runBlocking {
        val longLabel = "发送" + "很长的按钮标签".repeat(20)
        assertEquals(longLabel, dev.droidcue.app.agent.approvalElementLabel(longLabel, checkable = false))
        val longElement = liveElement(id = 1, label = longLabel, text = longLabel, left = 0, top = 0, right = 100, bottom = 50)
        val snap = liveSnapshot(snapshotId = "A1", elements = listOf(longElement))
        var captured: dev.droidcue.app.agent.ExternalToolApproval? = null
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = LiveActionExecutor { _, ctx, _ ->
                captured = ctx.approval
                LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
        )
        val outcome = bridge.handle(
            RealtimeToolCall("c1", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 1) }),
            LiveToolContext(settings = settingsAllOn, snapshot = snap, sessionId = "live-1"),
        )
        assertTrue(outcome.ok)
        assertEquals(longLabel, captured!!.elementLabel)
        assertTrue(captured!!.targetFingerprint.contains(longLabel))

        val args = buildJsonObject { put("snapshotId", "A1"); put("elementId", 1) }
        val base = dev.droidcue.app.agent.confirmationSignature("tap", "com.app", "点击", args)
        assertNotEquals(
            base,
            dev.droidcue.app.agent.confirmationSignature("tap", "com.app", "点击", args, riskLevel = RiskLevel.DELETE.name),
        )
        assertNotEquals(
            base,
            dev.droidcue.app.agent.confirmationSignature("tap", "com.app", "点击", args, pageIdentity = "com.app|fp2"),
        )
        assertNotEquals(
            base,
            dev.droidcue.app.agent.confirmationSignature("tap", "com.app", "点击", args, targetFingerprint = "other-target"),
        )
    }

    @Test
    fun unlockWindowPolicyOnlyAllowsExpectedKeyguardWhileLocked() {
        val systemUi = LockWindowIdentity("com.android.systemui", 11, 1000, isSystemApp = true, platformSigned = true)
        val keyguard = LockWindowIdentity("com.android.keyguard", 12, 1000, isSystemApp = true, platformSigned = false)
        assertTrue(UnlockWindowPolicy.isExpectedLockScreen(true, "dev.droidcue.app", systemUi))
        assertTrue(UnlockWindowPolicy.isExpectedLockScreen(true, "dev.droidcue.app", keyguard))
        assertFalse(UnlockWindowPolicy.isExpectedLockScreen(false, "dev.droidcue.app", systemUi))
        // Window binding: a different window id/package must be rejected mid-unlock.
        assertFalse(
            UnlockWindowPolicy.isExpectedLockScreen(
                true,
                "dev.droidcue.app",
                systemUi,
                LockWindowBinding("com.android.systemui", 99),
            ),
        )
        assertTrue(
            UnlockWindowPolicy.isExpectedLockScreen(
                true,
                "dev.droidcue.app",
                systemUi,
                LockWindowBinding("com.android.systemui", 11),
            ),
        )
        // Untrusted lookalikes: contains-"keyguard", com.android.settings, non-system app, wrong uid.
        val fakeContains = LockWindowIdentity("com.evil.keyguard", 1, 1000, isSystemApp = true, platformSigned = true)
        val settings = LockWindowIdentity("com.android.settings", 1, 1000, isSystemApp = true, platformSigned = true)
        val nonSystem = LockWindowIdentity("com.android.systemui", 1, 10001, isSystemApp = false, platformSigned = false)
        val nonSystemUid = LockWindowIdentity("com.android.systemui", 1, 10001, isSystemApp = true, platformSigned = false)
        listOf(fakeContains, settings, nonSystem, nonSystemUid).forEach { identity ->
            assertFalse(identity.packageName, UnlockWindowPolicy.isTrustedKeyguardWindow(identity))
            assertFalse(identity.packageName, UnlockWindowPolicy.isExpectedLockScreen(true, "dev.droidcue.app", identity))
        }
        assertFalse(UnlockWindowPolicy.isExpectedLockScreen(true, "dev.droidcue.app", null))
        assertFalse(UnlockWindowPolicy.isExpectedLockScreen(true, "dev.droidcue.app", systemUi.copy(packageName = "dev.droidcue.app")))
    }

    @Test
    fun clipboardRestoreNeverOverwritesUserCopiedContent() {
        assertTrue(ClipboardRestorePolicy.shouldRestore("droidcue", setOf("hi"), "droidcue", "hi"))
        // Label + text attribution is required; label-less text-only attribution is not restored.
        assertFalse(ClipboardRestorePolicy.shouldRestore("", setOf("旧文本"), "TextView", "旧文本"))
        // User copied new text / non-text / cleared clipboard => never overwrite or re-write old content.
        assertFalse(ClipboardRestorePolicy.shouldRestore("droidcue", setOf("hi"), "other", "用户新复制的内容"))
        assertFalse(ClipboardRestorePolicy.shouldRestore("", setOf("旧文本"), "other", "new"))
        assertFalse(ClipboardRestorePolicy.shouldRestore("droidcue", setOf("hi"), null, null, currentPresent = false))
        assertFalse(
            ClipboardRestorePolicy.shouldRestore(
                "droidcue", setOf("hi"), "image/png", null,
                currentPresent = true, currentIsText = false,
            ),
        )
        // Our own write with no previous clip: clear our content instead of restoring old.
        assertEquals(
            ClipboardRestorePolicy.RestoreDecision.CLEAR_OURS,
            ClipboardRestorePolicy.decide(
                wroteAny = true, oldPresent = false, currentPresent = true, currentIsText = true,
                currentLabel = "droidcue-1", currentText = "hi",
                ourLabels = setOf("droidcue-1"), knownContents = setOf("hi"),
            ),
        )
        assertEquals(
            ClipboardRestorePolicy.RestoreDecision.LEAVE,
            ClipboardRestorePolicy.decide(
                wroteAny = true, oldPresent = true, currentPresent = false, currentIsText = false,
                currentLabel = null, currentText = null,
                ourLabels = setOf("droidcue-1"), knownContents = setOf("hi"),
            ),
        )
    }

    @Test
    fun audioWritePolicyHandlesNegativeZeroAndShortWrites() {
        val negative = AudioWritePolicy.evaluate(requested = 960, written = -3, zeroStreak = 0)
        assertTrue(negative is AudioWritePolicy.Step.Fatal && negative.rebuild)
        val zero = AudioWritePolicy.evaluate(960, 0, zeroStreak = 0)
        assertEquals(AudioWritePolicy.Step.RetryZero, zero)
        val zeroLimit = AudioWritePolicy.evaluate(960, 0, zeroStreak = 8, maxZeroStreak = 8)
        assertTrue(zeroLimit is AudioWritePolicy.Step.Fatal && zeroLimit.rebuild)
        val short = AudioWritePolicy.evaluate(960, 300, zeroStreak = 0)
        assertEquals(AudioWritePolicy.Step.Advance(300), short)
        val over = AudioWritePolicy.evaluate(960, 2000, zeroStreak = 0)
        assertEquals(AudioWritePolicy.Step.Advance(960), over)
    }

    @Test
    fun liveSessionRejectsServerEventsBeforeSetupComplete() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"toolCall":{"functionCalls":[{"id":"c1","name":"tap","args":{"elementId":1}}]}}""")
                }
            }),
        )
        server.start()
        try {
            val failed = CountDownLatch(1)
            val states = CopyOnWriteArrayList<RealtimeConnectionState>()
            val toolCalls = CopyOnWriteArrayList<RealtimeToolCall>()
            val errors = CopyOnWriteArrayList<String>()
            val listener = object : RealtimeSession.Listener {
                override fun onStateChanged(state: RealtimeConnectionState) {
                    states += state
                    if (state == RealtimeConnectionState.FAILED) failed.countDown()
                }

                override fun onToolCall(calls: List<RealtimeToolCall>) {
                    toolCalls += calls
                }

                override fun onError(message: String, fatal: Boolean) {
                    errors += message
                }
            }
            val session = GeminiLiveSession(
                client = okClient(),
                config = RealtimeSessionConfig(
                    apiKey = "k",
                    model = "gemini-live-1",
                    systemInstruction = "sys",
                    endpoint = server.url("/ws/test").toString().replaceFirst("http://", "ws://"),
                ),
                listener = listener,
            )
            session.connect()
            assertTrue("pre-handshake event must fail the connection", failed.await(5, TimeUnit.SECONDS))
            assertTrue(toolCalls.isEmpty())
            assertTrue(errors.any { it.contains("握手") })
            session.close()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun bridgeRequiresEchoedSnapshotIdForEverySnapshotDependentAction() = runBlocking {
        val snap = liveSnapshot(snapshotId = "A1")
        var executed = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = LiveActionExecutor { _, _, _ ->
                executed++
                LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
        )
        val ctx = LiveToolContext(settings = settingsAllOn, snapshot = snap, sessionId = "live-1")
        val missing = bridge.handle(
            RealtimeToolCall("c1", "tap", buildJsonObject { put("elementId", 0) }),
            ctx,
        )
        assertEquals(LiveToolOutcome.STATUS_SNAPSHOT_STALE, missing.status)
        assertTrue(missing.message.contains("snapshot_id"))
        assertEquals("A1", missing.screenSnapshot?.snapshotId)
        val stale = bridge.handle(
            RealtimeToolCall("c2", "tap", buildJsonObject { put("snapshotId", "A0"); put("elementId", 0) }),
            ctx,
        )
        assertEquals(LiveToolOutcome.STATUS_SNAPSHOT_STALE, stale.status)
        assertEquals(0, executed)
        val ok = bridge.handle(
            RealtimeToolCall("c3", "press_key", buildJsonObject { put("snapshotId", "A1"); put("key", "back") }),
            ctx,
        )
        assertEquals(LiveToolOutcome.STATUS_OK, ok.status)
        assertEquals(1, executed)
    }

    @Test
    fun openAiLongPressNameDeltaAndRefusalStreamAndAnthropicNoStopReason() = runBlocking {
        val client = okClient()
        val server = MockWebServer()
        server.start()
        try {
            val longPress = ToolSpec(
                name = "long_press",
                description = "长按",
                parameters = Json.parseToJsonElement(
                    """{"type":"object","properties":{"snapshotId":{"type":"string"},"elementId":{"type":"integer"}},"required":["snapshotId","elementId"],"additionalProperties":false}""",
                ).jsonObject,
            )
            // L1: "long_pres" + "s" must concatenate into long_press (no suffix dropping).
            val nameBody = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"long_pres","arguments":""}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"s","arguments":"{\"snapshotId\":\"A1\",\"elementId\":1}"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}
            """.trimIndent()
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(nameBody),
            )
            val openAi = OpenAiCompatibleProvider(client, server.url("/v1").toString(), "gpt-4o-mini", "k", streaming = true)
            val decision = openAi.decide("sys", turn(), listOf(longPress))
            assertEquals(1, decision.toolCalls.size)
            assertEquals("long_press", decision.toolCalls.single().name)

            // OpenAI delta.refusal is aggregated as a terminal refusal.
            val refusalBody = """
                data: {"choices":[{"delta":{"refusal":"不能帮助"}}]}

                data: {"choices":[{"delta":{},"finish_reason":"stop"}]}
            """.trimIndent()
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(refusalBody),
            )
            val refusalError = runCatching { openAi.complete("sys", "你好") }.exceptionOrNull()
            assertTrue(refusalError is ModelStreamException)
            assertTrue(refusalError!!.message!!.contains("拒绝"))

            // OpenAI invalid tool args without finish_reason=length still fail schema validation (no fallback).
            val invalidBody = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"tap","arguments":"{\"elementId\":\"bad\"}"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}
            """.trimIndent()
            val before = server.requestCount
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(invalidBody),
            )
            val invalidError = runCatching { openAi.decide("sys", turn(), listOf(toolSpec())) }.exceptionOrNull()
            assertTrue(invalidError is ModelStreamException)
            assertTrue(invalidError!!.message!!.contains("schema") || invalidError.message!!.contains("snapshotId"))
            assertEquals(before + 1, server.requestCount)

            // Anthropic: message_delta without stop_reason must not end the stream early.
            val anthropicBody = """
                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"A"}}

                event: message_delta
                data: {"type":"message_delta","delta":{}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"B"}}

                event: message_stop
                data: {"type":"message_stop"}
            """.trimIndent()
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicBody),
            )
            val anthropic = AnthropicProvider(client, server.url("/").toString(), "claude-sonnet-4", "k", streaming = true)
            assertEquals("AB", anthropic.complete("sys", "你好"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun geminiRootUrlWithQueryKeepsPathAndNormalizesAlt() = runBlocking {
        val client = okClient()
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(
                    """data: {"candidates":[{"content":{"parts":[{"text":"OK"}]},"finishReason":"STOP"}]}""",
                ),
            )
            val base = server.url("/proxy?tenant=t").toString()
            val streamProvider = GeminiProvider(client, base, "gemini-2.0-flash", "k", streaming = true)
            assertEquals("OK", streamProvider.complete("sys", "你好"))
            assertEquals(
                "/proxy/v1beta/models/gemini-2.0-flash:streamGenerateContent?tenant=t&alt=sse&key=k",
                server.takeRequest().path,
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"candidates":[{"content":{"parts":[{"text":"OK2"}]},"finishReason":"STOP"}]}""",
                ),
            )
            val plainProvider = GeminiProvider(client, base, "gemini-2.0-flash", "k", streaming = false)
            assertEquals("OK2", plainProvider.complete("sys", "你好"))
            assertEquals(
                "/proxy/v1beta/models/gemini-2.0-flash:generateContent?tenant=t&key=k",
                server.takeRequest().path,
            )
        } finally {
            server.shutdown()
        }
    }
}
