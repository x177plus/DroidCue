package dev.droidcue.app

import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureConsistencyPolicy
import dev.droidcue.app.accessibility.ClipboardPort
import dev.droidcue.app.accessibility.ClipboardRestorePolicy
import dev.droidcue.app.accessibility.ClipboardSnapshot
import dev.droidcue.app.accessibility.ClipboardTransaction
import dev.droidcue.app.accessibility.ElementBounds
import dev.droidcue.app.accessibility.ElementResolveResult
import dev.droidcue.app.accessibility.InputActionPolicy
import dev.droidcue.app.accessibility.SafePasteCoordinator
import dev.droidcue.app.accessibility.ScreenshotFailureKind
import dev.droidcue.app.accessibility.ScreenshotPolicy
import dev.droidcue.app.accessibility.SelectorCandidate
import dev.droidcue.app.accessibility.SelectorTargetResolver
import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.agent.ActionDispatchTracker
import dev.droidcue.app.agent.AgentToolArgs
import dev.droidcue.app.agent.VisionRefineResult
import dev.droidcue.app.agent.mapVisionRefinePoint
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.Selector
import dev.droidcue.app.execution.ActionDispatchBoundary
import dev.droidcue.app.execution.ActionDispatchPolicy
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchDecision
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.DispatchOutcomePolicy
import dev.droidcue.app.execution.DispatchPhase
import dev.droidcue.app.execution.GestureDispatchState
import dev.droidcue.app.provider.AnthropicProvider
import dev.droidcue.app.provider.GeminiProvider
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelException
import dev.droidcue.app.provider.ModelStreamException
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.OpenAiCompatibleProvider
import dev.droidcue.app.provider.ToolArgumentValidator
import dev.droidcue.app.realtime.AudioQueueBudget
import dev.droidcue.app.realtime.GeminiLiveProtocol
import dev.droidcue.app.realtime.GeminiLiveServerEvent
import dev.droidcue.app.realtime.LiveBatchTracker
import dev.droidcue.app.realtime.LiveCallCoordinator
import dev.droidcue.app.realtime.LiveDeliveryTracker
import dev.droidcue.app.realtime.LiveExecutionGatePolicy
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveSessionStatus
import dev.droidcue.app.realtime.LiveTakeOverPolicy
import dev.droidcue.app.realtime.LiveTakeOverState
import dev.droidcue.app.realtime.LiveToolBridge
import dev.droidcue.app.realtime.LiveToolContext
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.realtime.RealtimeToolElement
import dev.droidcue.app.safety.EffectiveTargetPolicy
import dev.droidcue.app.safety.FieldScanState
import dev.droidcue.app.safety.LockWindowIdentity
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.UnlockWindowPolicy
import dev.droidcue.app.service.NotificationHelper
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.ConfirmationSource
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.voice.DualStageRecognizer
import dev.droidcue.app.voice.SpeechEvent
import dev.droidcue.app.voice.VoiceConfirmationBinding
import dev.droidcue.app.voice.finalEventForRecognizedText
import dev.droidcue.app.web.LiveSubmitResult
import dev.droidcue.app.web.WebConfirmRouter
import dev.droidcue.app.web.WebLiveAudioEvent
import dev.droidcue.app.web.WebLiveAudioSession
import dev.droidcue.app.web.WebLiveTextPolicy
import dev.droidcue.app.web.WebLiveTextPreRoute
import dev.droidcue.app.workflow.WorkflowRetryPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Round-4 closure regression tests for blocking 1-4, high/medium findings and test gaps. */
class ReviewRound4RegressionTest {
    private val settingsAllOn = AppSettings(
        confirmSend = true,
        confirmSecurity = true,
        confirmChange = true,
        confirmDelete = true,
        confirmMoney = true,
    )

    // ------------------------------------------------------------------
    // Blocking 1: screenshot outcome classification / scaling math
    // ------------------------------------------------------------------

    @Test
    fun screenshotPolicyClassifiesSecureApiAndScaling() {
        assertEquals(ScreenshotFailureKind.SECURE_BLOCKED, ScreenshotPolicy.classifyFailure(ScreenshotPolicy.ERROR_SECURE_WINDOW))
        listOf(
            ScreenshotPolicy.ERROR_INTERNAL,
            ScreenshotPolicy.ERROR_NO_ACCESS,
            ScreenshotPolicy.ERROR_INTERVAL_SHORT,
            ScreenshotPolicy.ERROR_INVALID_DISPLAY,
            ScreenshotPolicy.ERROR_INVALID_WINDOW,
        ).forEach { code ->
            assertEquals(ScreenshotFailureKind.API_FAILED, ScreenshotPolicy.classifyFailure(code))
        }
        assertEquals(1024 to 768, ScreenshotPolicy.scaledSize(4000, 3000, 1024))
        assertEquals(768 to 1024, ScreenshotPolicy.scaledSize(3000, 4000, 1024))
        assertEquals(100 to 50, ScreenshotPolicy.scaledSize(100, 50, 1024))
        assertEquals(1 to 1, ScreenshotPolicy.scaledSize(1, 3000, 1))
        assertNull(ScreenshotPolicy.scaledSize(0, 100, 1024))
        // Hardware bitmaps from wrapHardwareBuffer must be copied to software before Canvas/scaling.
        assertTrue(ScreenshotPolicy.requiresSoftwareCopy("HARDWARE"))
        assertFalse(ScreenshotPolicy.requiresSoftwareCopy("ARGB_8888"))
    }

    // ------------------------------------------------------------------
    // Blocking 2: pre vs post dispatch guard + dispatch fact
    // ------------------------------------------------------------------

    @Test
    fun postDispatchPhaseAllowsOwnChangesButStillEnforcesSafety() {
        val base = DispatchCheckState(
            activePackage = "com.example.app",
            windowPackages = listOf("com.example.app"),
            expectedPackage = "com.example.app",
            sensitiveState = FieldScanState.CLEAN,
            contentVersion = 7L,
            expectedContentVersion = 7L,
            pageFingerprint = "fpA",
            expectedFingerprint = "fpA",
            pageContextFingerprint = "ctxA",
            expectedContextFingerprint = "ctxA",
            phase = DispatchPhase.PRE_DISPATCH,
        )
        // Pre-dispatch remains strict.
        val preChanged = ActionDispatchPolicy.evaluate(base.copy(contentVersion = 8L, pageFingerprint = "fpB"))
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, (preChanged as DispatchDecision.Deny).kind)
        // Read-only post-action verification never authorizes a side effect but allows readback
        // changes of the action's own output.
        val postVerify = ActionDispatchPolicy.evaluate(
            base.copy(phase = DispatchPhase.POST_VERIFY, contentVersion = 8L, pageFingerprint = "fpB"),
        )
        assertEquals(DispatchDecision.Allow, postVerify)
        // B3: follow-up side-effecting dispatch after an accepted action requires the page-context
        // fingerprint and monotonic content version; it is no longer an unconditional Allow.
        val postBase = base.copy(
            phase = DispatchPhase.POST_DISPATCH,
            contentVersion = 8L,
            pageFingerprint = "fpB",
            pageContextFingerprint = "ctxA",
            windowIdentity = "id=7|title=Chat|class=MainActivity",
            expectedWindowIdentity = "id=7|title=Chat|class=MainActivity",
            contextHasSemanticEvidence = true,
        )
        assertEquals(DispatchDecision.Allow, ActionDispatchPolicy.evaluate(postBase))
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(postBase.copy(pageContextFingerprint = "ctxB")) as DispatchDecision.Deny).kind,
        )
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(postBase.copy(pageContextFingerprint = null)) as DispatchDecision.Deny).kind,
        )
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(postBase.copy(expectedContextFingerprint = null)) as DispatchDecision.Deny).kind,
        )
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(postBase.copy(contentVersion = 6L)) as DispatchDecision.Deny).kind,
        )
        // B3: changed/unavailable window identity or missing distinguishing evidence denies.
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(postBase.copy(windowIdentity = "id=8|title=Chat|class=MainActivity")) as DispatchDecision.Deny).kind,
        )
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(postBase.copy(windowIdentity = null)) as DispatchDecision.Deny).kind,
        )
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(
                postBase.copy(
                    expectedWindowIdentity = null,
                    windowIdentity = null,
                    contextHasSemanticEvidence = false,
                ),
            ) as DispatchDecision.Deny).kind,
        )
        // Missing window identity is still allowed when non-target semantic evidence matches.
        assertEquals(
            DispatchDecision.Allow,
            ActionDispatchPolicy.evaluate(
                postBase.copy(expectedWindowIdentity = null, windowIdentity = null, contextHasSemanticEvidence = true),
            ),
        )
        // Cancellation/lock/sensitive/protected/system-dialog/package checks stay enforced.
        assertEquals(DispatchDenyKind.CANCELLED, (ActionDispatchPolicy.evaluate(postBase.copy(cancelled = true)) as DispatchDecision.Deny).kind)
        assertEquals(DispatchDenyKind.DEVICE_LOCKED, (ActionDispatchPolicy.evaluate(postBase.copy(deviceLocked = true)) as DispatchDecision.Deny).kind)
        assertEquals(DispatchDenyKind.SENSITIVE_SCREEN, (ActionDispatchPolicy.evaluate(postBase.copy(sensitiveState = FieldScanState.SENSITIVE)) as DispatchDecision.Deny).kind)
        assertEquals(DispatchDenyKind.UNKNOWN_SCREEN, (ActionDispatchPolicy.evaluate(postBase.copy(sensitiveState = FieldScanState.UNKNOWN)) as DispatchDecision.Deny).kind)
        assertEquals(DispatchDenyKind.PROTECTED_APP, (ActionDispatchPolicy.evaluate(postBase.copy(activePackage = "com.tencent.mm")) as DispatchDecision.Deny).kind)
        assertEquals(
            DispatchDenyKind.SYSTEM_DIALOG,
            (ActionDispatchPolicy.evaluate(
                postBase.copy(activePackage = "com.android.permissioncontroller"),
            ) as DispatchDecision.Deny).kind,
        )
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, (ActionDispatchPolicy.evaluate(postBase.copy(activePackage = "com.other")) as DispatchDecision.Deny).kind)
    }

    @Test
    fun dispatchBoundaryReportsSideEffectAtTrueBoundaryAndFailureCarriesFourStates() = runBlocking {
        val boundaryState = { DispatchCheckState(activePackage = "com.example.app", expectedPackage = "com.example.app") }
        var notifications = 0
        val boundary = ActionDispatchBoundary(state = boundaryState, onDispatched = { notifications++ })
        val notAccepted = boundary.dispatchGesture { GestureDispatchState.NOT_ACCEPTED }
        assertEquals(0, notifications)
        assertFalse(notAccepted.gestureStarted)
        val completed = boundary.dispatchGesture { GestureDispatchState.COMPLETED }
        assertEquals(1, notifications)
        val interrupted = boundary.dispatchGesture { GestureDispatchState.CANCELLED_AFTER_START }
        assertEquals(2, notifications)
        assertTrue(interrupted.gestureStarted)
        val unknown = boundary.dispatchGesture { GestureDispatchState.UNKNOWN }
        assertEquals(3, notifications)
        assertTrue(unknown.gestureStarted)

        val notAcceptedFailure = ActionResult.Failure("未接受", gestureState = GestureDispatchState.NOT_ACCEPTED)
        assertFalse(notAcceptedFailure.sideEffectStarted)
        assertFalse(notAcceptedFailure.uncertain)
        val interruptedFailure = ActionResult.Failure(
            "已开始但中断",
            uncertain = true,
            gestureState = GestureDispatchState.CANCELLED_AFTER_START,
        )
        assertTrue(interruptedFailure.sideEffectStarted)
        assertTrue(WorkflowRetryPolicy.shouldStopAfterFailure(interruptedFailure))
        assertTrue(WorkflowRetryPolicy.shouldStopAfterFailure(ActionResult.Failure("postcheck", dispatched = true)))
        assertFalse(WorkflowRetryPolicy.shouldStopAfterFailure(notAcceptedFailure))

        val tracker = ActionDispatchTracker()
        assertTrue(tracker.markDispatched())
        assertFalse(tracker.markDispatched())
        assertTrue(tracker.wasDispatched)

        // H2: acceptance callback records the dispatch fact BEFORE the completion callback returns.
        val acceptedBoundary = ActionDispatchBoundary(
            state = { DispatchCheckState(activePackage = "com.example.app", expectedPackage = "com.example.app") },
            onDispatched = { notifications++ },
        )
        val before = notifications
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val inflight = async(Dispatchers.Default) {
            acceptedBoundary.dispatchGestureWithAcceptance { onAccepted ->
                onAccepted()
                gate.await()
                GestureDispatchState.COMPLETED
            }
        }
        withTimeout(2_000) {
            while (notifications == before) kotlinx.coroutines.yield()
        }
        assertFalse("acceptance fact must be registered before completion callback", inflight.isCompleted)
        assertEquals(before + 1, notifications)
        gate.complete(Unit)
        val acceptedOutcome = inflight.await()
        assertEquals(GestureDispatchState.COMPLETED, acceptedOutcome.gestureState)
        assertEquals("onDispatched runs at most once per gesture", before + 1, notifications)

        // H1: the dispatch fact merges into any later failure result.
        val readbackFailure = ActionResult.Failure("回读失败", stale = true)
        val merged = DispatchOutcomePolicy.withDispatchFact(readbackFailure, dispatched = true)
        assertTrue((merged as ActionResult.Failure).dispatched)
        assertTrue(merged.sideEffectStarted)
        assertTrue(DispatchOutcomePolicy.isUncertainFailure(merged))
        assertEquals(merged, DispatchOutcomePolicy.withDispatchFact(merged, dispatched = true))
        assertFalse((DispatchOutcomePolicy.withDispatchFact(readbackFailure, dispatched = false) as ActionResult.Failure).sideEffectStarted)
    }

    // ------------------------------------------------------------------
    // Blocking 3 + M21: clipboard ownership / paste gate / restore
    // ------------------------------------------------------------------

    private class FakeClipboardPort : ClipboardPort {
        var present = true
        var label: String? = "user"
        var text: String? = "用户剪切板"
        var isText = true
        var timestamp = 1L
        var failSet = false
        var failRead = false
        var onSet: (() -> Unit)? = null
        var restored: ClipboardSnapshot? = null
        var cleared = false

        override fun current(): ClipboardSnapshot? =
            if (failRead) null else ClipboardSnapshot(present, label, text, isText, timestamp)

        override fun setText(label: String, text: String): Boolean {
            if (failSet) return false
            this.label = label
            this.text = text
            this.present = true
            this.isText = true
            this.timestamp++
            onSet?.invoke()
            return true
        }

        override fun clear() {
            cleared = true
            present = false
            label = null
            text = null
            timestamp++
        }

        override fun restore(snapshot: ClipboardSnapshot): Boolean {
            restored = snapshot
            present = snapshot.present
            label = snapshot.label
            text = snapshot.text
            isText = snapshot.isText
            timestamp = snapshot.timestamp
            return true
        }
    }

    @Test
    fun failedOrUnverifiedClipboardWriteNeverInvokesPaste() {
        // Write API failure.
        val failing = FakeClipboardPort().apply { failSet = true }
        var pastes = 0
        val tx1 = ClipboardTransaction(failing, idFactory = { "tx1" })
        val coordinator1 = SafePasteCoordinator(tx1)
        assertFalse(
            coordinator1.paste("paste", "secret", targetReady = { true }, paste = { pastes++; true }),
        )
        assertEquals(0, pastes)

        // Unreadable clipboard after write.
        val unreadable = FakeClipboardPort().apply { failRead = true }
        val tx2 = ClipboardTransaction(unreadable, idFactory = { "tx2" })
        assertFalse(
            SafePasteCoordinator(tx2).paste("paste", "secret", targetReady = { true }, paste = { pastes++; true }),
        )
        assertEquals(0, pastes)

        // Clipboard replaced by the user between write and paste (ownership lost).
        val overwritten = FakeClipboardPort().apply {
            onSet = {
                // Simulate the system/user replacing the clip right after our write.
                label = "other-app"
                text = "用户新内容"
                timestamp++
            }
        }
        val tx3 = ClipboardTransaction(overwritten, idFactory = { "tx3" })
        assertFalse(
            SafePasteCoordinator(tx3).paste("paste", "secret", targetReady = { true }, paste = { pastes++; true }),
        )
        assertEquals(0, pastes)

        // Target identity changed before paste.
        val normal = FakeClipboardPort()
        val tx4 = ClipboardTransaction(normal, idFactory = { "tx4" })
        val written = tx4.write("paste", "secret")
        assertNotNull(written)
        assertFalse(tx4.confirmPaste(written!!, "different-text"))
        assertFalse(
            SafePasteCoordinator(tx4).paste("paste", "secret", targetReady = { false }, paste = { pastes++; true }),
        )
        assertEquals(0, pastes)

        // B4: clipboard replaced while targetReady() runs must not be pasted.
        val replacedDuringReady = FakeClipboardPort()
        val txReady = ClipboardTransaction(replacedDuringReady, idFactory = { "txReady" })
        val readyPastsBefore = pastes
        val pastedAfterReplace = SafePasteCoordinator(txReady).paste(
            labelBase = "paste",
            text = "secret",
            targetReady = {
                replacedDuringReady.label = "user-copied"
                replacedDuringReady.text = "用户临时复制"
                replacedDuringReady.timestamp++
                true
            },
            paste = { pastes++; true },
        )
        assertFalse(pastedAfterReplace)
        assertEquals(readyPastsBefore, pastes)
        assertEquals("用户临时复制", replacedDuringReady.text)

        // Only when write + ownership + target identity all hold does paste run once.
        val ok = FakeClipboardPort()
        val tx5 = ClipboardTransaction(ok, idFactory = { "tx5" })
        var pastedText: String? = null
        val pasted = SafePasteCoordinator(tx5).paste(
            labelBase = "paste",
            text = "secret",
            targetReady = { true },
            paste = { pastes++; pastedText = ok.text; true },
        )
        assertTrue(pasted)
        assertEquals(1, pastes)
        assertEquals("secret", pastedText)
        assertTrue(ok.label!!.startsWith("droidcue-tx5-"))
    }

    @Test
    fun clipboardTransactionRestoresOnlyLastKnownOwnContentAndRandomizesLabels() {
        val port = FakeClipboardPort()
        val tx = ClipboardTransaction(port, idFactory = { "randomA" })
        val written = tx.write("paste", "hello")!!
        assertTrue(written.label.startsWith("droidcue-randomA-paste-"))
        // Exact latest written clip is restored to the previous user clip.
        tx.restore()
        assertEquals("user", port.label)
        assertEquals("用户剪切板", port.text)
        assertNotNull(port.restored)

        // User copies the same text under a new label/timestamp: must not be overwritten.
        val port2 = FakeClipboardPort()
        val tx2 = ClipboardTransaction(port2, idFactory = { "randomB" })
        tx2.write("paste", "same")
        port2.label = "user-copied"
        port2.text = "same"
        port2.timestamp += 5
        tx2.restore()
        assertNull(port2.restored)
        assertEquals("user-copied", port2.label)

        // Same label+text but a newer timestamp (user re-copy) is also left alone.
        val port3 = FakeClipboardPort()
        val tx3 = ClipboardTransaction(port3, idFactory = { "randomC" })
        val w3 = tx3.write("paste", "same")!!
        port3.label = w3.label
        port3.text = "same"
        port3.timestamp += 1
        tx3.restore()
        assertNull(port3.restored)

        // H13: a cut is attributable only when the expected cut text is observed AND the clipboard
        // actually changed from a readable pre-cut snapshot.
        val port4 = FakeClipboardPort()
        val tx4 = ClipboardTransaction(port4, idFactory = { "randomD" })
        val beforeCut = tx4.snapshotBeforeCut()
        assertNotNull(beforeCut)
        port4.label = null
        port4.text = "被剪切文本"
        port4.timestamp++
        assertTrue(tx4.recordCut("被剪切文本", beforeCut))
        tx4.restore()
        assertEquals("user", port4.label)
        assertEquals("用户剪切板", port4.text)
        assertNotNull(port4.restored)

        // Unexpected clip content (user copied something else) is never attributed/restored over.
        val port5 = FakeClipboardPort()
        val tx5 = ClipboardTransaction(port5, idFactory = { "randomE" })
        val beforeCut5 = tx5.snapshotBeforeCut()
        port5.label = "user-copied"
        port5.text = "用户新内容"
        port5.timestamp++
        assertFalse(tx5.recordCut("被剪切文本", beforeCut5))
        tx5.restore()
        assertNull(port5.restored)
        assertEquals("用户新内容", port5.text)

        // Unchanged clipboard cannot be attributed to a cut.
        val port6 = FakeClipboardPort()
        val tx6 = ClipboardTransaction(port6, idFactory = { "randomF" })
        val beforeCut6 = tx6.snapshotBeforeCut()
        assertFalse(tx6.recordCut("被剪切文本", beforeCut6))

        // Unreadable initial clipboard disables clipboard transaction writes entirely.
        val unreadable = FakeClipboardPort().apply { failRead = true }
        val txUnreadable = ClipboardTransaction(unreadable, idFactory = { "randomG" })
        assertNull(txUnreadable.write("paste", "secret"))
        assertFalse(txUnreadable.recordCut("x", null))

        // Restore policy rejects partial text-only attribution and timestamp mismatch.
        assertEquals(
            ClipboardRestorePolicy.RestoreDecision.LEAVE,
            ClipboardRestorePolicy.decide(
                wroteAny = true, oldPresent = true, currentPresent = true, currentIsText = true,
                currentLabel = "TextView", currentText = "旧文本",
                ourLabels = setOf("TextView"), knownContents = setOf("旧文本"),
                lastKnownLabel = "", lastKnownText = "旧文本", lastKnownTimestamp = 10L,
                currentTimestamp = 11L,
            ),
        )
        assertEquals(
            ClipboardRestorePolicy.RestoreDecision.RESTORE_OLD,
            ClipboardRestorePolicy.decide(
                wroteAny = true, oldPresent = true, currentPresent = true, currentIsText = true,
                currentLabel = "droidcue-x-1", currentText = "旧文本",
                ourLabels = setOf("droidcue-x-1"), knownContents = setOf("旧文本"),
                currentTimestamp = 10L, lastKnownLabel = "droidcue-x-1",
                lastKnownText = "旧文本", lastKnownTimestamp = 10L,
            ),
        )
    }

    // ------------------------------------------------------------------
    // H5-H11 policies: capture, selector, effective target, unlock, vision
    // ------------------------------------------------------------------

    @Test
    fun captureConsistencyRequiresUnchangedPackageWindowAndContentVersions() {
        assertNull(
            CaptureConsistencyPolicy.verify("com.app", 1L, 2L, "com.app", 1L, 2L),
        )
        assertEquals(
            CaptureConsistencyPolicy.REASON_PACKAGE_UNREADABLE,
            CaptureConsistencyPolicy.verify("com.app", 1L, 2L, "", 1L, 2L),
        )
        assertEquals(
            CaptureConsistencyPolicy.REASON_PACKAGE_CHANGED,
            CaptureConsistencyPolicy.verify("com.app", 1L, 2L, "com.other", 1L, 2L),
        )
        assertEquals(
            CaptureConsistencyPolicy.REASON_VERSION_CHANGED,
            CaptureConsistencyPolicy.verify("com.app", 1L, 2L, "com.app", 2L, 2L),
        )
        assertEquals(
            CaptureConsistencyPolicy.REASON_VERSION_CHANGED,
            CaptureConsistencyPolicy.verify("com.app", 1L, 2L, "com.app", 1L, 3L),
        )
    }

    @Test
    fun selectorResolverCombinesAllFieldsAndRefusesAmbiguousMatches() {
        val row1 = SelectorCandidate(
            bounds = ElementBounds(0, 0, 200, 100), viewId = "com.app:id/btn", text = "第一行",
            label = "第一行", clickable = true,
        )
        val row2 = SelectorCandidate(
            bounds = ElementBounds(0, 100, 200, 200), viewId = "com.app:id/btn", text = "第二行",
            label = "第二行", clickable = true,
        )
        val candidates = listOf(row1, row2)
        // Same resourceId alone is ambiguous (never picks the first row).
        assertEquals(
            ElementResolveResult.Ambiguous,
            SelectorTargetResolver.resolve(Selector(resourceId = "com.app:id/btn"), candidates),
        )
        // Adding text/description/bounds resolves the intended row uniquely.
        assertEquals(
            ElementResolveResult.Unique(1),
            SelectorTargetResolver.resolve(
                Selector(resourceId = "com.app:id/btn", text = "第二行"),
                candidates,
            ),
        )
        assertEquals(
            ElementResolveResult.Unique(1),
            SelectorTargetResolver.resolve(
                Selector(resourceId = "com.app:id/btn", bounds = "0,100,200,200"),
                candidates,
            ),
        )
        // Conflicting fields are NotFound (no fallback to the resourceId match).
        assertEquals(
            ElementResolveResult.NotFound,
            SelectorTargetResolver.resolve(
                Selector(resourceId = "com.app:id/btn", text = "不存在的行"),
                candidates,
            ),
        )
        assertEquals(
            ElementResolveResult.NotFound,
            SelectorTargetResolver.resolve(Selector(), candidates),
        )
    }

    @Test
    fun effectiveTargetPolicyBindsRealAcceptorAndFailsClosedOnUnknownSemantics() {
        val labeled = RiskTarget(1, "发送", 0, 0, 200, 100, clickable = true)
        val ok = EffectiveTargetPolicy.resolveExplicit(listOf(labeled), labeled)
        assertFalse(ok.forceConfirm)
        assertEquals("发送", ok.label)

        val blank = RiskTarget(2, "", 0, 0, 200, 100, clickable = true)
        val blankResult = EffectiveTargetPolicy.resolveExplicit(listOf(blank), blank)
        assertTrue(blankResult.forceConfirm)

        // Non-clickable child with a labeled clickable ancestor resolves the ancestor's label.
        val container = RiskTarget(10, "发送", 0, 0, 300, 120, clickable = true)
        val child = RiskTarget(11, "", 20, 20, 120, 80, clickable = false)
        val inherited = EffectiveTargetPolicy.resolveExplicit(listOf(container, child), child)
        assertFalse(inherited.forceConfirm)
        assertEquals("发送", inherited.label)

        // Two clickable ancestors with different semantics force confirmation.
        val ancestorA = RiskTarget(20, "删除", 0, 0, 400, 120, clickable = true)
        val ancestorB = RiskTarget(21, "发送", 0, 0, 300, 100, clickable = true)
        val conflicting = EffectiveTargetPolicy.resolveExplicit(
            listOf(ancestorA, ancestorB, RiskTarget(22, "", 20, 20, 80, 80, clickable = false)),
            RiskTarget(22, "", 20, 20, 80, 80, clickable = false),
        )
        assertTrue(conflicting.forceConfirm)

        // Blank switch inside a labeled row inherits the row's semantic label (real acceptor bound).
        val row = RiskTarget(30, "WLAN", 0, 0, 300, 120, clickable = true)
        val switch = RiskTarget(31, "", 220, 30, 290, 90, checkable = true, clickable = true)
        val toggle = EffectiveTargetPolicy.resolveExplicit(listOf(row, switch), switch, toggle = true)
        assertFalse(toggle.forceConfirm)
        assertEquals("WLAN", toggle.label)
        assertTrue(toggle.identity.contains("WLAN"))
        // Without any readable label in the chain, a blank toggle forces confirmation.
        val lonely = RiskTarget(33, "", 0, 0, 100, 100, checkable = true, clickable = true)
        assertTrue(EffectiveTargetPolicy.resolveExplicit(listOf(lonely), lonely, toggle = true).forceConfirm)

        // Newline normalization keeps Live/ScreenElement identities aligned.
        val withNewline = RiskTarget(40, "发送\n消息", 0, 0, 100, 100, clickable = true)
        val withSpace = RiskTarget(41, "发送 消息", 0, 0, 100, 100, clickable = true)
        assertEquals(
            EffectiveTargetPolicy.resolveExplicit(listOf(withNewline), withNewline).identity,
            EffectiveTargetPolicy.resolveExplicit(listOf(withSpace), withSpace).identity,
        )

        // B2: a clickable child whose ACTION_CLICK is rejected can fall back to an actionable
        // ancestor; the ancestor must be part of the candidate chain and its semantics force
        // confirmation even though the child itself looked harmless.
        val deleteParent = RiskTarget(50, "删除", 0, 0, 300, 120, clickable = true)
        val harmlessChild = RiskTarget(51, "查看详情", 20, 20, 120, 80, clickable = true)
        val childResult = EffectiveTargetPolicy.resolveExplicit(listOf(deleteParent, harmlessChild), harmlessChild)
        assertTrue(childResult.forceConfirm)
        assertTrue("删除" in childResult.label)
        assertTrue(childResult.candidateIds.containsAll(listOf(50, 51)))
        // Long-press falls back through longClickable ancestors, audited too.
        val longDelete = RiskTarget(60, "删除", 0, 0, 300, 120, longClickable = true)
        val longChild = RiskTarget(61, "预览", 20, 20, 120, 80, longClickable = true)
        val longResult = EffectiveTargetPolicy.resolveExplicit(listOf(longDelete, longChild), longChild, longPress = true)
        assertTrue(longResult.forceConfirm)
        assertTrue("删除" in longResult.label)
        // Coordinate gesture at the element center is folded into assessment + approval identity.
        val smallTarget = RiskTarget(70, "同意", 400, 400, 500, 500, clickable = true)
        val gateOverlap = listOf(smallTarget, RiskTarget(71, "删除", 380, 380, 520, 520, clickable = false))
        val withGesture = EffectiveTargetPolicy.resolveExplicitWithGesture(
            gateOverlap, smallTarget, screenWidth = 1000, screenHeight = 1000, includeGesture = true,
        )
        assertTrue(withGesture.identity.contains("\u0002gesture="))
        assertTrue(withGesture.gestureIdentity.isNotBlank())
        val withoutGesture = EffectiveTargetPolicy.resolveExplicitWithGesture(
            gateOverlap, smallTarget, screenWidth = 1000, screenHeight = 1000, includeGesture = false,
        )
        assertFalse(withoutGesture.identity.contains("\u0002gesture="))
    }

    @Test
    fun unlockPolicyRequiresCredentialInputInterfaceEvidence() {
        val base = LockWindowIdentity(
            packageName = "com.android.systemui", windowId = 5, uid = 1000,
            isSystemApp = true, platformSigned = true, className = "FrameLayout",
        )
        assertTrue(UnlockWindowPolicy.isTrustedKeyguardWindow(base))
        assertTrue(UnlockWindowPolicy.isExpectedLockScreen(true, "dev.droidcue.app", base))
        assertFalse(UnlockWindowPolicy.hasCredentialInputEvidence(base))
        assertFalse(
            UnlockWindowPolicy.isExpectedLockScreen(
                true, "dev.droidcue.app", base, requireCredentialInput = true,
            ),
        )
        val pinInput = base.copy(className = "com.android.systemui.keyguard.PinView")
        assertTrue(UnlockWindowPolicy.hasCredentialInputEvidence(pinInput))
        assertTrue(
            UnlockWindowPolicy.isExpectedLockScreen(
                true, "dev.droidcue.app", pinInput, requireCredentialInput = true,
            ),
        )
        val byId = base.copy(credentialViewIds = setOf("com.android.systemui:id/keyguard_pin_view"))
        assertTrue(UnlockWindowPolicy.hasCredentialInputEvidence(byId))
        val notificationShade = base.copy(className = "NotificationShade")
        assertFalse(UnlockWindowPolicy.hasCredentialInputEvidence(notificationShade))
        val pattern = base.copy(credentialControlClasses = setOf("android.widget.LockPatternView"))
        assertTrue(UnlockWindowPolicy.hasCredentialInputEvidence(pattern))
        // H9: generic "keyguard" ids and SIM PIN/PUK screens are not device credential evidence.
        assertFalse(
            UnlockWindowPolicy.hasCredentialInputEvidence(
                base.copy(credentialViewIds = setOf("com.android.systemui:id/keyguard_root")),
            ),
        )
        assertFalse(
            UnlockWindowPolicy.hasCredentialInputEvidence(
                base.copy(credentialViewIds = setOf("com.android.systemui:id/sim_pin_view")),
            ),
        )
        assertFalse(
            UnlockWindowPolicy.hasCredentialInputEvidence(
                base.copy(credentialViewIds = setOf("com.android.systemui:id/sim_puk_view")),
            ),
        )
        assertFalse(
            UnlockWindowPolicy.hasCredentialInputEvidence(
                base.copy(className = "com.android.systemui.keyguard.PinView", simCredentialDetected = true),
            ),
        )
        assertFalse(
            UnlockWindowPolicy.hasCredentialInputEvidence(
                base.copy(className = "com.android.systemui.keyguard.PinView", credentialSubtreeCount = 2),
            ),
        )
        assertFalse(
            UnlockWindowPolicy.hasCredentialInputEvidence(
                base.copy(className = "com.android.systemui.keyguard.PinView", credentialSubtreeCount = 0),
            ),
        )
        // Type-specific evidence (PIN vs pattern).
        val pinView = base.copy(className = "com.android.systemui.keyguard.PinView")
        assertTrue(UnlockWindowPolicy.hasCredentialInputEvidence(pinView, kind = "pin"))
        assertFalse(UnlockWindowPolicy.hasCredentialInputEvidence(pinView, kind = "pattern"))
        assertTrue(UnlockWindowPolicy.hasCredentialInputEvidence(pattern, kind = "pattern"))
        assertFalse(UnlockWindowPolicy.hasCredentialInputEvidence(pattern, kind = "pin"))
    }

    @Test
    fun visionRefineRejectsOutOfRangeAndUsesExplicitTimeoutNotFoundStates() {
        assertEquals(VisionRefineResult.Timeout, mapVisionRefinePoint(null, 0, 0, 100, 100, 1000, 1000))
        val finish = ModelDecision(
            null,
            listOf(ModelToolCall("f", "finish", buildJsonObject { put("summary", "没找到") })),
        )
        val missing = mapVisionRefinePoint(finish, 0, 0, 100, 100, 1000, 1000)
        assertTrue(missing is VisionRefineResult.NotFound)
        val outOfRange = ModelDecision(
            null,
            listOf(ModelToolCall("t", "tap", buildJsonObject { put("x", -1); put("y", 500) })),
        )
        assertTrue(
            runCatching { mapVisionRefinePoint(outOfRange, 0, 0, 100, 100, 1000, 1000) }
                .exceptionOrNull() is ModelStreamException,
        )
        val ok = ModelDecision(
            null,
            listOf(ModelToolCall("t", "tap", buildJsonObject { put("x", 250); put("y", 500) })),
        )
        val success = mapVisionRefinePoint(ok, 100, 200, 400, 400, 1000, 1000)
        assertTrue(success is VisionRefineResult.Success)
        assertEquals(200.0, (success as VisionRefineResult.Success).x, 0.001)
        assertEquals(400.0, success.y, 0.001)

        // Unknown tool names never silently become "not found".
        val illegal = ModelDecision(
            null,
            listOf(ModelToolCall("t", "swipe", buildJsonObject { put("x", 1); put("y", 1) })),
        )
        assertTrue(
            runCatching { mapVisionRefinePoint(illegal, 0, 0, 100, 100, 1000, 1000) }
                .exceptionOrNull() is ModelStreamException,
        )
    }

    // ------------------------------------------------------------------
    // H14: provider schema tolerates stray snapshotId + named-tool failures
    // ------------------------------------------------------------------

    @Test
    fun navigationAndFinishToolsIgnoreStraySnapshotIdAcrossProviders() = runBlocking {
        assertNull(
            ToolArgumentValidator.validateSpec(
                AgentTools.specs.first { it.name == "launch_app" },
                buildJsonObject { put("snapshotId", "A1"); put("package", "com.android.settings") },
            ),
        )
        assertNull(
            ToolArgumentValidator.validateSpec(
                AgentTools.specs.first { it.name == "finish" },
                buildJsonObject { put("snapshotId", "A1"); put("summary", "完成") },
            ),
        )
        val server = MockWebServer()
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()
            val turn = ModelTurn("打开设置", "界面", null, null, 0, 0, 1, 1)
            val tools = AgentTools.specs

            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"choices":[{"message":{"content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"launch_app","arguments":"{\"snapshotId\":\"A1\",\"package\":\"com.android.settings\"}"}}]},"finish_reason":"tool_calls"}]}""",
                ),
            )
            val openAi = OpenAiCompatibleProvider(client, server.url("/v1").toString(), "gpt-4o-mini", "k", streaming = false)
            assertEquals("launch_app", openAi.decide("sys", turn, tools).toolCalls.single().name)

            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"content":[{"type":"tool_use","id":"t1","name":"launch_app","input":{"snapshotId":"A1","package":"com.android.settings"}}]}""",
                ),
            )
            val anthropic = AnthropicProvider(client, server.url("/").toString(), "claude-sonnet-4", "k", streaming = false)
            assertEquals("launch_app", anthropic.decide("sys", turn, tools).toolCalls.single().name)

            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"launch_app","args":{"snapshotId":"A1","package":"com.android.settings"}}}]},"finishReason":"STOP"}]}""",
                ),
            )
            val gemini = GeminiProvider(client, server.url("/").toString(), "gemini-2.0-flash", "k", streaming = false)
            assertEquals("launch_app", gemini.decide("sys", turn, tools).toolCalls.single().name)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun sseReaderSupportsBareCrCrlfAndFragmentedLines() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()
            // Bare CR event separator.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"CR结尾\"},\"finish_reason\":\"stop\"}]}\r\r",
                ),
            )
            assertEquals("CR结尾", OpenAiCompatibleProvider(client, server.url("/v1").toString(), "gpt-4o-mini", "k", streaming = true).complete("s", "u"))
            // CRLF event separator, released in tiny fragments.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"CRLF\"},\"finish_reason\":\"stop\"}]}\r\n\r\n",
                    )
                    .throttleBody(2, 5, TimeUnit.MILLISECONDS),
            )
            assertEquals("CRLF", OpenAiCompatibleProvider(client, server.url("/v1").toString(), "gpt-4o-mini", "k", streaming = true).complete("s", "u"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun webLiveAudioEmitsSpeechStartBeforePartialAndAbandonsOnEmptyFinal() {
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        // M3: production recognizer emits Final("") for an empty VAD segment.
        assertEquals(SpeechEvent.Final(""), finalEventForRecognizedText("   "))
        val recognizer = object : DualStageRecognizer {
            override val speechDetected: Boolean = true
            private var calls = 0
            override fun acceptSamples(samples: FloatArray): List<SpeechEvent> {
                val index = calls++
                return when (index) {
                    0 -> listOf(SpeechEvent.SpeechStarted, SpeechEvent.Partial("允许"))
                    else -> listOf(finalEventForRecognizedText(""))
                }
            }
            override fun flush(): List<SpeechEvent> = emptyList()
            override fun cancelUtterance(): List<SpeechEvent> = emptyList()
            override fun close() = Unit
        }
        val session = WebLiveAudioSession(
            recognizerFactory = { recognizer },
            submitFinal = { LiveSubmitResult("confirmed", "ok") },
            emit = {},
            updatePartial = {},
            onSpeechStart = { events += "speechStart" },
            onUtteranceAbandoned = { events += "abandon" },
        )
        session.start()
        // First frame triggers SpeechStarted + Partial, second triggers empty Final.
        session.feedPcm16(ByteArray(64))
        session.feedPcm16(ByteArray(64))
        val deadline = System.currentTimeMillis() + 3_000
        while (events.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(listOf("speechStart", "abandon"), events.toList())
        session.close()
    }

    @Test
    fun toolsWithoutNameAreRejectedInsteadOfSkipped() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()
            val turn = ModelTurn("点击", "界面", null, null, 0, 0, 1, 1)
            val tools = AgentTools.specs

            // OpenAI stream: tool_calls delta has id/args but no function name.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"arguments\":\"{\\\"snapshotId\\\":\\\"A1\\\",\\\"elementId\\\":1}\"}}]}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n",
                ),
            )
            val openAi = OpenAiCompatibleProvider(client, server.url("/v1").toString(), "gpt-4o-mini", "k", streaming = true)
            assertTrue(
                runCatching { openAi.decide("sys", turn, tools) }.exceptionOrNull() is ModelStreamException,
            )

            // Anthropic stream: tool_use block without name.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(
                    "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t1\",\"input\":{}}}\n\n" +
                        "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"}}\n\n",
                ),
            )
            val anthropic = AnthropicProvider(client, server.url("/").toString(), "claude-sonnet-4", "k", streaming = true)
            assertTrue(
                runCatching { anthropic.decide("sys", turn, tools) }.exceptionOrNull() is ModelStreamException,
            )

            // Gemini stream: functionCall without name.
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"args\":{}}}]},\"finishReason\":\"STOP\"}]}\n\n",
                ),
            )
            val gemini = GeminiProvider(client, server.url("/").toString(), "gemini-2.0-flash", "k", streaming = true)
            assertTrue(
                runCatching { gemini.decide("sys", turn, tools) }.exceptionOrNull() is ModelStreamException,
            )
        } finally {
            server.shutdown()
        }
    }

    // ------------------------------------------------------------------
    // H15/H23: web confirm routing, live text pre-route, no side effects
    // ------------------------------------------------------------------

    @Test
    fun webConfirmEndpointOnlyResolvesPendingConfirmationAndNeverSubmitsOrStops() = runBlocking {
        val manager = ConfirmationManager()
        val request = ConfirmationRequest(
            title = "确认", targetApp = "App", action = "发送", objectText = "hi",
            riskLabel = "发送", riskNote = "note", timeoutMs = 5_000,
        )
        // No pending: reject even for exact phrase or stop words.
        assertEquals("rejected", WebConfirmRouter.confirm(manager, "允许", "ci-1").action)
        assertEquals("rejected", WebConfirmRouter.confirm(manager, "终止操作", "ci-1").action)

        val waiter = async(Dispatchers.Default) { manager.request(request) }
        val pending = withTimeout(2_000) { manager.pending.first { it != null } }!!
        // Stop phrase through /api/confirm is not a valid confirmation and must not cancel the request.
        assertEquals("rejected", WebConfirmRouter.confirm(manager, "终止操作", pending.instanceId).action)
        // Missing/wrong instance and non-phrase are rejected without resolving the request.
        assertEquals("rejected", WebConfirmRouter.confirm(manager, "允许", null).action)
        assertEquals("rejected", WebConfirmRouter.confirm(manager, "允许", "wrong-instance").action)
        assertEquals("rejected", WebConfirmRouter.confirm(manager, "打开设置", pending.instanceId).action)
        assertTrue(manager.hasPending())
        // Correct phrase + instance resolves via WEB_API.
        val confirmed = WebConfirmRouter.confirm(manager, "允许", pending.instanceId)
        assertEquals("confirmed", confirmed.action)
        assertEquals(ConfirmationChoice.APPROVED, withTimeout(2_000) { waiter.await() })
        assertFalse(manager.hasPending())
        // Replaying the old instance is rejected after completion.
        assertEquals("rejected", WebConfirmRouter.confirm(manager, "允许", pending.instanceId).action)

        // Phone-only (Live) confirmations cannot be approved through the web router.
        val manager2 = ConfirmationManager()
        val liveRequest = ConfirmationRequest(
            title = "Live", targetApp = "App", action = "点击", objectText = "o",
            riskLabel = "发送", riskNote = "n", timeoutMs = 5_000,
            source = ConfirmationSource.LIVE_REALTIME, requestId = "c1", sessionId = "live-1",
            allowedChannels = ConfirmationRequest.PHONE_ONLY_CHANNELS,
        )
        val waiter2 = async(Dispatchers.Default) { manager2.request(liveRequest) }
        val pending2 = withTimeout(2_000) { manager2.pending.first { it != null } }!!
        assertEquals("rejected", WebConfirmRouter.confirm(manager2, "允许", pending2.instanceId).action)
        assertTrue(manager2.hasPending())
        assertTrue(manager2.approve(dev.droidcue.app.task.ConfirmationChannel.OVERLAY_BUTTON, pending2.instanceId))
        assertEquals(ConfirmationChoice.APPROVED, withTimeout(2_000) { waiter2.await() })
    }

    @Test
    fun webLiveTextPolicyKeepsStopWordsPriorityOverConfirmationBinding() {
        assertEquals(WebLiveTextPreRoute.StopCommand, WebLiveTextPolicy.preRoute("终止操作", hasPending = true, confirmInstanceId = null))
        assertEquals(WebLiveTextPreRoute.StopCommand, WebLiveTextPolicy.preRoute("停止操作", hasPending = false, confirmInstanceId = null))
        assertEquals(WebLiveTextPreRoute.InstanceMissing, WebLiveTextPolicy.preRoute("允许", hasPending = true, confirmInstanceId = null))
        assertEquals(WebLiveTextPreRoute.WaitingForConfirmation, WebLiveTextPolicy.preRoute("打开设置", hasPending = true, confirmInstanceId = "ci-1"))
        assertEquals(
            WebLiveTextPreRoute.Confirmation(dev.droidcue.app.task.ConfirmationPhraseAction.APPROVE, "ci-1"),
            WebLiveTextPolicy.preRoute("允许", hasPending = true, confirmInstanceId = "ci-1"),
        )
        assertEquals(WebLiveTextPreRoute.Instruction, WebLiveTextPolicy.preRoute("打开设置", hasPending = false, confirmInstanceId = null))
        // H12: any request carrying a confirmation instance is confirmation-only; no pending or
        // non-confirmation text is rejected instead of stopping/starting an ordinary instruction.
        assertEquals(
            WebLiveTextPreRoute.WaitingForConfirmation,
            WebLiveTextPolicy.preRoute("终止操作", hasPending = true, confirmInstanceId = "ci-1"),
        )
        assertEquals(
            WebLiveTextPreRoute.InstanceMissing,
            WebLiveTextPolicy.preRoute("打开设置", hasPending = false, confirmInstanceId = "ci-1"),
        )
        assertEquals(
            WebLiveTextPreRoute.InstanceMissing,
            WebLiveTextPolicy.preRoute("终止操作", hasPending = false, confirmInstanceId = "ci-1"),
        )
        assertEquals(
            WebLiveTextPreRoute.InstanceMissing,
            WebLiveTextPolicy.preRoute("允许", hasPending = false, confirmInstanceId = "ci-1"),
        )
        assertEquals(
            WebLiveTextPreRoute.WaitingForConfirmation,
            WebLiveTextPolicy.preRoute("打开设置", hasPending = true, confirmInstanceId = null),
        )
    }

    // ------------------------------------------------------------------
    // H16/H17/H19/H20/M22/M25/M29: Live coordination / delivery / takeover
    // ------------------------------------------------------------------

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
        clickable: Boolean = true,
    ) = RealtimeToolElement(
        id = id, label = label, checkable = checkable, checked = checked,
        source = "tree", bounds = dev.droidcue.app.realtime.LiveBounds(left, top, right, bottom),
        clickable = clickable, className = "Button", text = text,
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

    @Test
    fun oldGenerationWorkerCannotCompleteOrCancelNewConnectionCalls() {
        val coordinator = LiveCallCoordinator()
        coordinator.startSession()
        val session = coordinator.currentSessionGeneration()
        val oldConnection = coordinator.currentConnectionGeneration()
        val oldBatch = coordinator.tryEnqueue(
            listOf(RealtimeToolCall("same-id", "tap", buildJsonObject { })),
            session, oldConnection,
        ) as LiveCallCoordinator.EnqueueResult.Accepted
        val newConnection = coordinator.openConnection(session)
        assertTrue(
            coordinator.tryEnqueue(
                listOf(RealtimeToolCall("same-id", "tap", buildJsonObject { })),
                session, newConnection,
            ) is LiveCallCoordinator.EnqueueResult.Accepted,
        )
        // Old worker completion/cancellation must not touch the new connection's active id.
        assertFalse(coordinator.completeCall(oldBatch.batch.sessionGeneration, oldConnection, "same-id"))
        assertFalse(coordinator.completeBatch(oldBatch.batch.sessionGeneration, oldConnection, listOf("same-id")))
        assertTrue(coordinator.cancel(listOf("same-id"), session, oldConnection).isEmpty())
        assertFalse(coordinator.isCallCancelled("same-id"))
        assertEquals(1, coordinator.activeCallCount())
        // New generation completion works and moves to history.
        assertTrue(coordinator.completeCall(session, newConnection, "same-id"))
        assertEquals(0, coordinator.activeCallCount())
        assertFalse(
            coordinator.tryEnqueue(
                listOf(RealtimeToolCall("same-id", "tap", buildJsonObject { })),
                session, newConnection,
            ) is LiveCallCoordinator.EnqueueResult.Accepted,
        )
    }

    @Test
    fun queueFullRollbackReleasesActiveBudgetAndInvalidIdentifiersAreRejected() {
        val coordinator = LiveCallCoordinator()
        coordinator.startSession()
        val session = coordinator.currentSessionGeneration()
        val connection = coordinator.currentConnectionGeneration()
        assertTrue(
            coordinator.tryEnqueue(
                listOf(RealtimeToolCall("c1", "tap", buildJsonObject { })),
                session, connection,
            ) is LiveCallCoordinator.EnqueueResult.Accepted,
        )
        assertEquals(1, coordinator.activeCallCount())
        assertEquals(1, coordinator.rollbackEnqueue(session, connection, listOf("c1")))
        assertEquals(0, coordinator.activeCallCount())
        // The rolled-back id can be retried later.
        assertTrue(
            coordinator.tryEnqueue(
                listOf(RealtimeToolCall("c1", "tap", buildJsonObject { })),
                session, connection,
            ) is LiveCallCoordinator.EnqueueResult.Accepted,
        )
        // Oversized call id/name is rejected instead of exhausting budgets.
        val tooLong = RealtimeToolCall("x".repeat(LiveCallCoordinator.MAX_CALL_ID_CHARS + 1), "tap", buildJsonObject { })
        val rejected = coordinator.tryEnqueue(listOf(tooLong), session, connection)
        assertTrue(rejected is LiveCallCoordinator.EnqueueResult.Rejected)
        assertEquals("invalid_identifier", (rejected as LiveCallCoordinator.EnqueueResult.Rejected).reason)
        // Old generation rollback is a no-op.
        val newConn = coordinator.openConnection(session)
        assertEquals(0, coordinator.rollbackEnqueue(session, connection, listOf("c1")))
        assertTrue(coordinator.isCurrent(session, newConn))
    }

    @Test
    fun deliveryTrackerKeepsQueuedReceiptUncertainWithoutExplicitAcknowledgement() {
        val tracker = LiveDeliveryTracker()
        tracker.registerDispatched("call-1")
        tracker.markQueued(listOf("call-1"))
        assertEquals(1, tracker.pendingCount())
        assertEquals(1, tracker.queuedCount())
        assertFalse(tracker.uncertain)
        // H3: no "inbound noise clears pending" API exists; only explicit call-correlated ack clears.
        tracker.markDelivered(listOf("call-1"))
        assertEquals(0, tracker.pendingCount())
        assertEquals(0, tracker.queuedCount())
        assertFalse(tracker.uncertain)

        tracker.registerDispatched("call-2")
        tracker.markQueued(listOf("call-2"))
        assertTrue("queued-but-unconfirmed receipt lost on disconnect must be uncertain", tracker.onConnectionLost())
        assertTrue(tracker.uncertain)
        tracker.reset()
        assertFalse(tracker.uncertain)
    }

    @Test
    fun batchReceiptsUseNewestObservationWhileSnapshotIdValidationStaysOnBatchSnapshot() = runBlocking {
        val snapA = liveSnapshot(snapshotId = "A1", fingerprint = "fpA")
        val snapB = liveSnapshot(snapshotId = "B1", fingerprint = "fpB")
        val baseCtx = LiveToolContext(settings = settingsAllOn, snapshot = snapA, sessionId = "live-1")
        val tracker = LiveBatchTracker(selfPackage = "com.x177plus.droidcue")
        val freshOutcome = LiveToolOutcome(
            callId = "c1", name = "tap", ok = true, status = LiveToolOutcome.STATUS_OK, message = "已点击",
            screenSummary = snapB.summary, screenSnapshot = snapB, freshObservation = true,
        )
        assertEquals("B1", tracker.observe(freshOutcome).freshSnapshot?.snapshotId)
        val nextCtx = tracker.contextFor(baseCtx, "tap")
        assertEquals("A1", nextCtx.snapshot?.snapshotId)
        assertEquals("B1", nextCtx.receiptSnapshot?.snapshotId)

        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = dev.droidcue.app.realtime.LiveActionExecutor { _, _, _ ->
                error("must not execute invalid call")
            },
        )
        val outcome = bridge.handle(
            RealtimeToolCall("c2", "tap", buildJsonObject { put("elementId", 0) }),
            nextCtx,
        )
        assertEquals(LiveToolOutcome.STATUS_SNAPSHOT_STALE, outcome.status)
        // Receipt shows the newest safe observation B even though validation compared against A.
        assertEquals("B1", outcome.screenSnapshot?.snapshotId)
        assertEquals(snapB.summary, outcome.screenSummary)
    }

    @Test
    fun takeoverStaysPausedOnUnknownPackagesAndBlocksToolDispatch() {
        val state = LiveTakeOverState()
        state.begin("com.example.app", now = 0L)
        // Unknown package with no chooser evidence: fail closed (stays paused).
        assertTrue(state.observe("com.unknown.oem.picker", listOf("com.unknown.oem.picker"), chooserUiHint = false, now = 100L))
        assertTrue(state.observe("com.unknown.oem.picker", listOf("com.unknown.oem.picker"), chooserUiHint = false, now = 300L))
        assertTrue(state.active)
        // H5-06: source app with no chooser ever seen cannot release merely by grace timeout.
        assertTrue(state.observe("com.example.app", listOf("com.example.app"), chooserUiHint = false, now = 4_000L, windowReadOk = true))
        assertTrue(state.active)
        // Explicit user release is authoritative.
        assertFalse(state.observe("com.example.app", listOf("com.example.app"), chooserUiHint = false, now = 4_001L, windowReadOk = true, explicitRelease = true))
        assertFalse(state.active)
        assertTrue(LiveTakeOverPolicy.blocksToolDispatch(takeOverActive = true))
        assertFalse(LiveTakeOverPolicy.blocksToolDispatch(takeOverActive = false))
    }

    @Test
    fun foregroundReadyAndConnectionGenerationsGateLiveExecution() {
        assertFalse(LiveExecutionGatePolicy.toolsAllowed(LiveSessionStatus.ACTIVE, foregroundReady = false, sessionCleaned = false))
        assertFalse(LiveExecutionGatePolicy.toolsAllowed(LiveSessionStatus.CONNECTING, foregroundReady = true, sessionCleaned = false))
        assertFalse(LiveExecutionGatePolicy.toolsAllowed(LiveSessionStatus.ACTIVE, foregroundReady = true, sessionCleaned = true))
        assertFalse(LiveExecutionGatePolicy.toolsAllowed(LiveSessionStatus.ACTIVE, foregroundReady = true, sessionCleaned = false, connectionCurrent = false))
        assertTrue(LiveExecutionGatePolicy.toolsAllowed(LiveSessionStatus.ACTIVE, foregroundReady = true, sessionCleaned = false))
    }

    @Test
    fun audioBudgetMatchesProtocolChunkAndProtocolLimitsIdentifiers() {
        // Default player budget accepts the largest chunk the protocol decoder accepts.
        val budget = AudioQueueBudget()
        assertTrue(budget.tryReserve(GeminiLiveProtocol.MAX_AUDIO_CHUNK_BYTES))
        assertFalse(budget.tryReserve(GeminiLiveProtocol.MAX_AUDIO_CHUNK_BYTES + 2))
        // Oversized tool id is rejected as malformed.
        val longId = "c".repeat(GeminiLiveProtocol.MAX_TOOL_ID_CHARS + 1)
        val longIdMsg = """{"toolCall":{"functionCalls":[{"id":"$longId","name":"tap","args":{}}]}}"""
        assertTrue(GeminiLiveProtocol.parseServerMessage(longIdMsg) is GeminiLiveServerEvent.Malformed)
        // M6: an oversized/invalid cancellation id rejects the whole cancellation batch.
        val longCancel = "c".repeat(GeminiLiveProtocol.MAX_CANCEL_ID_CHARS + 1)
        val cancelEvent = GeminiLiveProtocol.parseServerMessage(
            """{"toolCallCancellation":{"ids":["$longCancel","ok"]}}""",
        )
        assertTrue(cancelEvent is GeminiLiveServerEvent.Malformed)
        // A fully valid cancellation batch is parsed intact.
        val okCancel = GeminiLiveProtocol.parseServerMessage(
            """{"toolCallCancellation":{"ids":["c1","c2"]}}""",
        )
        assertTrue(okCancel is GeminiLiveServerEvent.ToolCallCancellation)
        assertEquals(listOf("c1", "c2"), (okCancel as GeminiLiveServerEvent.ToolCallCancellation).ids)
        // Batch total args budget is enforced (each under per-call limit, batch exceeds total).
        val pad = "a".repeat(20_000)
        val calls = (0 until 16).joinToString(",") {
            """{"id":"c$it","name":"type","args":{"snapshotId":"A1","elementId":1,"text":"$pad"}}"""
        }
        assertTrue(
            GeminiLiveProtocol.parseServerMessage("""{"toolCall":{"functionCalls":[$calls]}}""")
                is GeminiLiveServerEvent.Malformed,
        )
    }

    // ------------------------------------------------------------------
    // M26/M27/M28/M31/M32: confirmation versions, identity, notifications, gate
    // ------------------------------------------------------------------

    @Test
    fun confirmationStateVersionIsMonotonicAndInstanceIdsAreUnpredictableAcrossManagers() = runBlocking {
        val manager = ConfirmationManager()
        val v0 = manager.stateVersion()
        val request = ConfirmationRequest(
            title = "t", targetApp = "app", action = "a", objectText = "o",
            riskLabel = "r", riskNote = "n", timeoutMs = 5_000,
        )
        val waiter = async(Dispatchers.Default) { manager.request(request) }
        val pending = withTimeout(2_000) { manager.pending.first { it != null } }!!
        val v1 = manager.stateVersion()
        assertTrue(v1 > v0)
        assertTrue(pending.instanceId.startsWith("ci-"))
        assertTrue(manager.approve(instanceId = pending.instanceId))
        withTimeout(2_000) { waiter.await() }
        val v2 = manager.stateVersion()
        assertTrue(v2 > v1)

        val other = ConfirmationManager()
        val waiter2 = async(Dispatchers.Default) { other.request(request) }
        val pending2 = withTimeout(2_000) { other.pending.first { it != null } }!!
        assertNotEquals(pending.instanceId, pending2.instanceId)
        other.cancelPending()
        withTimeout(2_000) { waiter2.await() }
        // A pending request bumped by cancelRequest/cancelWhere also advances version.
        val beforeCancel = other.stateVersion()
        other.cancelPending()
        assertTrue(other.stateVersion() >= beforeCancel)
    }

    @Test
    fun notificationPendingIntentIdentityIsUniquePerRealtimeSession() {
        val a = NotificationHelper.stopIntentIdentity(dev.droidcue.app.service.ControlReceiver.ACTION_STOP_REALTIME, "live-1")
        val b = NotificationHelper.stopIntentIdentity(dev.droidcue.app.service.ControlReceiver.ACTION_STOP_REALTIME, "live-2")
        assertNotEquals(a, b)
        assertEquals(a, NotificationHelper.stopIntentIdentity(dev.droidcue.app.service.ControlReceiver.ACTION_STOP_REALTIME, "live-1"))
    }

    @Test
    fun executionGateStartupRollbackIsOwnerCheckedAndIdempotent() {
        val gate = ExecutionGate()
        assertTrue(gate.tryAcquire("task:1"))
        val failure = runCatching {
            gate.runOwned("task:1") { throw IllegalStateException("db failed") }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse(gate.isHeld())
        // A different owner can never release someone else's gate.
        assertTrue(gate.tryAcquire("run:2"))
        gate.release("task:1")
        assertTrue(gate.isHeld())
        gate.release("run:2")
        gate.release("run:2")
        assertFalse(gate.isHeld())
    }

    // ------------------------------------------------------------------
    // M13 / H13: local tool args include snapshotId and pass shared validation
    // ------------------------------------------------------------------

    @Test
    fun localSwipeAndPressKeyCallsCarrySnapshotIdAndPassExecutionSchema() {
        val specs = AgentTools.specs
        val swipeArgs = AgentToolArgs.swipe("A1", 100.0, 800.0, 100.0, 200.0, 280)
        assertNull(
            ToolArgumentValidator.validateSpec(specs.first { it.name == "swipe" }, swipeArgs),
        )
        val pressArgs = AgentToolArgs.pressKey("A1", "back")
        assertNull(
            ToolArgumentValidator.validateSpec(specs.first { it.name == "press_key" }, pressArgs),
        )
        // Missing snapshotId would have failed before this fix.
        assertNotNull(
            ToolArgumentValidator.validateSpec(
                specs.first { it.name == "press_key" },
                buildJsonObject { put("key", "back") },
            ),
        )
        val nav = AgentToolArgs.navigationSnapshot("com.example.app", secureBlocked = false, secureProbed = true)
        assertTrue(nav.elements.isEmpty())
        assertEquals("com.example.app", nav.packageName)
    }

    // ------------------------------------------------------------------
    // H23/M18/M23: voice utterance boundaries and dictation terminal states
    // ------------------------------------------------------------------

    @Test
    fun voiceConfirmationBindingHandlesAbandonAndVadSpeechStartEvents() {
        val binding = VoiceConfirmationBinding()
        val a = VoiceConfirmationBinding.Binding("ci-a", "req-a", "s")
        val b = VoiceConfirmationBinding.Binding("ci-b", "req-b", "s")
        // Speech start captures A; recognizer restart abandons it; next speech captures B.
        binding.beginLiveUtterance(a)
        binding.onLivePartial(b)
        assertEquals(a, binding.consumeLiveFinal())
        binding.beginLiveUtterance(a)
        binding.clearLive()
        binding.beginLiveUtterance(b)
        assertEquals(b, binding.consumeLiveFinal())

        // M3: production segment terminal events (including empty abandon) follow the same
        // contract consumed by phone/web binding holders.
        assertEquals(SpeechEvent.Final(""), finalEventForRecognizedText(""))
        assertEquals(SpeechEvent.Final("允许"), finalEventForRecognizedText("  允许 "))
        assertEquals(SpeechEvent.Final(""), finalEventForRecognizedText(" \t\n "))
        assertFalse(finalEventForRecognizedText("") is SpeechEvent.SpeechStarted)
    }

    @Test
    fun workflowRetryGateStopsUnknownAndSideEffectFailuresButAllowsFirstMissFallback() {
        val notFound = ActionResult.Failure("目标元素不存在", notFound = true)
        assertTrue(WorkflowRetryPolicy.mayFallbackToCoordinateOrOcr(notFound))
        assertFalse(WorkflowRetryPolicy.shouldStopAfterFailure(notFound))
        val ambiguous = ActionResult.Failure("snapshot_stale：目标元素无法唯一确定", stale = true)
        assertFalse(WorkflowRetryPolicy.mayFallbackToCoordinateOrOcr(ambiguous))
        val cancelled = ActionResult.Failure("取消", cancelled = true, notFound = true)
        assertFalse(WorkflowRetryPolicy.mayFallbackToCoordinateOrOcr(cancelled))
        val dispatched = ActionResult.Failure("postcheck_failed", dispatched = true)
        assertTrue(WorkflowRetryPolicy.shouldStopAfterFailure(dispatched))
        val unknown = ActionResult.Failure("手势结果未知", uncertain = true)
        assertTrue(WorkflowRetryPolicy.shouldStopAfterFailure(unknown))
        assertFalse(WorkflowRetryPolicy.mayFallbackToCoordinateOrOcr(unknown))
    }

    @Test
    fun clearPolicyRequiresActualEmptyReadback() {
        assertTrue(InputActionPolicy.clearSucceeded(""))
        // H14: whitespace is content, not an already-cleared field.
        assertFalse(InputActionPolicy.clearSucceeded("  "))
        assertFalse(InputActionPolicy.clearSucceeded("残留"))
    }
}
