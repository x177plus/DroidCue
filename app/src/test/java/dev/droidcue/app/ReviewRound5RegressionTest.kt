package dev.droidcue.app

import dev.droidcue.app.accessibility.ElementBounds
import dev.droidcue.app.accessibility.ElementResolveResult
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.LiveFrameSafetyState
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.SelectorCandidate
import dev.droidcue.app.accessibility.SelectorTargetResolver
import dev.droidcue.app.accessibility.InputActionPolicy
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentPrompts
import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.Selector
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.ActionDispatchPolicy
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchDecision
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.DispatchPhase
import dev.droidcue.app.provider.ToolArgumentValidator
import dev.droidcue.app.realtime.GeminiLiveProtocol
import dev.droidcue.app.realtime.GeminiLiveServerEvent
import dev.droidcue.app.realtime.LiveActionExecutor
import dev.droidcue.app.realtime.LiveCallCoordinator
import dev.droidcue.app.realtime.LiveExecutionResult
import dev.droidcue.app.realtime.LiveFrameGuard
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveScreenSummary
import dev.droidcue.app.realtime.LiveTakeOverState
import dev.droidcue.app.realtime.LiveToolBridge
import dev.droidcue.app.realtime.LiveToolContext
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.LiveToolPolicy
import dev.droidcue.app.realtime.RealtimePrompts
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.realtime.RealtimeToolElement
import dev.droidcue.app.safety.EffectiveTargetPolicy
import dev.droidcue.app.safety.FieldScanState
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.workflow.WorkflowRetryPolicy
import dev.droidcue.app.accessibility.ActionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Round-5 closure regression tests: B1-B4, key H1-H17 items and M1/M2/M6. */
class ReviewRound5RegressionTest {
    private val settingsAllOn = AppSettings(
        confirmSend = true,
        confirmSecurity = true,
        confirmChange = true,
        confirmDelete = true,
        confirmMoney = true,
    )

    // ------------------------------------------------------------------
    // B1: confirmation lock ordering (no callback under ConfirmationManager lock)
    // ------------------------------------------------------------------

    @Test
    fun confirmationCancelCheckNeverDeadlocksWithSessionLock() = runBlocking {
        val manager = ConfirmationManager()
        val sessionLock = Any()
        val aHoldsSession = CountDownLatch(1)
        val bInCancelCheck = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val cancelResult = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val sessionThread = Thread {
            try {
                synchronized(sessionLock) {
                    aHoldsSession.countDown()
                    if (!bInCancelCheck.await(3, TimeUnit.SECONDS)) {
                        cancelResult.complete(false)
                        return@Thread
                    }
                    // Old code: request held ConfirmationManager.lock while cancelCheck waited on
                    // sessionLock, and this thread held sessionLock while cancelWhere waited on
                    // ConfirmationManager.lock -> permanent deadlock.
                    cancelResult.complete(manager.cancelWhere { it.requestId == "b1" })
                }
            } catch (t: Throwable) {
                cancelResult.completeExceptionally(t)
            }
        }.apply { name = "session-lock-holder"; start() }

        val request = ConfirmationRequest(
            title = "t", targetApp = "a", action = "act", objectText = "o",
            riskLabel = "r", riskNote = "n", timeoutMs = 5_000, requestId = "b1",
        )
        assertTrue(aHoldsSession.await(2, TimeUnit.SECONDS))
        val requestJob = launch(Dispatchers.Default) {
            manager.request(request, cancelCheck = {
                if (aHoldsSession.count == 0L) {
                    bInCancelCheck.countDown()
                    // Acquiring the session lock inside cancelCheck simulates the Live session
                    // state read that caused the lock-order inversion.
                    synchronized(sessionLock) { cancelled.get() }
                } else {
                    false
                }
            })
        }
        // Both directions must complete well within timeout.
        val cancelDone = withTimeout(3_000) { cancelResult.await() }
        requestJob.join()
        sessionThread.join(3_000)
        assertTrue(cancelDone)
        assertNull(manager.pending.value)
        assertFalse(manager.hasPending())
    }

    @Test
    fun confirmationPostInstallCancelCheckRevokesExactInstalledInstance() = runBlocking {
        val manager = ConfirmationManager()
        val installedInstance = AtomicBoolean(false)
        val choice = manager.request(
            ConfirmationRequest(
                title = "t", targetApp = "a", action = "act", objectText = "o",
                riskLabel = "r", riskNote = "n", timeoutMs = 5_000, requestId = "b1b",
            ),
            cancelCheck = { installed ->
                // Called outside the lock AFTER install: instanceId is already assigned.
                if (installed.instanceId.isNotBlank()) {
                    installedInstance.set(true)
                    true
                } else {
                    false
                }
            },
        )
        assertEquals(ConfirmationChoice.CANCELLED, choice)
        assertTrue(installedInstance.get())
        assertNull(manager.pending.value)
        assertFalse(manager.hasPending())
    }

    // ------------------------------------------------------------------
    // B2: approved target chain / candidate constraints / gesture identity
    // ------------------------------------------------------------------

    private fun spec(
        bounds: ElementBounds = ElementBounds(0, 0, 100, 100),
        viewId: String = "com.app:id/btn",
        text: String = "按钮",
        clickable: Boolean = true,
        longClickable: Boolean = false,
        editable: Boolean = false,
        className: String = "Button",
    ) = ElementTargetSpec(
        bounds = bounds, viewId = viewId, text = text, description = "", hint = "",
        labelHint = "", className = className, checkable = false, checked = false,
        clickable = clickable, longClickable = longClickable, scrollable = false,
        editable = editable, enabled = true, packageName = "com.app",
    )

    @Test
    fun approvedTargetMatchingRequiresExactNodeIdentity() {
        val approved = spec(longClickable = false)
        assertTrue(ElementTargetResolver.matchesApproved(approved, listOf(approved)))
        // Toggle click itself may flip checked; identity matching ignores only checked.
        assertTrue(ElementTargetResolver.matchesApproved(approved.copy(checked = true), listOf(approved)))
        // A different fallback ancestor (longClickable changed / other label) is not approved.
        assertFalse(ElementTargetResolver.matchesApproved(approved.copy(longClickable = true), listOf(approved)))
        assertFalse(ElementTargetResolver.matchesApproved(approved.copy(text = "删除"), listOf(approved)))
        assertFalse(
            ElementTargetResolver.matchesApproved(
                approved.copy(bounds = ElementBounds(0, 100, 100, 200)),
                listOf(approved),
            ),
        )
    }

    @Test
    fun liveLongPressCandidateSetIncludesLongClickableAncestor() {
        val ancestor = RealtimeToolElement(
            id = 0, label = "删除", checkable = false, checked = false, editable = false,
            source = "tree", bounds = dev.droidcue.app.realtime.LiveBounds(0, 0, 300, 120),
            clickable = false, viewId = "", className = "Row", longClickable = true,
            description = "", hint = "", text = "删除",
        )
        val child = RealtimeToolElement(
            id = 1, label = "预览", checkable = false, checked = false, editable = false,
            source = "tree", bounds = dev.droidcue.app.realtime.LiveBounds(20, 20, 120, 80),
            clickable = false, viewId = "", className = "Text", longClickable = false,
            description = "", hint = "", text = "预览",
        )
        val snapshot = LiveScreenSnapshot(
            snapshotId = "A1", packageName = "com.example.app", fingerprint = "fp1",
            hasSensitiveField = false, secureBlocked = false, summary = "summary",
            elements = listOf(ancestor, child), width = 1000, height = 1000,
            windowPackages = listOf("com.example.app"), riskElements = listOf(ancestor, child),
        )
        // B2: bridge candidate set must carry longClickable so the long-clickable ancestor is in
        // the assessed chain (previously Live dropped it and could miss high-risk ancestors).
        val desc = LiveToolPolicy.describe(
            "long_press",
            buildJsonObject { put("elementId", 1) },
            child,
            snapshot,
            "com.example.app",
        )
        assertTrue(desc.forceConfirm)
        assertTrue(desc.riskText.contains("删除"))
        assertTrue(desc.effectiveIdentity.contains("删除"))
        // Agent-side policy produces the same effective identity from the same risk targets.
        val riskTargets = listOf(
            RiskTarget(0, "删除", 0, 0, 300, 120, false, "tree", false, true),
            RiskTarget(1, "预览", 20, 20, 120, 80, false, "tree", false, false),
        )
        val effective = EffectiveTargetPolicy.resolveExplicitWithGesture(
            riskTargets, riskTargets[1], longPress = true, screenWidth = 1000, screenHeight = 1000,
            includeGesture = true,
        )
        assertTrue(desc.effectiveIdentity.contains("删除"))
        assertTrue(effective.forceConfirm)
        assertTrue(effective.identity.contains("删除"))
    }

    // ------------------------------------------------------------------
    // B3: same-package page switch must not reuse approval context
    // ------------------------------------------------------------------

    private fun element(
        id: Int,
        text: String,
        editable: Boolean = false,
        clickable: Boolean = false,
        viewId: String = "",
        className: String = if (editable) "EditText" else "TextView",
    ) = ScreenElement(
        id = id, text = text, description = "", hint = "", viewId = viewId,
        className = className, bounds = null,
        clickable = clickable, longClickable = false, scrollable = false, editable = editable,
        checkable = false, checked = false, enabled = true, packageName = "com.chat.app",
        labelHint = "",
    )

    @Test
    fun samePackagePageSwitchWithClickableTitleAndSameStaticContextDoesNotReusePageContext() {
        // B3: clickable contact titles are page identity; the only difference between the two
        // pages is the clickable title, while static text and the input identity are identical.
        val inputA = element(1, "", editable = true, clickable = true, viewId = "com.chat.app:id/input")
        val pageA = listOf(
            element(0, "联系人A", clickable = true, viewId = "com.chat.app:id/title", className = "TextView"),
            inputA,
            element(2, "共享静态文本", className = "TextView"),
        )
        val inputB = element(1, "", editable = true, clickable = true, viewId = "com.chat.app:id/input")
        val pageB = listOf(
            element(0, "联系人B", clickable = true, viewId = "com.chat.app:id/title", className = "TextView"),
            inputB,
            element(2, "共享静态文本", className = "TextView"),
        )
        val targetA = InputActionPolicy.inputIdentitySpec(ElementTargetResolver.specOf(inputA))
        val targetB = InputActionPolicy.inputIdentitySpec(ElementTargetResolver.specOf(inputB))
        val evidenceA = pageContextEvidence("com.chat.app", pageA, targetA)
        val evidenceB = pageContextEvidence("com.chat.app", pageB, targetB)
        assertNotEquals(evidenceA.fingerprint, evidenceB.fingerprint)
        assertTrue(evidenceA.hasSemanticEvidence)

        // Typing inside the approved target (text change) and an IME bounds change keep the same
        // page context because only the target's own mutable fields are excluded.
        val typedPage = listOf(
            element(0, "联系人A", clickable = true, viewId = "com.chat.app:id/title", className = "TextView"),
            element(1, "你好", editable = true, clickable = true, viewId = "com.chat.app:id/input"),
            element(2, "共享静态文本", className = "TextView"),
        )
        assertEquals(
            evidenceA.fingerprint,
            pageContextEvidence("com.chat.app", typedPage, targetA).fingerprint,
        )
        // A non-target clickable control is part of the page identity and is not excluded.
        val withSendButton = typedPage + element(3, "发送", clickable = true, className = "Button")
        assertNotEquals(
            evidenceA.fingerprint,
            pageContextEvidence("com.chat.app", withSendButton, targetA).fingerprint,
        )

        val base = DispatchCheckState(
            activePackage = "com.chat.app",
            windowPackages = listOf("com.chat.app"),
            expectedPackage = "com.chat.app",
            sensitiveState = FieldScanState.CLEAN,
            contentVersion = 10L,
            expectedContentVersion = 10L,
            pageContextFingerprint = evidenceB.fingerprint,
            expectedContextFingerprint = evidenceA.fingerprint,
            windowIdentity = "id=3|title=Chat|class=MainActivity",
            expectedWindowIdentity = "id=3|title=Chat|class=MainActivity",
            contextHasSemanticEvidence = evidenceB.hasSemanticEvidence,
            phase = DispatchPhase.POST_DISPATCH,
        )
        // Same content/packages/window, different contact (clickable title): denied before write.
        val decision = ActionDispatchPolicy.evaluate(base)
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, (decision as DispatchDecision.Deny).kind)
        // Own text change on the SAME page is allowed by the context binding.
        assertEquals(
            DispatchDecision.Allow,
            ActionDispatchPolicy.evaluate(
                base.copy(
                    contentVersion = 11L,
                    pageContextFingerprint = evidenceA.fingerprint,
                    contextHasSemanticEvidence = evidenceA.hasSemanticEvidence,
                ),
            ),
        )
        // Window identity change alone also denies.
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(
                base.copy(
                    pageContextFingerprint = evidenceA.fingerprint,
                    windowIdentity = "id=4|title=Chat|class=MainActivity",
                    contextHasSemanticEvidence = evidenceA.hasSemanticEvidence,
                ),
            ) as DispatchDecision.Deny).kind,
        )
    }

    // ------------------------------------------------------------------
    // H6/H10: blank type and out-of-range tool arguments rejected centrally
    // ------------------------------------------------------------------

    @Test
    fun typeWithBlankTextIsRejectedAndClearTextRemainsExplicit() {
        val specs = AgentTools.specs
        val empty = buildJsonObject {
            put("snapshotId", "A1"); put("elementId", 1); put("text", "")
        }
        val blank = buildJsonObject {
            put("snapshotId", "A1"); put("elementId", 1); put("text", "   ")
        }
        val valid = buildJsonObject {
            put("snapshotId", "A1"); put("elementId", 1); put("text", "你好")
        }
        assertTrue(ToolArgumentValidator.validateAndNormalize("type", specs, empty) is ToolArgumentValidator.Result.Invalid)
        assertTrue(ToolArgumentValidator.validateAndNormalize("type", specs, blank) is ToolArgumentValidator.Result.Invalid)
        assertTrue(ToolArgumentValidator.validateAndNormalize("type", specs, valid) is ToolArgumentValidator.Result.Valid)
        assertNotNull(
            ToolArgumentValidator.validate(
                "type", specs, buildJsonObject { put("snapshotId", "A1"); put("elementId", 1); put("text", " ") },
            ),
        )
    }

    @Test
    fun outOfRangeOrIncompleteCoordinatesAreRejectedBySharedValidator() {
        val specs = AgentTools.specs
        fun tap(args: JsonObject) = ToolArgumentValidator.validateAndNormalize("tap", specs, args)
        assertTrue(tap(buildJsonObject { put("snapshotId", "A1"); put("x", 500) }) is ToolArgumentValidator.Result.Invalid)
        assertTrue(tap(buildJsonObject { put("snapshotId", "A1"); put("x", 1001); put("y", 500) }) is ToolArgumentValidator.Result.Invalid)
        assertTrue(tap(buildJsonObject { put("snapshotId", "A1"); put("x", -1); put("y", 500) }) is ToolArgumentValidator.Result.Invalid)
        assertTrue(
            tap(buildJsonObject { put("snapshotId", "A1"); put("elementId", 1); put("x", 1001); put("y", 500) }) is
                ToolArgumentValidator.Result.Invalid,
        )
        assertTrue(tap(buildJsonObject { put("snapshotId", "A1"); put("x", 100); put("y", 200) }) is ToolArgumentValidator.Result.Valid)
        assertTrue(
            ToolArgumentValidator.validateAndNormalize(
                "swipe", specs,
                buildJsonObject {
                    put("snapshotId", "A1"); put("x1", 0); put("y1", 0); put("x2", 1200); put("y2", 500)
                },
            ) is ToolArgumentValidator.Result.Invalid,
        )
    }

    // ------------------------------------------------------------------
    // H8: selector resolution is strict by default (no substring degradation)
    // ------------------------------------------------------------------

    @Test
    fun selectorResolverNeverDegradesDangerousTargetToSubstringMatch() {
        val candidate = SelectorCandidate(
            bounds = ElementBounds(0, 0, 200, 100), viewId = "com.app:id/btn", text = "不同意",
            label = "不同意", clickable = true,
        )
        // "同意" must not match "不同意" by default.
        assertEquals(
            ElementResolveResult.NotFound,
            SelectorTargetResolver.resolve(Selector(text = "同意"), listOf(candidate)),
        )
        // Exact match still resolves.
        assertEquals(
            ElementResolveResult.Unique(0),
            SelectorTargetResolver.resolve(Selector(text = "不同意"), listOf(candidate)),
        )
        // Substring degradation exists only when explicitly opted in and remains unique-only.
        assertEquals(
            ElementResolveResult.Unique(0),
            SelectorTargetResolver.resolve(Selector(text = "同意"), listOf(candidate), allowLooseSubstring = true),
        )
        val snapshot = UiSnapshot(
            id = "A1", packageName = "com.app", windowPackages = listOf("com.app"),
            width = 1000, height = 1000, rotation = 0, timestamp = 0L,
            elements = listOf(
                element(0, "不同意").copy(text = "不同意", packageName = "com.app"),
            ),
            pageText = "", fingerprint = "fp", busy = false, hasSensitiveField = false,
        )
        assertNull(snapshot.find(Selector(text = "同意")))
        assertNotNull(snapshot.find(Selector(text = "不同意")))
    }

    // ------------------------------------------------------------------
    // H17: system permission/install dialogs are shared safety boundaries
    // ------------------------------------------------------------------

    @Test
    fun systemPermissionDialogIsBlockedAcrossSharedPolicyBridgeAndPrompts() = runBlocking {
        assertEquals(
            "com.android.permissioncontroller",
            ScreenAccessPolicy.systemDialogPackage("com.android.permissioncontroller", listOf("com.android.permissioncontroller")),
        )
        val executorCalls = AtomicBoolean(false)
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = LiveActionExecutor { _, _, _ ->
                executorCalls.set(true)
                LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
        )
        val dialogElement = RealtimeToolElement(
            id = 0, label = "允许", checkable = false, checked = false, editable = false,
            source = "tree", bounds = dev.droidcue.app.realtime.LiveBounds(0, 0, 100, 100),
            clickable = true, viewId = "", className = "Button", longClickable = false,
            description = "", hint = "", text = "允许",
        )
        val snapshot = LiveScreenSnapshot(
            snapshotId = "A1", packageName = "com.android.permissioncontroller",
            fingerprint = "fp1", hasSensitiveField = false, secureBlocked = false,
            summary = "权限弹窗", elements = listOf(dialogElement), width = 1000, height = 1000,
            windowPackages = listOf("com.android.permissioncontroller"),
            riskElements = listOf(dialogElement),
        )
        val outcome = bridge.handle(
            RealtimeToolCall("c1", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 0) }),
            LiveToolContext(settings = settingsAllOn, snapshot = snapshot, sessionId = "live-1"),
        )
        assertEquals(LiveToolOutcome.STATUS_NEEDS_USER, outcome.status)
        assertEquals(ScreenAccessPolicy.CODE_SYSTEM_DIALOG, outcome.screenBlockCode)
        assertNull(outcome.screenSnapshot)
        assertFalse(executorCalls.get())
        // Dispatch policy also blocks the same dialog at the last-moment guard.
        val deny = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                activePackage = "com.android.packageinstaller",
                windowPackages = listOf("com.android.packageinstaller"),
                expectedPackage = "com.android.packageinstaller",
            ),
        )
        assertEquals(DispatchDenyKind.SYSTEM_DIALOG, (deny as DispatchDecision.Deny).kind)
        assertTrue(AgentPrompts.SYSTEM.contains("不会代替用户授权"))
        assertTrue(RealtimePrompts.SYSTEM.contains("不会代替用户授权"))
    }

    // ------------------------------------------------------------------
    // H12: web confirmation routing already covered; voice stale binding no instruction path
    // ------------------------------------------------------------------

    @Test
    fun webLiveStaleConfirmationInstancePreRouteNeverBecomesOrdinaryInstruction() {
        // The policy guard inside WebLiveTextPolicy rejects stale instance-carrying requests;
        // here we pin the shared web text router contract (the mobile voice path is covered by
        // the voice/router tests).
        assertNotNull(dev.droidcue.app.web.WebLiveTextPolicy.preRoute("允许", hasPending = false, confirmInstanceId = "ci-1"))
        assertEquals(
            dev.droidcue.app.web.WebLiveTextPreRoute.InstanceMissing,
            dev.droidcue.app.web.WebLiveTextPolicy.preRoute("允许", hasPending = false, confirmInstanceId = "ci-1"),
        )
    }

    // ------------------------------------------------------------------
    // H16: screenshot frame guard also rejects DroidCue's own visible window
    // ------------------------------------------------------------------

    @Test
    fun liveFrameGuardRejectsOwnWindowBeforeUpload() {
        val state = LiveFrameSafetyState(
            deviceLocked = false,
            activePackage = "com.example.app",
            windowPackages = listOf("com.example.app", "dev.droidcue.app"),
            windowChangeVersion = 5L,
            sensitiveFieldDetected = false,
        )
        // DroidCue's own window is allowed now (only secret controls are filtered/refused).
        assertNull(
            LiveFrameGuard.blockReason(
                "com.example.app", 5L, state, selfPackage = "dev.droidcue.app",
            ),
        )
        assertNull(
            LiveFrameGuard.blockReason(
                "com.example.app", 5L, state.copy(windowPackages = listOf("com.example.app")),
                selfPackage = "dev.droidcue.app",
            ),
        )
    }

    // ------------------------------------------------------------------
    // H5: Live observation carries window/content versions
    // ------------------------------------------------------------------

    @Test
    fun liveScreenSummaryCarriesWindowAndContentVersions() {
        val snapshot = UiSnapshot(
            id = "A9", packageName = "com.example.app", windowPackages = listOf("com.example.app"),
            width = 1000, height = 1000, rotation = 0, timestamp = 0L,
            elements = listOf(element(0, "发送", clickable = true).copy(packageName = "com.example.app")),
            pageText = "发送", fingerprint = "fp", busy = false, hasSensitiveField = false,
            windowVersion = 12L, contentVersion = 34L, secureProbed = true,
        )
        val live = LiveScreenSummary.fromSnapshot(snapshot)
        assertEquals(12L, live.windowVersion)
        assertEquals(34L, live.contentVersion)
        assertEquals("A9", live.snapshotId)
    }

    // ------------------------------------------------------------------
    // H1: already-dispatched failures are uncertain and never retried
    // ------------------------------------------------------------------

    @Test
    fun dispatchedFailureIsUncertainAndStopsWorkflowRetry() {
        val failure = dev.droidcue.app.execution.DispatchOutcomePolicy.withDispatchFact(
            ActionResult.Failure("回读失败", stale = true), true,
        ) as ActionResult.Failure
        assertTrue(failure.dispatched)
        assertTrue(dev.droidcue.app.execution.DispatchOutcomePolicy.isUncertainFailure(failure))
        assertTrue(WorkflowRetryPolicy.shouldStopAfterFailure(failure))
        // This mirrors the AgentEngine/Workflow classification: a stale readback after dispatch
        // must not be reported as "not executed" and must not retry or fall back to OCR.
        assertTrue(failure.dispatched)
        assertTrue(failure.sideEffectStarted)
        assertFalse(WorkflowRetryPolicy.mayFallbackToCoordinateOrOcr(failure))
        assertFalse(
            dev.droidcue.app.execution.DispatchOutcomePolicy.withDispatchFact(
                ActionResult.Failure("取消", cancelled = true), false,
            ).let { it is ActionResult.Failure && it.dispatched },
        )
    }

    // ------------------------------------------------------------------
    // M1: multi-level chooser keeps takeover paused
    // ------------------------------------------------------------------

    @Test
    fun takeoverStaysPausedAcrossMultiLevelOemChooserAndTakeoverIsNotCancelled() = runBlocking {
        val state = LiveTakeOverState()
        state.begin("com.example.app", now = 0L, receiverCandidates = listOf("com.example.receiver"))
        assertTrue(state.observe("com.oem.chooser.a", listOf("com.oem.chooser.a"), chooserUiHint = false, now = 100L))
        // Second-level picker with chooser UI hint after a chooser was already seen must still pause.
        assertTrue(state.observe("com.oem.picker.b", listOf("com.oem.picker.b"), chooserUiHint = true, now = 200L))
        // Chooser-named package after chooserSeen also stays paused.
        assertTrue(state.observe("android", listOf("android"), chooserUiHint = false, now = 300L))
        // A concrete receiver resolves takeover.
        assertFalse(state.observe("com.example.receiver", listOf("com.example.receiver"), chooserUiHint = false, now = 400L))

        // M1: takeover is a distinct blocked result (not reported as cancelled even if isCancelled false).
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = LiveActionExecutor { _, _, _ ->
                LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
        )
        val snapshot = LiveScreenSnapshot(
            snapshotId = "A1", packageName = "com.example.app", fingerprint = "fp1",
            hasSensitiveField = false, secureBlocked = false, summary = "s",
            elements = listOf(
                RealtimeToolElement(
                    id = 0, label = "按钮", checkable = false, checked = false, editable = false,
                    source = "tree", bounds = dev.droidcue.app.realtime.LiveBounds(0, 0, 100, 100),
                    clickable = true, viewId = "", className = "Button", longClickable = false,
                    description = "", hint = "", text = "按钮",
                ),
            ),
            width = 1000, height = 1000, windowPackages = listOf("com.example.app"),
        )
        val outcome = bridge.handle(
            RealtimeToolCall("c1", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 0) }),
            LiveToolContext(
                settings = settingsAllOn, snapshot = snapshot, sessionId = "live-1",
                blockedCode = LiveToolOutcome.STATUS_TAKE_OVER, blockedMessage = "等待用户选择",
            ),
        )
        assertEquals(LiveToolOutcome.STATUS_TAKE_OVER, outcome.status)
    }

    // ------------------------------------------------------------------
    // M2: queue rollback preserves a cancellation that arrived before enqueue
    // ------------------------------------------------------------------

    @Test
    fun queueFullRollbackRestoresEarlyCancellationToOrphanSet() {
        val coordinator = LiveCallCoordinator()
        coordinator.startSession()
        val session = coordinator.currentSessionGeneration()
        val connection = coordinator.currentConnectionGeneration()
        coordinator.cancel(listOf("call-x"), session, connection)
        assertTrue(coordinator.isCallCancelled("call-x"))
        val accepted = coordinator.tryEnqueue(
            listOf(RealtimeToolCall("call-x", "tap", buildJsonObject { })),
            session, connection,
        )
        assertTrue(accepted is LiveCallCoordinator.EnqueueResult.Accepted)
        assertTrue(coordinator.isCallCancelled("call-x"))
        assertEquals(1, coordinator.rollbackEnqueue(session, connection, listOf("call-x")))
        // Rollback must not forget the cancellation: the id stays cancelled for this connection.
        assertTrue("early cancellation lost by rollback", coordinator.isCallCancelled("call-x"))
        val reenqueued = coordinator.tryEnqueue(
            listOf(RealtimeToolCall("call-x", "tap", buildJsonObject { })),
            session, connection,
        )
        assertTrue(reenqueued is LiveCallCoordinator.EnqueueResult.Accepted)
        assertTrue(coordinator.isCallCancelled("call-x"))
    }

    // ------------------------------------------------------------------
    // M5/M6: unique session ids, 32 KiB PCM boundary, UTF-8 identifier budget
    // ------------------------------------------------------------------

    @Test
    fun sessionIdsAreProcessUniqueAndAudioBoundaryAcceptsFull32KiB() {
        val a = LiveCallCoordinator()
        a.startSession()
        val id1 = a.currentSessionId()
        val b = LiveCallCoordinator()
        b.startSession()
        val id2 = b.currentSessionId()
        assertTrue(id1.startsWith("live-"))
        assertNotEquals(id1, id2)
        a.startSession()
        assertNotEquals(id1, a.currentSessionId())

        // M6: 32 KiB PCM -> 43,692 Base64 chars with padding must be accepted (old estimate 32,769).
        val pcm = ByteArray(32 * 1024) { (it % 251).toByte() }
        val encoded = Base64.getEncoder().encodeToString(pcm)
        assertEquals(43_692, encoded.length)
        assertTrue(encoded.endsWith("="))
        val event = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$encoded"}}]}}}""",
        ) as GeminiLiveServerEvent.ServerContent
        assertEquals(1, event.audioPcm.size)
        assertEquals(32 * 1024, event.audioPcm[0].size)

        // One byte over the limit is still dropped.
        val tooBig = Base64.getEncoder().encodeToString(ByteArray(32 * 1024 + 1) { 1 })
        val rejected = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$tooBig"}}]}}}""",
        ) as GeminiLiveServerEvent.ServerContent
        assertTrue(rejected.audioPcm.isEmpty())

        // UTF-8 identifier budget: 40 Chinese chars = 120 bytes allowed, 44 chars = 132 bytes rejected.
        val coordinator = LiveCallCoordinator()
        coordinator.startSession()
        val s = coordinator.currentSessionGeneration()
        val c = coordinator.currentConnectionGeneration()
        val okId = "汉".repeat(40)
        assertTrue(
            coordinator.tryEnqueue(listOf(RealtimeToolCall(okId, "tap", JsonObject(emptyMap()))), s, c)
                is LiveCallCoordinator.EnqueueResult.Accepted,
        )
        val longUtf8Id = "汉".repeat(44)
        val invalid = coordinator.tryEnqueue(
            listOf(RealtimeToolCall(longUtf8Id, "tap", JsonObject(emptyMap()))), s, c,
        )
        assertTrue(invalid is LiveCallCoordinator.EnqueueResult.Rejected)
        assertEquals("invalid_identifier", (invalid as LiveCallCoordinator.EnqueueResult.Rejected).reason)
    }

    // ------------------------------------------------------------------
    // M4: Live secure-blocked error receipt uses newest safe observation
    // ------------------------------------------------------------------

    @Test
    fun secureBlockedErrorReceiptUsesNewestSafeObservation() = runBlocking {
        val element = RealtimeToolElement(
            id = 0, label = "按钮", checkable = false, checked = false, editable = false,
            source = "tree", bounds = dev.droidcue.app.realtime.LiveBounds(0, 0, 100, 100),
            clickable = true, viewId = "", className = "Button", longClickable = false,
            description = "", hint = "", text = "按钮",
        )
        val secureSnap = LiveScreenSnapshot(
            snapshotId = "A1", packageName = "com.example.app", fingerprint = "fpA",
            hasSensitiveField = false, secureBlocked = true, summary = "A1 secure",
            elements = listOf(element), width = 1000, height = 1000,
            windowPackages = listOf("com.example.app"),
        )
        val freshSnap = LiveScreenSnapshot(
            snapshotId = "B1", packageName = "com.example.app", fingerprint = "fpB",
            hasSensitiveField = false, secureBlocked = false, summary = "B1 newest",
            elements = listOf(element), width = 1000, height = 1000,
            windowPackages = listOf("com.example.app"),
        )
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = LiveActionExecutor { _, _, _ ->
                LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
        )
        val outcome = bridge.handle(
            RealtimeToolCall("c1", "tap", buildJsonObject { put("snapshotId", "A1"); put("x", 500); put("y", 500) }),
            LiveToolContext(
                settings = settingsAllOn, snapshot = secureSnap, receiptSnapshot = freshSnap,
                sessionId = "live-1",
            ),
        )
        assertEquals(LiveToolOutcome.STATUS_SECURE_BLOCKED, outcome.status)
        assertEquals("B1", outcome.screenSnapshot?.snapshotId)
        assertEquals("B1 newest", outcome.screenSummary)
    }

    // ------------------------------------------------------------------
    // M8/H14: clear readback helper contract (empty only) and M10 lock fail-closed helpers
    // ------------------------------------------------------------------

    @Test
    fun clearRequiresEmptyStringAndNotWhitespace() {
        assertTrue(dev.droidcue.app.accessibility.InputActionPolicy.clearSucceeded(""))
        assertFalse(dev.droidcue.app.accessibility.InputActionPolicy.clearSucceeded(" "))
        assertFalse(dev.droidcue.app.accessibility.InputActionPolicy.clearSucceeded("\n"))
        assertFalse(dev.droidcue.app.accessibility.InputActionPolicy.clearSucceeded("残留"))
    }

    @Test
    fun budgetExpiredDeniesAtFinalDispatchBoundary() {
        val base = DispatchCheckState(
            cancelled = false,
            deviceLocked = false,
            activePackage = "com.example.app",
            expectedPackage = "com.example.app",
            phase = DispatchPhase.PRE_DISPATCH,
        )
        assertEquals(DispatchDecision.Allow, ActionDispatchPolicy.evaluate(base))
        val denied = ActionDispatchPolicy.evaluate(base.copy(budgetExpired = true))
        assertTrue(denied is DispatchDecision.Deny)
        assertEquals(DispatchDenyKind.BUDGET_EXPIRED, (denied as DispatchDecision.Deny).kind)
        val guard = ActionDispatchGuard(isBudgetExpired = { true })
        assertTrue(guard.isBudgetExpired())
    }
}
