package dev.droidcue.app

import dev.droidcue.app.accessibility.ElementBounds
import dev.droidcue.app.accessibility.ElementResolveResult
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.InputActionPolicy
import dev.droidcue.app.accessibility.LiveFrameSafetyState
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.SensitiveScanCache
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.fingerprintOf
import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.agent.ExternalToolApproval
import dev.droidcue.app.agent.VisionRefineResult
import dev.droidcue.app.agent.mapVisionRefinePoint
import dev.droidcue.app.agent.runVisionAssistantCall
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.execution.ActionDispatchBoundary
import dev.droidcue.app.execution.ActionDispatchPolicy
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchDecision
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.ElementActionPolicy
import dev.droidcue.app.execution.ElementGestureExecutor
import dev.droidcue.app.execution.GestureDispatchState
import dev.droidcue.app.provider.GeminiProvider
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelException
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelStreamException
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ToolArgumentValidator
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.realtime.AudioQueueBudget
import dev.droidcue.app.realtime.GeminiLiveProtocol
import dev.droidcue.app.realtime.GeminiLiveServerEvent
import dev.droidcue.app.realtime.LiveBatchTracker
import dev.droidcue.app.realtime.LiveBounds
import dev.droidcue.app.realtime.LiveCallCoordinator
import dev.droidcue.app.realtime.LiveDeliveryTracker
import dev.droidcue.app.realtime.LiveExecutionResult
import dev.droidcue.app.realtime.LiveFrameGuard
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveToolSchema
import dev.droidcue.app.realtime.LiveToolBridge
import dev.droidcue.app.realtime.LiveToolContext
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.LiveWorkerBatchPolicy
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.realtime.RealtimeToolElement
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.FieldScanState
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.LiveSessionAdmission
import dev.droidcue.app.task.LiveSessionReservation
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Round-3 core regression tests (dispatch safety, caches, typed args, Live coordination/limits). */
class ReviewRound3CoreTest {
    private val settingsAllOn = AppSettings(
        confirmSend = true,
        confirmSecurity = true,
        confirmChange = true,
        confirmDelete = true,
        confirmMoney = true,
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
        secureBlocked: Boolean = false,
        secureProbed: Boolean = true,
    ) = LiveScreenSnapshot(
        snapshotId = snapshotId,
        packageName = packageName,
        fingerprint = fingerprint,
        hasSensitiveField = false,
        secureBlocked = secureBlocked,
        summary = "[界面快照] snapshot_id=$snapshotId 前台=$packageName",
        elements = elements,
        width = 1000,
        height = 1000,
        windowPackages = listOf(packageName),
        riskElements = elements,
        secureProbed = secureProbed,
    )

    // ---------------------------------------------------------------------
    // Dispatch guard / tri-state / gesture states
    // ---------------------------------------------------------------------

    @Test
    fun dispatchPolicyDeniesSensitiveUnknownBlankPackageAndChangedContent() {
        val base = DispatchCheckState(
            activePackage = "com.example.app",
            windowPackages = listOf("com.example.app"),
            expectedPackage = "com.example.app",
            sensitiveState = FieldScanState.CLEAN,
            contentVersion = 7L,
            expectedContentVersion = 7L,
            pageFingerprint = "fpA",
            expectedFingerprint = "fpA",
        )
        assertEquals(DispatchDecision.Allow, ActionDispatchPolicy.evaluate(base))
        // Sensitive or unknown current page always denies.
        val sensitive = ActionDispatchPolicy.evaluate(base.copy(sensitiveState = FieldScanState.SENSITIVE))
        assertEquals(DispatchDenyKind.SENSITIVE_SCREEN, (sensitive as DispatchDecision.Deny).kind)
        val unknown = ActionDispatchPolicy.evaluate(base.copy(sensitiveState = FieldScanState.UNKNOWN))
        assertEquals(DispatchDenyKind.UNKNOWN_SCREEN, (unknown as DispatchDecision.Deny).kind)
        // Blank foreground package must no longer pass the expected-package check.
        val blankPkg = ActionDispatchPolicy.evaluate(base.copy(activePackage = "", windowPackages = emptyList()))
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, (blankPkg as DispatchDecision.Deny).kind)
        // Changed content version or page fingerprint denies.
        val changedContent = ActionDispatchPolicy.evaluate(base.copy(contentVersion = 8L))
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, (changedContent as DispatchDecision.Deny).kind)
        val changedPage = ActionDispatchPolicy.evaluate(base.copy(pageFingerprint = "fpB"))
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, (changedPage as DispatchDecision.Deny).kind)
        val missingPage = ActionDispatchPolicy.evaluate(base.copy(pageFingerprint = null))
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, (missingPage as DispatchDecision.Deny).kind)
    }

    @Test
    fun sensitiveScanCacheInvalidatesOnContentChangeAndNeverCachesUnknown() {
        val cache = SensitiveScanCache()
        assertNull(cache.get(1L, 1L))
        cache.put(1L, 1L, FieldScanState.CLEAN)
        assertEquals(FieldScanState.CLEAN, cache.get(1L, 1L))
        // Same window version but changed content version must miss.
        assertNull(cache.get(1L, 2L))
        cache.put(1L, 2L, FieldScanState.SENSITIVE)
        assertEquals(FieldScanState.SENSITIVE, cache.get(1L, 2L))
        assertNull(cache.get(2L, 2L))
        // UNKNOWN is never cached (no stale uncertainty/clean).
        cache.put(2L, 2L, FieldScanState.UNKNOWN)
        assertNull(cache.get(2L, 2L))
        assertNull(cache.get(1L, 2L))
    }

    @Test
    fun camelCaseOtpViewIdsDetectedWhileHotpotStaysSafe() {
        assertTrue(ScreenAccessPolicy.isSensitiveField(false, true, viewId = "com.app:id/etOtpCode"))
        assertTrue(ScreenAccessPolicy.isSensitiveField(false, true, viewId = "com.app:id/inputPassword"))
        assertTrue(ScreenAccessPolicy.isSensitiveField(false, true, viewId = "com.app:id/editVerificationCode"))
        assertTrue(ScreenAccessPolicy.isSensitiveField(false, true, viewId = "com.app:id/otpInput"))
        assertFalse(ScreenAccessPolicy.isSensitiveField(false, true, viewId = "com.app:id/etHotpotCode"))
        assertFalse(ScreenAccessPolicy.isSensitiveField(false, true, viewId = "com.hotpot.app:id/search_input"))
    }

    @Test
    fun elementResolverRequiresHintLabelClickableEnabledAndIdentity() {
        val target = ElementTargetSpec(
            bounds = ElementBounds(0, 0, 10, 10),
            viewId = "com.app:id/btn",
            text = "确定",
            description = "",
            hint = "",
            labelHint = "",
            className = "Button",
            checkable = false,
            checked = false,
            clickable = true,
            longClickable = false,
            scrollable = false,
            editable = false,
            enabled = true,
            packageName = "com.app",
        )
        val candidate = target.copy()
        assertEquals(ElementResolveResult.Unique(0), ElementTargetResolver.resolve(target, listOf(candidate)))
        // Semantic changes on the same bounds/resource id must invalidate the approved target.
        listOf(
            candidate.copy(hint = "新提示"),
            candidate.copy(labelHint = "推断标签"),
            candidate.copy(clickable = false),
            candidate.copy(enabled = false),
            candidate.copy(viewId = "com.app:id/other"),
            candidate.copy(packageName = "com.other"),
        ).forEach { changed ->
            assertEquals(ElementResolveResult.NotFound, ElementTargetResolver.resolve(target, listOf(changed)))
        }
    }

    @Test
    fun inputFlowIdentityKeepsSameTargetAcrossTextEditsAndGatesCutAndClear() {
        // Two identical-looking editable fields; the approved one is the second (y=100..200).
        val approved = ElementTargetSpec(
            bounds = ElementBounds(0, 100, 200, 200),
            viewId = "com.app:id/input",
            text = "旧内容",
            description = "备注",
            hint = "",
            labelHint = "",
            className = "EditText",
            checkable = false,
            checked = false,
            clickable = true,
            longClickable = false,
            scrollable = false,
            editable = true,
            enabled = true,
            packageName = "com.app",
        )
        val other = approved.copy(bounds = ElementBounds(0, 0, 200, 100), text = "其他")
        val identity = InputActionPolicy.inputIdentitySpec(approved)
        assertTrue(identity.text.isEmpty() && identity.description.isEmpty() && identity.labelHint.isEmpty())
        // After typing/clearing, the same bounds/attributes still resolve uniquely even though the
        // live text changed; a focus switch to the other field can never redirect resolution.
        val liveApprovedAfterEdit = identity.copy(text = "新输入内容", description = "", labelHint = "")
        val liveOtherFocused = other.copy(text = "其他", description = "", labelHint = "")
        assertEquals(
            ElementResolveResult.Unique(1),
            ElementTargetResolver.resolve(identity, listOf(liveOtherFocused, liveApprovedAfterEdit)),
        )
        // Semantic/geometry drift of the approved field itself refuses the target.
        assertEquals(
            ElementResolveResult.NotFound,
            ElementTargetResolver.resolve(identity, listOf(liveOtherFocused, liveApprovedAfterEdit.copy(editable = false))),
        )
        assertEquals(
            ElementResolveResult.NotFound,
            ElementTargetResolver.resolve(identity, listOf(liveOtherFocused, liveApprovedAfterEdit.copy(enabled = false))),
        )
        // Ambiguous duplicate identical bounds are refused instead of picking the focused one.
        assertEquals(
            ElementResolveResult.Ambiguous,
            ElementTargetResolver.resolve(identity, listOf(liveApprovedAfterEdit, liveApprovedAfterEdit)),
        )
        // Cut gate: selection failure / guard cancellation / password / non-editable forbid cut.
        assertTrue(InputActionPolicy.canPerformCut(true, true, true, true, false))
        assertFalse(InputActionPolicy.canPerformCut(true, false, true, true, false))
        assertFalse(InputActionPolicy.canPerformCut(false, true, true, true, false))
        assertFalse(InputActionPolicy.canPerformCut(true, true, false, true, false))
        assertFalse(InputActionPolicy.canPerformCut(true, true, true, true, true))
        assertFalse(InputActionPolicy.canPerformCut(true, true, true, false, false))
        // Clear requires the same target's actual readback to be empty (whitespace is content).
        assertTrue(InputActionPolicy.clearSucceeded(""))
        assertFalse(InputActionPolicy.clearSucceeded("   "))
        assertFalse(InputActionPolicy.clearSucceeded("残留"))
        // B3: after focus/IME changes, the same input resolves uniquely by semantic identity even
        // though its bounds moved; two indistinguishable inputs stay Ambiguous (never guessed).
        val movedBounds = identity.copy(bounds = ElementBounds(0, 260, 200, 360))
        assertEquals(
            ElementResolveResult.Unique(0),
            ElementTargetResolver.resolve(identity, listOf(liveApprovedAfterEdit.copy(bounds = ElementBounds(0, 260, 200, 360))), allowBoundsChange = true),
        )
        assertEquals(
            ElementResolveResult.Ambiguous,
            ElementTargetResolver.resolve(
                identity,
                listOf(
                    liveApprovedAfterEdit.copy(bounds = ElementBounds(0, 260, 200, 360)),
                    liveApprovedAfterEdit.copy(bounds = ElementBounds(0, 400, 200, 500)),
                ),
                allowBoundsChange = true,
            ),
        )
    }

    @Test
    fun fingerprintChangesOnSemanticAttributeChanges() {
        fun element(
            hint: String = "",
            labelHint: String = "",
            enabled: Boolean = true,
            clickable: Boolean = true,
        ) = ScreenElement(
            id = 0, text = "确定", description = "", hint = hint, viewId = "com.app:id/btn",
            className = "Button", bounds = null,
            clickable = clickable, longClickable = false, scrollable = false, editable = false,
            checkable = false, checked = false, enabled = enabled, packageName = "com.app",
            labelHint = labelHint,
        )
        val base = listOf(element())
        val fp = fingerprintOf("com.app", base)
        assertFalse(fp == fingerprintOf("com.app", listOf(element(hint = "输入验证码"))))
        assertFalse(fp == fingerprintOf("com.app", listOf(element(labelHint = "推断"))))
        assertFalse(fp == fingerprintOf("com.app", listOf(element(enabled = false))))
        assertFalse(fp == fingerprintOf("com.app", listOf(element(clickable = false))))
    }

    @Test
    fun riskPolicySameBoundsUnlabeledClickableForcesConfirmation() {
        val labeledContainer = RiskTarget(
            id = 1, label = "列表项", left = 0, top = 0, right = 100, bottom = 100, clickable = false,
        )
        // Same bounds as the labeled non-clickable container.
        val unlabeledClickable = RiskTarget(
            id = 2, label = "", left = 0, top = 0, right = 100, bottom = 100, clickable = true,
        )
        val intent = ActionRiskPolicy.classifyTap(
            listOf(labeledContainer, unlabeledClickable), 500.0, 500.0, 100, 100,
        )
        assertTrue(intent.forceConfirm)
        assertTrue(intent.forceReason?.contains("无可读标签") == true || intent.forceReason?.contains("无法可靠") == true)
        // Overlapping (not strictly smaller) unknown clickable also forces confirmation.
        val overlap = unlabeledClickable.copy(id = 3, left = 10, top = 10, right = 120, bottom = 120)
        assertTrue(ActionRiskPolicy.classifyTap(listOf(labeledContainer, overlap), 500.0, 500.0, 100, 100).forceConfirm)
    }

    @Test
    fun gestureStatesAndTriStateRunnerAreProductionEnforced() = runBlocking {
        // Boundary preserves NOT_ACCEPTED vs CANCELLED_AFTER_START vs COMPLETED vs UNKNOWN.
        val allowState = { DispatchCheckState(activePackage = "com.example.app", expectedPackage = "com.example.app") }
        val boundary = ActionDispatchBoundary(state = allowState)

        val notAccepted = boundary.dispatchGesture { GestureDispatchState.NOT_ACCEPTED }
        assertFalse(notAccepted.gestureStarted)
        assertFalse(notAccepted.dispatched)
        assertEquals(GestureDispatchState.NOT_ACCEPTED, notAccepted.gestureState)

        val cancelledAfter = boundary.dispatchGesture { GestureDispatchState.CANCELLED_AFTER_START }
        assertTrue(cancelledAfter.gestureStarted)
        assertFalse(cancelledAfter.dispatched)
        assertEquals(GestureDispatchState.CANCELLED_AFTER_START, cancelledAfter.gestureState)

        val completed = boundary.dispatchGesture { GestureDispatchState.COMPLETED }
        assertTrue(completed.dispatched)
        assertEquals(GestureDispatchState.COMPLETED, completed.gestureState)

        val unknown = boundary.dispatchGesture { GestureDispatchState.UNKNOWN }
        assertTrue(unknown.gestureStarted)
        assertFalse(unknown.dispatched)
        assertEquals(GestureDispatchState.UNKNOWN, unknown.gestureState)

        var gestures = 0
        val unprobedRunner = ElementGestureExecutor(
            nodeAction = { false },
            gestureAction = { gestures++; GestureDispatchState.COMPLETED },
        )
        assertTrue(unprobedRunner.execute(SecureScreenState.UNPROBED, true) is ElementGestureExecutor.Result.Failed)
        assertTrue(unprobedRunner.execute(SecureScreenState.SECURE_BLOCKED, true) is ElementGestureExecutor.Result.Failed)
        assertEquals(0, gestures)
        assertTrue(ElementActionPolicy.allowGestureFallback(SecureScreenState.ALLOWED, false, true))
    }

    // ---------------------------------------------------------------------
    // Live coordinator / worker / batch / delivery
    // ---------------------------------------------------------------------

    @Test
    fun liveCoordinatorSeparatesActiveFromHistoryAndRejectsOversizedBatches() {
        val coordinator = LiveCallCoordinator()
        coordinator.startSession()
        val session = coordinator.currentSessionGeneration()
        val connection = coordinator.currentConnectionGeneration()

        // Oversized single batch is rejected.
        val huge = (0 until LiveCallCoordinator.MAX_BATCH_CALLS + 1).map {
            RealtimeToolCall("huge-$it", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", it) })
        }
        assertNull(coordinator.tryEnqueue(huge, session, connection) as? LiveCallCoordinator.EnqueueResult.Accepted)

        // Fill active calls to the budget; active ids are never evicted.
        val total = LiveCallCoordinator.MAX_ACTIVE_CALLS
        var next = 0
        while (next < total) {
            val chunk = (next until minOf(next + LiveCallCoordinator.MAX_BATCH_CALLS, total)).map {
                RealtimeToolCall("c-$it", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", it) })
            }
            assertTrue(coordinator.tryEnqueue(chunk, session, connection) is LiveCallCoordinator.EnqueueResult.Accepted)
            next += chunk.size
        }
        assertEquals(total, coordinator.activeCallCount())
        val overflow = listOf(RealtimeToolCall("overflow", "tap", buildJsonObject { }))
        val rejected = coordinator.tryEnqueue(overflow, session, connection)
        assertTrue(rejected is LiveCallCoordinator.EnqueueResult.Rejected)
        assertEquals("active_budget_exhausted", (rejected as LiveCallCoordinator.EnqueueResult.Rejected).reason)

        // Cancel active ids, then flood orphan cancellations: active cancellation records must survive.
        val activeId = "c-0"
        val cancelled = coordinator.cancel(listOf(activeId), session, connection)
        assertTrue(activeId in cancelled)
        repeat(LiveCallCoordinator.MAX_TRACKED_IDS + 200) {
            coordinator.cancel(listOf("orphan-$it"), session, connection)
        }
        assertTrue("active cancelled id evicted", coordinator.isCallCancelled(activeId))
        // Duplicate active id is rejected (dedup still covers active).
        assertNull(coordinator.enqueue(listOf(RealtimeToolCall(activeId, "tap", buildJsonObject { })), session, connection))

        // Completing calls moves them to bounded history and frees active budget.
        coordinator.completeBatch((0 until total).map { "c-$it" })
        assertEquals(0, coordinator.activeCallCount())
        assertTrue(coordinator.tryEnqueue(listOf(RealtimeToolCall("new-after-complete", "tap", buildJsonObject { })), session, connection) is LiveCallCoordinator.EnqueueResult.Accepted)
        // Completed ids are deduped while inside the bounded completed history.
        assertNull(coordinator.enqueue(listOf(RealtimeToolCall("c-0", "tap", buildJsonObject { })), session, connection))
        coordinator.completeCall("new-after-complete")
        repeat(LiveCallCoordinator.MAX_TRACKED_IDS + 50) { coordinator.completeCall("fill-$it") }
        // History is bounded (allowed to evict completed ids), but active ids are never evicted.
        assertEquals(0, coordinator.activeCallCount())
    }

    @Test
    fun liveWorkerDropsOldSessionBatchWithoutStoppingActiveWorker() = runBlocking {
        val channel = Channel<LiveCallCoordinator.QueuedBatch>(Channel.UNLIMITED)
        val processed = CopyOnWriteArrayList<String>()
        val worker = launch {
            for (batch in channel) {
                val action = LiveWorkerBatchPolicy.decide(
                    batchSessionGeneration = batch.sessionGeneration,
                    workerSessionGeneration = 2L,
                    coordinatorSessionGeneration = 2L,
                    connectionCurrent = true,
                )
                if (action == LiveWorkerBatchPolicy.Action.DROP) continue
                processed += batch.calls.map { it.id }
            }
        }
        channel.send(
            LiveCallCoordinator.QueuedBatch(1L, 1L, "live-1", listOf(RealtimeToolCall("old", "tap", buildJsonObject { })), null),
        )
        channel.send(
            LiveCallCoordinator.QueuedBatch(2L, 2L, "live-2", listOf(RealtimeToolCall("new", "tap", buildJsonObject { })), null),
        )
        withTimeout(2_000) {
            while (processed.isEmpty()) kotlinx.coroutines.yield()
        }
        assertEquals(listOf("new"), processed.toList())
        assertTrue(worker.isActive)
        worker.cancel()
    }

    @Test
    fun liveBatchTrackerKeepsNewestFreshSnapshotAndIgnoresEchoedContext() {
        val snapshotA = liveSnapshot(snapshotId = "A1", fingerprint = "fpA")
        val snapshotB = liveSnapshot(snapshotId = "B1", fingerprint = "fpB")
        val baseCtx = LiveToolContext(settings = settingsAllOn, snapshot = snapshotA, sessionId = "live-1")
        val tracker = LiveBatchTracker(selfPackage = "com.x177plus.droidcue")

        // First action returns a real fresh observation B.
        val freshOutcome = LiveToolOutcome(
            callId = "c1", name = "tap", ok = true, status = LiveToolOutcome.STATUS_OK, message = "已点击",
            screenSummary = snapshotB.summary, screenSnapshot = snapshotB, freshObservation = true,
        )
        val freshObs = tracker.observe(freshOutcome)
        assertEquals("B1", freshObs.freshSnapshot?.snapshotId)
        assertEquals("B1", tracker.latestFreshSnapshot()?.snapshotId)

        // finish/error echoes the OLD batch context A: must not overwrite B or count as fresh.
        val finishOutcome = LiveToolOutcome(
            callId = "c2", name = "finish", ok = true, status = LiveToolOutcome.STATUS_OK, message = "完成",
            screenSummary = snapshotA.summary, screenSnapshot = snapshotA, freshObservation = false,
        )
        val finishObs = tracker.observe(finishOutcome)
        assertNull(finishObs.freshSnapshot)
        assertEquals("B1", tracker.latestFreshSnapshot()?.snapshotId)
        // The finish call in the same batch sees the newest fresh observation.
        assertEquals("B1", tracker.contextFor(baseCtx, "finish").snapshot?.snapshotId)
        // Other calls keep their batch snapshot for snapshot-id validation.
        assertEquals("A1", tracker.contextFor(baseCtx, "tap").snapshot?.snapshotId)
    }

    @Test
    fun liveDeliveryTrackerMarksDisconnectUncertainUntilReset() {
        val tracker = LiveDeliveryTracker()
        tracker.registerDispatched("call-1")
        assertEquals(1, tracker.pendingCount())
        tracker.markDelivered(listOf("call-1"))
        assertEquals(0, tracker.pendingCount())
        assertFalse(tracker.uncertain)
        assertFalse(tracker.onConnectionLost())

        tracker.registerDispatched("call-2")
        assertTrue("dispatch pending at disconnect must become uncertain", tracker.onConnectionLost())
        assertTrue(tracker.uncertain)
        assertEquals(0, tracker.pendingCount())
        // Uncertainty persists across later calls until the session is reset.
        assertTrue(tracker.onConnectionLost())
        tracker.reset()
        assertFalse(tracker.uncertain)
    }

    // ---------------------------------------------------------------------
    // Typed args / protocol / secure state / vision / budgets
    // ---------------------------------------------------------------------

    @Test
    fun typedArgumentNormalizationFeedsLiveBridgeAndRejectsBadSnapshotId() = runBlocking {
        val element = liveElement(id = 3, label = "发送", text = "发送", left = 0, top = 0, right = 100, bottom = 100)
        val snap = liveSnapshot(snapshotId = "A1", elements = listOf(element))
        val executions = AtomicInteger(0)
        var seenArgs: JsonObject? = null
        var seenApproval: ExternalToolApproval? = null
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = dev.droidcue.app.realtime.LiveActionExecutor { call, ctx, _ ->
                executions.incrementAndGet()
                seenArgs = call.arguments
                seenApproval = ctx.approval
                LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
        )
        val args = buildJsonObject {
            put("snapshotId", "A1")
            put("elementId", JsonPrimitive(3.0))
        }
        val outcome = bridge.handle(
            RealtimeToolCall("c1", "tap", args),
            LiveToolContext(settings = settingsAllOn, snapshot = snap, sessionId = "live-1"),
        )
        assertTrue(outcome.ok)
        assertEquals(1, executions.get())
        val normalizedId = seenArgs!!["elementId"] as JsonPrimitive
        assertFalse(normalizedId.isString)
        assertEquals("3", normalizedId.content)
        assertEquals("3", seenApproval!!.arguments["elementId"]?.let { (it as JsonPrimitive).content })
        assertEquals(3, seenApproval!!.elementId)

        // snapshotId must be a non-empty string (never skipped by type validation).
        val numericSnapshot = buildJsonObject { put("snapshotId", JsonPrimitive(123)); put("elementId", 3) }
        assertTrue(
            ToolArgumentValidator.validateAndNormalize(
                "tap", listOf(AgentTools.specs.first { it.name == "tap" }), numericSnapshot,
            ) is ToolArgumentValidator.Result.Invalid,
        )
        val blankSnapshot = buildJsonObject { put("snapshotId", "  "); put("elementId", 3) }
        assertNotNull(LiveToolSchema.validate("tap", blankSnapshot))
        // tap semantics require elementId OR complete x/y pair.
        assertNotNull(LiveToolSchema.validate("tap", buildJsonObject { put("snapshotId", "A1") }))
        assertNotNull(LiveToolSchema.validate("tap", buildJsonObject { put("snapshotId", "A1"); put("x", 100) }))
        assertNull(LiveToolSchema.validate("tap", buildJsonObject { put("snapshotId", "A1"); put("x", 100); put("y", 200) }))
        // A bridge call with a non-string snapshotId is rejected before execution.
        val badOutcome = bridge.handle(
            RealtimeToolCall("c2", "tap", buildJsonObject { put("snapshotId", JsonPrimitive(12)); put("elementId", 3) }),
            LiveToolContext(settings = settingsAllOn, snapshot = snap, sessionId = "live-1"),
        )
        assertFalse(badOutcome.ok)
        assertEquals(1, executions.get())
    }

    @Test
    fun geminiProtocolRejectsConflictingEventsAndOversizedPayloads() {
        assertTrue(
            GeminiLiveProtocol.parseServerMessage("""{"setupComplete":{},"serverContent":{}}""") is GeminiLiveServerEvent.Malformed,
        )
        assertTrue(
            GeminiLiveProtocol.parseServerMessage("""{"setupComplete":{},"error":{"message":"x"}}""") is GeminiLiveServerEvent.Malformed,
        )
        assertTrue(
            GeminiLiveProtocol.parseServerMessage("""{"setupComplete":{}}""") is GeminiLiveServerEvent.SetupComplete,
        )
        // Too many calls in one batch.
        val manyCalls = (0 until GeminiLiveProtocol.MAX_TOOL_CALLS_PER_BATCH + 1).joinToString(",") {
            """{"id":"c$it","name":"tap","args":{"snapshotId":"A1","elementId":$it}}"""
        }
        assertTrue(
            GeminiLiveProtocol.parseServerMessage("""{"toolCall":{"functionCalls":[$manyCalls]}}""") is GeminiLiveServerEvent.Malformed,
        )
        // Oversized single tool arguments are dropped/rejected.
        val hugeArgs = "A".repeat(GeminiLiveProtocol.MAX_TOOL_ARGS_CHARS + 100)
        assertTrue(
            GeminiLiveProtocol.parseServerMessage(
                """{"toolCall":{"functionCalls":[{"id":"c1","name":"type","args":{"snapshotId":"A1","elementId":1,"text":"$hugeArgs"}}]}}""",
            ) is GeminiLiveServerEvent.Malformed,
        )
        // Too many cancellation ids.
        val manyIds = (0 until GeminiLiveProtocol.MAX_CANCEL_IDS + 1).joinToString(",") { "\"c$it\"" }
        assertTrue(
            GeminiLiveProtocol.parseServerMessage("""{"toolCallCancellation":{"ids":[$manyIds]}}""") is GeminiLiveServerEvent.Malformed,
        )
        // Oversized audio chunk is dropped before Base64 decode/allocation.
        val bigAudio = "A".repeat(120_000)
        val content = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$bigAudio"}}]}}}""",
        )
        assertTrue(content is GeminiLiveServerEvent.ServerContent)
        assertTrue((content as GeminiLiveServerEvent.ServerContent).audioPcm.isEmpty())
    }

    @Test
    fun liveFrameGuardChecksContentVersionAndUnprobedSnapshotState() {
        val base = LiveFrameSafetyState(
            deviceLocked = false,
            activePackage = "com.example.app",
            windowPackages = listOf("com.example.app"),
            windowChangeVersion = 3L,
            sensitiveFieldDetected = false,
            sensitiveScanIncomplete = false,
            contentVersion = 9L,
        )
        assertNull(LiveFrameGuard.blockReason("com.example.app", 3L, base, expectedContentVersion = 9L))
        assertEquals(
            LiveFrameGuard.REASON_SCREEN_CHANGED,
            LiveFrameGuard.blockReason("com.example.app", 3L, base, expectedContentVersion = 8L),
        )
        val ui = UiSnapshot(
            id = "A1", packageName = "com.example.app", windowPackages = listOf("com.example.app"),
            width = 100, height = 100, rotation = 0, timestamp = 0L, elements = emptyList(),
            pageText = "", fingerprint = "fp", busy = false, hasSensitiveField = false,
            secureBlocked = false, secureProbed = false,
        )
        assertEquals(SecureScreenState.UNPROBED, ui.secureState)
        assertEquals(SecureScreenState.ALLOWED, ui.copy(secureProbed = true).secureState)
        assertEquals(SecureScreenState.SECURE_BLOCKED, ui.copy(secureBlocked = true, secureProbed = true).secureState)
        assertEquals(SecureScreenState.UNPROBED, liveSnapshot(secureBlocked = false, secureProbed = false).secureState)
        // Unprobed page snapshot from Live blocks coordinate actions too.
        val snap = liveSnapshot(secureProbed = false)
        assertNotNull(snap.secureState)
        assertEquals(SecureScreenState.UNPROBED, snap.secureState)
    }

    private class HangingProvider : ModelProvider {
        override val displayName: String = "hanging"
        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision = awaitCancellation()
        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = awaitCancellation()
    }

    private class BrokenProvider : ModelProvider {
        override val displayName: String = "broken"
        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision = throw ModelException("返回内容不是有效 JSON")
        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = throw ModelException("返回内容不是有效 JSON")
    }

    @Test
    fun visionRefineClassifierDistinguishesMissTimeoutIllegalAndStreamFailure() = runBlocking {
        assertEquals(VisionRefineResult.Timeout, mapVisionRefinePoint(null, 0, 0, 100, 100, 1000, 1000))
        val finish = ModelDecision(null, listOf(dev.droidcue.app.provider.ModelToolCall("f", "finish", buildJsonObject { put("summary", "没找到") })))
        val notFound = mapVisionRefinePoint(finish, 0, 0, 100, 100, 1000, 1000)
        assertTrue(notFound is VisionRefineResult.NotFound)
        assertEquals("没找到", (notFound as VisionRefineResult.NotFound).reason)
        val valid = ModelDecision(null, listOf(dev.droidcue.app.provider.ModelToolCall("t", "tap", buildJsonObject { put("x", 500); put("y", 500) })))
        val point = mapVisionRefinePoint(valid, 200, 300, 400, 400, 1000, 1000)
        assertTrue(point is VisionRefineResult.Success)
        assertEquals(400.0, (point as VisionRefineResult.Success).x, 0.001)
        assertEquals(500.0, point.y, 0.001)
        val invalid = ModelDecision(null, listOf(dev.droidcue.app.provider.ModelToolCall("t", "tap", buildJsonObject { put("x", "bad"); put("y", 500) })))
        val invalidErr = runCatching { mapVisionRefinePoint(invalid, 0, 0, 100, 100, 1000, 1000) }.exceptionOrNull()
        assertTrue(invalidErr is ModelStreamException)
        // Out-of-range coordinates and missing/unknown tool structure abort instead of clamping.
        val outOfRange = ModelDecision(null, listOf(dev.droidcue.app.provider.ModelToolCall("t", "tap", buildJsonObject { put("x", 1200); put("y", 500) })))
        assertTrue(runCatching { mapVisionRefinePoint(outOfRange, 0, 0, 100, 100, 1000, 1000) }.exceptionOrNull() is ModelStreamException)
        val unknownTool = ModelDecision(null, listOf(dev.droidcue.app.provider.ModelToolCall("t", "long_press", buildJsonObject { put("x", 100); put("y", 200) })))
        assertTrue(runCatching { mapVisionRefinePoint(unknownTool, 0, 0, 100, 100, 1000, 1000) }.exceptionOrNull() is ModelStreamException)

        // Clean timeout with no partial content -> null (coarse may stay); provider/model errors
        // and stream failures -> ModelStreamException (never degrade to old coordinates).
        assertNull(
            runVisionAssistantCall(HangingProvider(), 60L, "视觉精修") {
                HangingProvider().decide("s", ModelTurn("i", "p", null, null, 0, 0, 1, 1), emptyList())
            },
        )
        val brokenErr = runCatching {
            runVisionAssistantCall(BrokenProvider(), 1_000L, "视觉精修") {
                BrokenProvider().decide("s", ModelTurn("i", "p", null, null, 0, 0, 1, 1), emptyList())
            }
        }.exceptionOrNull()
        assertTrue(brokenErr is ModelStreamException)

        // Real provider complete-JSON non-object args through the production refine helper.
        val server = MockWebServer()
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()
            val refineTool = ToolSpec(
                name = "tap", description = "点击",
                parameters = Json.parseToJsonElement(
                    """{"type":"object","properties":{"x":{"type":"number"},"y":{"type":"number"},"elementId":{"type":"integer"}},"additionalProperties":false}""",
                ).jsonObject,
            )
            val turn = ModelTurn("点击", "界面", null, null, 0, 0, 1, 1)
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"tap","args":"not-an-object"}}]},"finishReason":"STOP"}]}""",
                ),
            )
            val gemini = GeminiProvider(client, server.url("/").toString(), "gemini-2.0-flash", "k", streaming = false)
            val err = runCatching {
                runVisionAssistantCall(gemini, 3_000L, "视觉精修") {
                    gemini.decide("sys", turn, listOf(refineTool))
                }
            }.exceptionOrNull()
            assertTrue("illegal refine response must terminate: $err", err is ModelStreamException)
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun audioQueueBudgetBoundsChunkAndCumulativeBytes() {
        val budget = AudioQueueBudget(maxChunkBytes = 1_000, maxPendingBytes = 2_500, maxPendingChunks = 3)
        assertFalse(budget.tryReserve(1_001))
        assertFalse(budget.tryReserve(0))
        assertTrue(budget.tryReserve(1_000))
        assertTrue(budget.tryReserve(1_000))
        // Cumulative bytes budget rejects the third 1,000-byte chunk even though chunk count allows 3.
        assertFalse(budget.tryReserve(1_000))
        budget.release(1_000)
        assertTrue(budget.tryReserve(1_000))
        assertTrue(budget.tryReserve(500))
        // Chunk count budget rejects a fourth chunk.
        assertFalse(budget.tryReserve(1))
        budget.release(1_000)
        assertEquals(1_500L, budget.pendingBytes())
    }

    @Test
    fun liveSessionReservationRequiresMatchingLeaseGenerationAndIncludesDictation() {
        val reservation = LiveSessionReservation()
        val first = reservation.tryAcquire(LiveSessionReservation.Kind.REALTIME) as LiveSessionReservation.AcquireResult.Acquired
        assertTrue(reservation.tryAcquire(LiveSessionReservation.Kind.PHONE_LIVE) is LiveSessionReservation.AcquireResult.Conflict)
        // Stale cleanup from an old generation must not release the current reservation.
        assertFalse(reservation.release(first.lease.copy(generation = first.lease.generation - 1)))
        assertTrue(reservation.isHeldBy(LiveSessionReservation.Kind.REALTIME))
        assertTrue(reservation.release(first.lease))
        assertFalse(reservation.isHeld())

        val dictation = reservation.tryAcquire(LiveSessionReservation.Kind.DICTATION) as LiveSessionReservation.AcquireResult.Acquired
        assertTrue(reservation.tryAcquire(LiveSessionReservation.Kind.WEB_LIVE) is LiveSessionReservation.AcquireResult.Conflict)
        // Old realtime kind release cannot clear the newer dictation reservation.
        assertFalse(reservation.release(LiveSessionReservation.Kind.REALTIME))
        assertTrue(reservation.isHeldBy(LiveSessionReservation.Kind.DICTATION))
        assertTrue(reservation.release(dictation.lease))
        assertFalse(reservation.isHeld())

        val admission = LiveSessionAdmission(reservation)
        val acquired = admission.tryAcquire(LiveSessionReservation.Kind.WEB_LIVE) { null }
        assertTrue(acquired is LiveSessionAdmission.Result.Acquired)
        val rejected = admission.tryAcquire(LiveSessionReservation.Kind.REALTIME) { null }
        assertTrue(rejected is LiveSessionAdmission.Result.Rejected)
        admission.release((acquired as LiveSessionAdmission.Result.Acquired).lease)
        assertFalse(reservation.isHeld())
    }
}
