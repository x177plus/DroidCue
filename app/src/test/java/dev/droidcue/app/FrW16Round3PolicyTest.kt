package dev.droidcue.app

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.InputActionPolicy
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.VisibleTextMatcher
import dev.droidcue.app.agent.WORKFLOW_AI_REPAIR_MODEL_TURN_TIMEOUT_MS
import dev.droidcue.app.agent.WorkflowRepairActionFact
import dev.droidcue.app.agent.WorkflowRepairCallbacks
import dev.droidcue.app.agent.WorkflowRepairCapture
import dev.droidcue.app.agent.WorkflowRepairHost
import dev.droidcue.app.agent.WorkflowRepairLoopController
import dev.droidcue.app.agent.WorkflowRepairOutcome
import dev.droidcue.app.agent.WorkflowRepairRequest
import dev.droidcue.app.agent.WorkflowRepairTargetPolicy
import dev.droidcue.app.agent.WorkflowRepairVerification
import dev.droidcue.app.agent.WorkflowRepairVerifyContext
import dev.droidcue.app.agent.repairModelTurnTimeoutMs
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.ManualRepeatSpec
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.perception.RecognizedText
import dev.droidcue.app.perception.SnapshotOcrEnricher
import dev.droidcue.app.perception.TextRecognizer
import dev.droidcue.app.execution.ActionDispatchBoundary
import dev.droidcue.app.execution.ActionDispatchPolicy
import dev.droidcue.app.execution.AutomationTimingPolicy
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchConstraintPolicy
import dev.droidcue.app.execution.DispatchDecision
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.DispatchDenyResultPolicy
import dev.droidcue.app.execution.DispatchOutcomePolicy
import dev.droidcue.app.execution.DispatchPhase
import dev.droidcue.app.execution.GestureDispatchState
import dev.droidcue.app.execution.PointDispatchConstraint
import dev.droidcue.app.execution.SwipePathConstraint
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.FieldScanState
import dev.droidcue.app.safety.PointActionKind
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SwipePathPolicy
import dev.droidcue.app.safety.WorkflowRepairOriginalRisk
import dev.droidcue.app.task.ActiveTaskState
import dev.droidcue.app.task.AutomationFinalizeCoordinator
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.TaskAttentionHoldGate
import dev.droidcue.app.task.TaskInstanceBinding
import dev.droidcue.app.workflow.ActiveRunState
import dev.droidcue.app.workflow.AiRepairDraftBuilder
import dev.droidcue.app.workflow.AiRepairRecordCodec
import dev.droidcue.app.workflow.RepairableFailureKind
import dev.droidcue.app.workflow.WorkflowRepairVerifyPolicy
import dev.droidcue.app.workflow.WorkflowStepEditPolicy
import dev.droidcue.app.workflow.WorkflowTargetPolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * FR-W16 round-3 policy tests: B-03 final dispatch boundary, H-01 real hit identity, H-02 verifier
 * negatives, H-06 timing clipping, H-08 editor scroll target, H-10 finalize race, H-11 draft rules.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FrW16Round3PolicyTest {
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
    private fun element(
        id: Int,
        text: String = "",
        description: String = "",
        viewId: String = "",
        bounds: String = "10,10,90,90",
        className: String = "android.widget.TextView",
        clickable: Boolean = true,
        editable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        packageName: String = "com.android.settings",
        source: String = "tree",
    ): ScreenElement = ScreenElement(
        id = id,
        text = text,
        description = description,
        hint = "",
        viewId = viewId,
        className = className,
        bounds = bounds.split(",").map { it.toInt() }.let { Rect(it[0], it[1], it[2], it[3]) },
        clickable = clickable,
        longClickable = false,
        scrollable = false,
        editable = editable,
        checkable = checkable,
        checked = checked,
        enabled = true,
        packageName = packageName,
        source = source,
    )

    private fun snapshot(
        id: String = "s1",
        packageName: String = "com.android.settings",
        pageText: String = "",
        elements: List<ScreenElement> = emptyList(),
        fingerprint: String = "fp-$id",
        windowIdentity: String = "id=1|title=Main|class=MainActivity",
        screenshotBase64: String? = null,
        screenshotWidth: Int = 0,
        screenshotHeight: Int = 0,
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
        screenshotBase64 = screenshotBase64,
        screenshotWidth = screenshotWidth,
        screenshotHeight = screenshotHeight,
        windowIdentity = windowIdentity,
    )

    private fun request(
        step: WorkflowStep,
        originalRisk: WorkflowRepairOriginalRisk = WorkflowRepairOriginalRisk(),
    ): WorkflowRepairRequest = WorkflowRepairRequest(
        workflowName = "wf",
        workflowGoal = "wf",
        stepPath = "1",
        step = step,
        failureKind = RepairableFailureKind.SELECTOR_NOT_FOUND.wire,
        failureCode = "element_not_found",
        failureMessage = "目标缺失",
        maxActions = 6,
        maxDurationMs = 10_000,
        policy = WorkflowPolicy(aiFallback = true),
        originalRisk = originalRisk,
    )

    private fun actionFact(
        tool: String,
        args: JsonObject = buildJsonObject {
            put("snapshotId", "s2")
            put("elementId", 1)
        },
        packageName: String = "com.android.settings",
        inputTarget: ElementTargetSpec? = null,
        succeeded: Boolean = true,
        dispatched: Boolean = true,
        targetAuthorized: Boolean = true,
    ): WorkflowRepairActionFact = WorkflowRepairActionFact(
        tool = tool,
        succeeded = succeeded,
        dispatched = dispatched,
        packageName = packageName,
        args = args,
        targetAuthorized = targetAuthorized,
        inputTarget = inputTarget,
    )

    @Test
    fun h01CoordinateHitIdentityUsesRealObjectNotOriginalRiskText() {
        val original = WorkflowStep(
            id = "s1", type = "tap", label = "设置", packageName = "com.android.settings",
            target = Selector(text = "设置", resourceId = "settings_entry"),
        )
        val help = element(
            id = 1, text = "帮助", viewId = "help_btn", bounds = "400,400,600,600", clickable = true,
        )
        val wf = WorkflowDefinition(id = "wf_h01", name = "wf", steps = listOf(original), policy = WorkflowPolicy(aiFallback = true))
        val risk = WorkflowTargetPolicy.assessPointFallback(
            workflow = wf,
            step = original,
            snapshot = snapshot(elements = listOf(help), pageText = "设置 帮助"),
            liveElements = listOf(help),
            centerPx = 500f to 500f,
            settings = AppSettings(),
            targetPackage = "com.android.settings",
            safetyGate = SafetyGate(),
        )
        assertTrue("risk text still contains original intent for display", risk.riskText.contains("设置"))
        assertEquals("帮助", risk.hitIdentity?.text)
        assertFalse(
            "coordinate hit identity must not self-prove via original base risk text",
            WorkflowRepairTargetPolicy.matchesOriginalHit(original, risk.hitIdentity),
        )
        assertFalse(WorkflowRepairTargetPolicy.selectorMatchesOcrLabel(original.target, "设置 帮助"))
        assertTrue(WorkflowRepairTargetPolicy.selectorMatchesOcrLabel(original.target, "设置"))

        val same = element(
            id = 2, text = "设置", viewId = "settings_entry", bounds = "400,400,600,600", clickable = true,
        )
        val matched = WorkflowTargetPolicy.assessPointFallback(
            workflow = wf,
            step = original,
            snapshot = snapshot(elements = listOf(same), pageText = "设置"),
            liveElements = listOf(same),
            centerPx = 500f to 500f,
            settings = AppSettings(),
            targetPackage = "com.android.settings",
            safetyGate = SafetyGate(),
        )
        assertTrue(WorkflowRepairTargetPolicy.matchesOriginalHit(original, matched.hitIdentity))
    }

    @Test
    fun b03OverlaySettleMoves121stNodeIntoPointAndSwipePathAndBlocksGesture() = runBlocking {
        val fillers = (0 until 119).map { i ->
            element(id = i, text = "填充$i", bounds = "0,0,20,20", clickable = false)
        }
        // Point gesture: approved normal item at center; the 121st node (delete) moves over the point
        // during the overlay settle callback immediately before dispatchGesture.
        val normalPoint = element(id = 119, text = "普通列表项", bounds = "450,450,550,550", clickable = true)
        val hiddenDelete = element(id = 120, text = "删除", bounds = "0,0,20,20", clickable = true)
        val pointElements = fillers + listOf(normalPoint, hiddenDelete)
        val approved = listOf(ElementTargetResolver.specOf(normalPoint))
        val pointConstraint = PointDispatchConstraint(500f, 500f, approved, false, PointActionKind.TAP)
        assertTrue(
            DispatchConstraintPolicy.pointSatisfied(
                pointConstraint, WorkflowTargetPolicy.riskTargetsOf(pointElements), 1000, 1000,
            ) == true,
        )
        var livePoint = pointElements
        var pointGestures = 0
        var pointDispatches = 0
        val pointBoundary = ActionDispatchBoundary(
            state = {
                val ok = DispatchConstraintPolicy.pointSatisfied(
                    pointConstraint, WorkflowTargetPolicy.riskTargetsOf(livePoint), 1000, 1000,
                )
                DispatchCheckState(
                    activePackage = "com.android.settings",
                    windowPackages = listOf("com.android.settings"),
                    expectedPackage = "com.android.settings",
                    sensitiveState = FieldScanState.CLEAN,
                    pointConstraintOk = ok,
                )
            },
            suppressOverlay = { block ->
                livePoint = livePoint.map {
                    if (it.id == 120) it.copy(bounds = Rect(480, 480, 520, 520)) else it
                }
                block()
            },
            onDispatched = { pointDispatches++ },
        )
        val pointOutcome = pointBoundary.dispatchGestureWithAcceptance { onAccepted ->
            pointGestures++
            onAccepted()
            GestureDispatchState.COMPLETED
        }
        assertFalse(pointOutcome.dispatched)
        assertFalse(pointOutcome.gestureStarted)
        assertNotNull(pointOutcome.denied)
        assertEquals(0, pointGestures)
        assertEquals(0, pointDispatches)

        // Swipe/scroll path: the same late-moving 121st delete control intersects the 70%->30% path.
        val normalSwipe = element(id = 119, text = "列表内容", bounds = "0,450,1000,550", clickable = true)
        val swipeDelete = element(id = 120, text = "删除控件", bounds = "0,0,20,20", clickable = true)
        val swipeElements = fillers + listOf(normalSwipe, swipeDelete)
        val initialTargets = ActionRiskPolicy.resolveSwipeTargets(
            WorkflowTargetPolicy.riskTargetsOf(swipeElements),
            500.0, 700.0, 500.0, 300.0, 1000, 1000,
        )
        val expected = SwipePathPolicy.identities(initialTargets)
        assertTrue(expected.any { it.label.contains("列表内容") })
        val swipeConstraint = SwipePathConstraint(500f, 700f, 500f, 300f, expected, false)
        fun swipeLiveTargets(elements: List<ScreenElement>) = ActionRiskPolicy.resolveSwipeTargets(
            WorkflowTargetPolicy.riskTargetsOf(elements),
            500.0, 700.0, 500.0, 300.0, 1000, 1000,
        )
        assertTrue(
            DispatchConstraintPolicy.swipeSatisfied(swipeConstraint, swipeLiveTargets(swipeElements)) == true,
        )
        var liveSwipe = swipeElements
        var swipeGestures = 0
        val swipeBoundary = ActionDispatchBoundary(
            state = {
                val ok = DispatchConstraintPolicy.swipeSatisfied(
                    swipeConstraint, swipeLiveTargets(liveSwipe),
                )
                DispatchCheckState(
                    activePackage = "com.android.settings",
                    windowPackages = listOf("com.android.settings"),
                    expectedPackage = "com.android.settings",
                    sensitiveState = FieldScanState.CLEAN,
                    swipePathConstraintOk = ok,
                )
            },
            suppressOverlay = { block ->
                liveSwipe = liveSwipe.map {
                    if (it.id == 120) it.copy(bounds = Rect(480, 480, 520, 520)) else it
                }
                block()
            },
        )
        val swipeOutcome = swipeBoundary.dispatchGestureWithAcceptance { onAccepted ->
            swipeGestures++
            onAccepted()
            GestureDispatchState.COMPLETED
        }
        assertFalse(swipeOutcome.dispatched)
        assertNotNull(swipeOutcome.denied)
        assertEquals(0, swipeGestures)
    }

    @Test
    fun h06AutomationTimingClipsAllWaitsToRemainingAbsoluteBudget() {
        val deadline = 1_050L
        val now = 1_000L
        assertEquals(50L, AutomationTimingPolicy.remainingMs(deadline, now))
        assertEquals(50L, AutomationTimingPolicy.boundedDelayMs(350L, deadline, now))
        assertEquals(50L, AutomationTimingPolicy.boundedDelayMs(150L, deadline, now))
        assertEquals(50L, AutomationTimingPolicy.settleMs(70L, deadline, now))
        assertEquals(50L, AutomationTimingPolicy.gestureTimeoutMs(5_000L, deadline, now))
        assertTrue(AutomationTimingPolicy.expired(deadline, deadline))
        assertEquals(0L, AutomationTimingPolicy.boundedDelayMs(120L, deadline, deadline))
        assertEquals(0L, AutomationTimingPolicy.settleMs(70L, deadline, deadline))
        assertEquals(0L, AutomationTimingPolicy.gestureTimeoutMs(5_000L, deadline, deadline))
        // No deadline keeps the original requested waits.
        assertEquals(70L, AutomationTimingPolicy.settleMs(70L, null, now))
        assertEquals(3_500L, AutomationTimingPolicy.gestureTimeoutMs(1_000L, null, now))
        assertEquals(8_000L, AutomationTimingPolicy.gestureTimeoutMs(10_000L, null, now))
    }

    @Test
    fun h08ScrollEditorPolicyKeepsContainerUnlessExplicitlyCleared() {
        val initial = WorkflowStep(
            id = "s1", type = "scroll", label = "滚动列表", packageName = "com.android.settings",
            direction = "down", target = Selector(resourceId = "list_container"), waitAfterMs = 0,
        )
        val edited = WorkflowStepEditPolicy.buildEditedStep(
            initial = initial,
            type = "scroll",
            label = "改个标题",
            packageName = "com.android.settings",
            targetMode = 1,
            targetValue = "list_container",
            inputText = "",
            toggleValue = true,
            direction = "down",
            key = "back",
            precondText = "",
            expectText = "",
            timeoutSec = 5,
            retry = 2,
            waitBeforeMs = 0,
            waitAfterMs = 0,
        )
        assertEquals("改个标题", edited.label)
        assertEquals(Selector(resourceId = "list_container"), edited.target)
        val cleared = WorkflowStepEditPolicy.buildEditedStep(
            initial = initial,
            type = "scroll",
            label = "改个标题",
            packageName = "com.android.settings",
            targetMode = 1,
            targetValue = "",
            inputText = "",
            toggleValue = true,
            direction = "down",
            key = "back",
            precondText = "",
            expectText = "",
            timeoutSec = 5,
            retry = 2,
            waitBeforeMs = 0,
            waitAfterMs = 0,
        )
        assertEquals(null, cleared.target)
    }

    @Test
    fun h08EditorTitleOnlySaveKeepsCompoundScrollSelectorAndCheckedPrecondition() {
        val compound = Selector(
            text = "列表区",
            resourceId = "list_container",
            contentDescription = "可滚动列表",
            bounds = "0,100,1080,1800",
        )
        val checkedPrecondition = Feature(
            type = "checked",
            selector = Selector(
                text = "WLAN",
                resourceId = "sw_wlan",
                contentDescription = "WLAN 开关",
                bounds = "10,10,90,90",
            ),
        )
        val expect = Feature(
            type = "element_exists",
            selector = Selector(resourceId = "row_1", text = "配置项"),
        )
        val initial = WorkflowStep(
            id = "s_scroll", type = "scroll", label = "滚动列表", packageName = "com.android.settings",
            target = compound, precondition = checkedPrecondition, expect = expect,
            direction = "down", waitBeforeMs = 250, waitAfterMs = 750,
            timeoutMs = 5_000, retry = 2,
        )
        val edited = WorkflowStepEditPolicy.buildEditedStep(
            initial = initial,
            type = "scroll",
            label = "只改标题",
            packageName = "com.android.settings",
            targetMode = WorkflowStepEditPolicy.targetModeOf(compound),
            targetValue = WorkflowStepEditPolicy.targetValueOf(compound),
            inputText = "",
            toggleValue = true,
            direction = initial.direction ?: "down",
            key = "back",
            precondText = WorkflowStepEditPolicy.featureTextOf(checkedPrecondition),
            expectText = WorkflowStepEditPolicy.featureTextOf(expect),
            timeoutSec = WorkflowStepEditPolicy.timeoutSecOf(initial),
            retry = initial.retry,
            waitBeforeMs = initial.waitBeforeMs,
            waitAfterMs = initial.waitAfterMs,
        )
        assertEquals("只改标题", edited.label)
        assertEquals("compound selector must survive title-only save", compound, edited.target)
        assertEquals("checked precondition Feature + compound selector must survive", checkedPrecondition, edited.precondition)
        assertEquals("element_exists expect with selector must survive", expect, edited.expect)
        assertEquals("down", edited.direction)
        assertEquals(250L, edited.waitBeforeMs)
        assertEquals(750L, edited.waitAfterMs)
    }

    @Test
    fun h02VerifierRejectsFailureEvidenceSubstringWrongReceiverAndResidentFeature() = runBlocking {
        // ③ Failure/negative semantics cannot prove completion of the target action.
        val sendStep = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "send"),
        )
        val failureEvidence = WorkflowRepairVerifyPolicy.verify(
            sendStep,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot(id = "s2", pageText = "发送失败", fingerprint = "fp2"),
            "发送失败",
            explicitOnly = false,
            context = WorkflowRepairVerifyContext(
                request = request(sendStep),
                actions = listOf(actionFact("tap")),
                baselineSnapshot = snapshot(id = "s1", pageText = "首页", fingerprint = "fp1"),
            ),
        )
        assertFalse(failureEvidence.ok)
        assertTrue(failureEvidence.detail.contains("失败") || failureEvidence.detail.contains("无关"))

        // ③ Target substring (设置向导) cannot prove 设置.
        val settingsStep = WorkflowStep(
            id = "s1", type = "tap", label = "设置", packageName = "com.android.settings",
            target = Selector(text = "设置", resourceId = "settings_entry"),
        )
        val substringEvidence = WorkflowRepairVerifyPolicy.verify(
            settingsStep,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot(id = "s2", pageText = "设置向导", fingerprint = "fp2"),
            "设置",
            explicitOnly = false,
            context = WorkflowRepairVerifyContext(
                request = request(settingsStep),
                actions = listOf(actionFact("tap")),
                baselineSnapshot = snapshot(id = "s1", pageText = "首页", fingerprint = "fp1"),
            ),
        )
        assertFalse(substringEvidence.ok)
        assertTrue(substringEvidence.detail.contains("未找到"))

        // ④ Persistent feature + unrelated page change cannot prove the repair action worked.
        val expectStep = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "send"),
            expect = Feature(type = "visible_text", text = "已发送"),
        )
        val resident = WorkflowRepairVerifyPolicy.verify(
            expectStep,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot(id = "s2", pageText = "已发送\n加载中", fingerprint = "fp2"),
            null,
            explicitOnly = true,
            context = WorkflowRepairVerifyContext(
                request = request(expectStep),
                actions = listOf(actionFact("tap")),
                baselineSnapshot = snapshot(id = "s1", pageText = "已发送\n首页", fingerprint = "fp1"),
            ),
        )
        assertFalse(resident.ok)
        assertTrue(resident.detail.contains("已存在") || resident.detail.contains("未发生预期变化"))

        // Wrong package same label cannot pass.
        val wrongPackage = WorkflowRepairVerifyPolicy.verify(
            expectStep,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot(id = "s2", packageName = "com.example.other", pageText = "已发送", fingerprint = "fp2"),
            null,
            explicitOnly = true,
            context = WorkflowRepairVerifyContext(
                request = request(expectStep),
                actions = listOf(actionFact("tap", packageName = "com.example.other")),
                baselineSnapshot = snapshot(id = "s1", pageText = "首页", fingerprint = "fp1"),
            ),
        )
        assertFalse(wrongPackage.ok)
        assertTrue(wrongPackage.detail.contains("期望"))

        // H-05: an explicit security block always wins over stale/package/evidence checks.
        val securePriority = WorkflowRepairVerifyPolicy.verify(
            expectStep,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot(
                id = "s2", packageName = "com.example.other", pageText = "发送失败", fingerprint = "fp2",
            ).copy(secureBlocked = true, secureProbed = true),
            "发送失败",
            explicitOnly = false,
            context = WorkflowRepairVerifyContext(
                request = request(expectStep),
                actions = listOf(actionFact("tap", packageName = "com.example.other")),
                baselineSnapshot = snapshot(id = "s1", pageText = "首页", fingerprint = "fp1"),
            ),
        )
        assertFalse(securePriority.ok)
        assertEquals("secure_blocked", securePriority.blockedCode)

        // ① Input readback binds the original receiver only; another field containing the expected
        // text cannot satisfy a truncated target field.
        val typeStep = WorkflowStep(
            id = "s1", type = "type", label = "输入", packageName = "com.android.settings",
            target = Selector(text = "输入框", resourceId = "et_input"), text = "123456",
            expect = Feature(type = "visible_text", text = "完成"),
        )
        val receiverBefore = element(
            id = 1, text = "输入框", viewId = "et_input", bounds = "10,10,90,90",
            className = "android.widget.EditText", editable = true, packageName = "com.android.settings",
        )
        val receiverSpec = InputActionPolicy.inputIdentitySpec(
            ElementTargetResolver.specOf(receiverBefore.copy(windowIdentity = "id=1|title=Main|class=MainActivity")),
        )
        val typeArgs = buildJsonObject {
            put("snapshotId", "s2")
            put("elementId", 1)
            put("text", "123456")
        }
        val otherFullField = element(
            id = 2, text = "123456", viewId = "et_other", bounds = "10,200,90,290",
            className = "android.widget.EditText", editable = true, packageName = "com.android.settings",
        )
        val truncated = WorkflowRepairVerifyPolicy.verify(
            typeStep,
            RepairableFailureKind.POSTCHECK_FAILED,
            snapshot(
                id = "s2", pageText = "完成", fingerprint = "fp2",
                elements = listOf(
                    receiverBefore.copy(text = "1234"),
                    otherFullField,
                ),
            ),
            null,
            explicitOnly = true,
            context = WorkflowRepairVerifyContext(
                request = request(typeStep),
                actions = listOf(actionFact("type", args = typeArgs, inputTarget = receiverSpec)),
                baselineSnapshot = snapshot(id = "s1", pageText = "旧页", fingerprint = "fp1"),
            ),
        )
        assertFalse(truncated.ok)
        assertTrue(truncated.detail.contains("回读内容与原步骤文本不一致"))
        val readbackOk = WorkflowRepairVerifyPolicy.verify(
            typeStep,
            RepairableFailureKind.POSTCHECK_FAILED,
            snapshot(
                id = "s2", pageText = "完成", fingerprint = "fp2",
                elements = listOf(
                    receiverBefore.copy(text = "123456"),
                    otherFullField,
                ),
            ),
            null,
            explicitOnly = true,
            context = WorkflowRepairVerifyContext(
                request = request(typeStep),
                actions = listOf(actionFact("type", args = typeArgs, inputTarget = receiverSpec)),
                baselineSnapshot = snapshot(id = "s1", pageText = "旧页", fingerprint = "fp1"),
            ),
        )
        assertTrue(readbackOk.detail, readbackOk.ok)

        // Same package + same id + same bounds in ANOTHER window is a different receiver; a full
        // value in that other window cannot satisfy the original window's truncated field.
        val otherWindowFull = WorkflowRepairVerifyPolicy.verify(
            typeStep,
            RepairableFailureKind.POSTCHECK_FAILED,
            snapshot(
                id = "s3", pageText = "完成", fingerprint = "fp3",
                windowIdentity = "id=2|title=Other|class=FormActivity",
                elements = listOf(receiverBefore.copy(text = "123456")),
            ),
            null,
            explicitOnly = true,
            context = WorkflowRepairVerifyContext(
                request = request(typeStep),
                actions = listOf(actionFact("type", args = typeArgs, inputTarget = receiverSpec)),
                baselineSnapshot = snapshot(id = "s1", pageText = "旧页", fingerprint = "fp1"),
            ),
        )
        assertFalse("other window same id must not satisfy input readback", otherWindowFull.ok)
        assertTrue(otherWindowFull.detail.contains("窗口") || otherWindowFull.detail.contains("接收者"))

        // Leading/trailing whitespace strictness is covered through the PRODUCTION snapshot
        // collector in h02ProductionSnapshotCollectorPreservesRawInputTextForStrictVerification
        // (no hand-built whitespace ScreenElement bypassing normalization).
        assertEquals("production readback uses strict equality", false, InputActionPolicy.inputTextEquals(" 123456 ", "123456"))
        assertEquals(true, InputActionPolicy.inputTextEquals(" 123456 ", " 123456 "))

        // Two same-package same-id forms: compared receivers must still be identical specs.
        val formA = InputActionPolicy.inputIdentitySpec(
            ElementTargetResolver.specOf(
                receiverBefore.copy(windowIdentity = "id=1|title=FormA|class=FormActivity", formContext = "formA"),
            ),
        )
        val formB = InputActionPolicy.inputIdentitySpec(
            ElementTargetResolver.specOf(
                receiverBefore.copy(windowIdentity = "id=2|title=FormB|class=FormActivity", formContext = "formB"),
            ),
        )
        assertFalse(InputActionPolicy.inputReceiverMatches(formA, formB))
        assertTrue(InputActionPolicy.inputReceiverMatches(formA, formA.copy(text = "", initialText = "")))
    }

    private fun persistedAction(
        seq: Int,
        path: String,
        stepIndex: Int,
        tool: String,
        repairStep: WorkflowStep? = null,
        result: String = "success",
        repairActionDispatched: Boolean? = true,
        originalDispatched: Boolean = false,
        args: JsonObject = buildJsonObject { put("snapshotId", "s2"); put("elementId", 1) },
        error: String? = null,
    ): TaskStepData = TaskStepData(
        seq = seq,
        actor = "ai_repair",
        iterationPath = "$path.repair[$stepIndex]",
        actionJson = AiRepairRecordCodec.encodeAction(
            rawActionJson = buildJsonObject { put("tool", tool); put("args", args) }.toString(),
            recordedStep = repairStep,
            failedStepPath = path,
            triggerCode = RepairableFailureKind.SELECTOR_NOT_FOUND.wire,
            triggerMessage = "触发失败",
            stepIndex = stepIndex,
            toolFallback = tool,
            argsFallback = args,
            dispatched = originalDispatched,
            failureStage = if (originalDispatched) "post_dispatch_verify" else "pre_dispatch",
            repairActionDispatched = repairActionDispatched,
        ),
        actionSummary = "AI 修复动作",
        result = result,
        error = error,
        elapsedMs = 50,
    )

    private fun persistedVerify(seq: Int, path: String, elapsedMs: Long = 0): TaskStepData = TaskStepData(
        seq = seq,
        actor = "ai_repair",
        iterationPath = "$path.repair[verify]",
        actionJson = AiRepairRecordCodec.encodeVerification(
            failedStepPath = path,
            triggerCode = RepairableFailureKind.SELECTOR_NOT_FOUND.wire,
            triggerMessage = "触发失败",
            verification = "回读通过",
        ),
        actionSummary = "AI 修复完成校验",
        result = "success",
        postcheck = "回读通过",
        elapsedMs = elapsedMs,
    )

    @Test
    fun h11TimedOutWaitForChainCountsConsumedWindowAndRejectsUnreliableOrOverCap() {
        val original = WorkflowDefinition(
            id = "wf_wait_fail", name = "等待链", policy = WorkflowPolicy(aiFallback = true),
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "wait_for", label = "等待完成", packageName = "com.android.settings",
                    expect = Feature(type = "visible_text", text = "完成"), timeoutMs = 500,
                ),
            ),
        )
        fun waitStep(timeoutMs: Int, text: String = "完成") = WorkflowStep(
            type = "wait_for", label = "等待完成", packageName = "com.android.settings",
            expect = Feature(type = "visible_text", text = text), timeoutMs = timeoutMs.toLong(),
        )
        fun waitArgs(timeoutMs: Int, text: String = "完成") = buildJsonObject {
            put("snapshotId", "s1"); put("text", text); put("timeoutMs", timeoutMs)
        }
        val failed5000 = persistedAction(
            1, "1", 1, "wait_for", repairStep = waitStep(5000), result = "failed",
            repairActionDispatched = false, args = waitArgs(5000),
            error = "等待文本「完成」超时",
        )
        val ok1000 = persistedAction(
            2, "1", 2, "wait_for", repairStep = waitStep(1000), result = "success",
            repairActionDispatched = false, args = waitArgs(1000),
        )
        val chain = AiRepairDraftBuilder.build(original, listOf(failed5000, ok1000, persistedVerify(3, "1")))
        assertTrue(chain.error, chain.ok)
        assertEquals(7_500L, chain.workflow!!.steps.single().timeoutMs)

        val unprovableFailure = persistedAction(
            1, "1", 1, "wait_for", repairStep = waitStep(5000), result = "failed",
            repairActionDispatched = false, args = waitArgs(5000),
            error = "缺少要等待的文本",
        )
        val unreliable = AiRepairDraftBuilder.build(
            original, listOf(unprovableFailure, ok1000, persistedVerify(3, "1")),
        )
        assertFalse("unprovable wait failure must reject draft", unreliable.ok)

        val over60 = AiRepairDraftBuilder.build(
            original.copy(steps = listOf(original.steps[0].copy(timeoutMs = 60_000L))),
            listOf(failed5000, ok1000, persistedVerify(3, "1")),
        )
        assertFalse("consumed wait window over 60s must reject draft", over60.ok)

        val toggleOriginal = WorkflowDefinition(
            id = "wf_toggle_wait", name = "开关等待", policy = WorkflowPolicy(aiFallback = true),
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "set_toggle", label = "打开开关", packageName = "com.android.settings",
                    target = Selector(text = "WLAN"), value = true,
                    expect = Feature(type = "visible_text", text = "完成"), timeoutMs = 25_000L,
                ),
            ),
        )
        val postDispatchFailure = persistedAction(
            1, "1", 1, "wait_for", repairStep = waitStep(5000), result = "failed",
            repairActionDispatched = false, originalDispatched = true, args = waitArgs(5000),
            error = "等待文本「完成」超时",
        )
        val toggleOverCap = AiRepairDraftBuilder.build(
            toggleOriginal, listOf(postDispatchFailure, persistedVerify(2, "1")),
        )
        assertFalse("set_toggle readback cap 30s must reject wider draft", toggleOverCap.ok)

        // H-11 (round 8): a target-value set_toggle WITHOUT explicit expect also consumes
        // timeoutMs in expectChecked, so the complete window and 30s cap must apply there too.
        val toggleNoExpect = WorkflowDefinition(
            id = "wf_toggle_no_expect", name = "开关无 expect", policy = WorkflowPolicy(aiFallback = true),
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "set_toggle", label = "打开开关", packageName = "com.android.settings",
                    target = Selector(text = "WLAN"), value = true, timeoutMs = 1_000L, waitAfterMs = 0,
                ),
            ),
        )
        val wait500a = persistedAction(
            1, "1", 1, "wait", repairStep = null, result = "success",
            repairActionDispatched = false, originalDispatched = true,
            args = buildJsonObject { put("ms", 500) },
        )
        val wait500b = persistedAction(
            2, "1", 2, "wait", repairStep = null, result = "success",
            repairActionDispatched = false, originalDispatched = true,
            args = buildJsonObject { put("ms", 500) },
        )
        val toggleNoExpectDraft = AiRepairDraftBuilder.build(
            toggleNoExpect, listOf(wait500a, wait500b, persistedVerify(3, "1", elapsedMs = 2_750L)),
        )
        assertTrue(toggleNoExpectDraft.error, toggleNoExpectDraft.ok)
        assertEquals(4_750L, toggleNoExpectDraft.workflow!!.steps.single().timeoutMs)
        assertEquals(0L, toggleNoExpectDraft.workflow!!.steps.single().waitAfterMs)
        val toggleNoExpectOverCap = AiRepairDraftBuilder.build(
            toggleNoExpect.copy(steps = listOf(toggleNoExpect.steps[0].copy(timeoutMs = 25_000L))),
            listOf(
                persistedAction(
                    1, "1", 1, "wait", repairStep = null, result = "success",
                    repairActionDispatched = false, originalDispatched = true,
                    args = buildJsonObject { put("ms", 5000) },
                ),
                persistedVerify(2, "1"),
            ),
        )
        assertFalse("no-expect set_toggle 30s cap must reject wider draft", toggleNoExpectOverCap.ok)

        // H-11: repair[verify].elapsedMs carries host-side postcondition polling time that the
        // fixed/wait_for action sum does not include; it is a conservative lower bound.
        val hostPolled = AiRepairDraftBuilder.build(
            original, listOf(failed5000, ok1000, persistedVerify(3, "1", elapsedMs = 7_500L)),
        )
        assertTrue(hostPolled.error, hostPolled.ok)
        assertEquals(
            "original 500 + max(5000+1000, verified elapsed 7500) + margin 1000",
            9_000L,
            hostPolled.workflow!!.steps.single().timeoutMs,
        )
        val hostPollOverCap = AiRepairDraftBuilder.build(
            original, listOf(failed5000, ok1000, persistedVerify(3, "1", elapsedMs = 60_000L)),
        )
        assertFalse("host polling window over 60s must reject draft", hostPollOverCap.ok)
    }

    @Test
    fun h11DraftRestoresPreconditionAndConvertsPureWaitOrRejectsUnrepresentable() {
        val originalStep = WorkflowStep(
            id = "s1", type = "tap", label = "点击旧按钮", packageName = "com.android.settings",
            target = Selector(text = "旧按钮"),
            precondition = Feature(type = "visible_text", text = "登录页"),
            expect = Feature(type = "visible_text", text = "完成"),
            timeoutMs = 4_000,
        )
        val original = WorkflowDefinition(
            id = "wf_h11", name = "原流程", steps = listOf(originalStep),
            policy = WorkflowPolicy(aiFallback = true),
        )
        val tapStep = WorkflowStep(
            type = "tap", label = "点击确定", packageName = "com.android.settings",
            target = Selector(text = "确定", resourceId = "btn_ok", bounds = "10,10,90,90"),
        )
        val simple = AiRepairDraftBuilder.build(
            original,
            listOf(
                persistedAction(1, "1", 1, "tap", repairStep = tapStep),
                persistedVerify(2, "1"),
            ),
        )
        assertTrue(simple.error, simple.ok)
        val simpleStep = simple.workflow!!.steps.single()
        assertEquals(Feature(type = "visible_text", text = "登录页"), simpleStep.precondition)
        assertEquals(Feature(type = "visible_text", text = "完成"), simpleStep.expect)

        // A leading wait_for action with a different expect gets a dedicated precondition wait_for.
        val intermediateWait = WorkflowStep(
            type = "wait_for", label = "等中间结果", packageName = "com.android.settings",
            expect = Feature(type = "visible_text", text = "中间结果"), timeoutMs = 1_500,
        )
        val chained = AiRepairDraftBuilder.build(
            original,
            listOf(
                persistedAction(1, "1", 1, "wait_for", repairStep = intermediateWait, repairActionDispatched = false),
                persistedAction(2, "1", 2, "tap", repairStep = tapStep),
                persistedVerify(3, "1"),
            ),
        )
        assertTrue(chained.error, chained.ok)
        val chainSteps = chained.workflow!!.steps
        assertEquals(3, chainSteps.size)
        assertEquals("wait_for", chainSteps[0].type)
        assertEquals(Feature(type = "visible_text", text = "登录页"), chainSteps[0].expect)
        assertEquals("wait_for", chainSteps[1].type)
        assertEquals(Feature(type = "visible_text", text = "中间结果"), chainSteps[1].expect)
        assertEquals("tap", chainSteps[2].type)
        assertEquals(Feature(type = "visible_text", text = "完成"), chainSteps[2].expect)

        // Pure fixed wait after an already-dispatched action becomes Runner-consumed waitAfterMs.
        val tapNoExpect = originalStep.copy(
            expect = null, precondition = null, timeoutMs = 1_000, waitAfterMs = 0,
        )
        val waitOnlyOriginal = original.copy(steps = listOf(tapNoExpect))
        val waitArgs = buildJsonObject { put("ms", 1_000) }
        val pureWait = AiRepairDraftBuilder.build(
            waitOnlyOriginal,
            listOf(
                persistedAction(
                    1, "1", 1, "wait", repairStep = null, repairActionDispatched = false,
                    originalDispatched = true, args = waitArgs,
                ),
                persistedVerify(2, "1"),
            ),
        )
        assertTrue(pureWait.error, pureWait.ok)
        val adjusted = pureWait.workflow!!.steps.single()
        assertEquals("tap", adjusted.type)
        assertEquals(1_000L, adjusted.waitAfterMs)
        assertEquals(2_000L, adjusted.timeoutMs)

        // H-11 mixed pure-wait chain: original wait_for 500ms + repair wait(5000) + wait_for(1000)
        // must yield 500 + 5000 + 1000 + 1000 margin = 7500ms (old code dropped fixedWaitMs).
        val mixedOriginal = original.copy(
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "wait_for", label = "等待完成", packageName = "com.android.settings",
                    expect = Feature(type = "visible_text", text = "完成"), timeoutMs = 500,
                ),
            ),
        )
        val fixedWait5000 = persistedAction(
            1, "1", 1, "wait", repairStep = null, repairActionDispatched = false,
            args = buildJsonObject { put("ms", 5000) },
        )
        val waitFor1000 = persistedAction(
            2, "1", 2, "wait_for",
            repairStep = WorkflowStep(
                type = "wait_for", label = "等待完成", packageName = "com.android.settings",
                expect = Feature(type = "visible_text", text = "完成"), timeoutMs = 1_000,
            ),
            repairActionDispatched = false,
            args = buildJsonObject { put("text", "完成"); put("timeoutMs", 1_000) },
        )
        val mixed = AiRepairDraftBuilder.build(
            mixedOriginal,
            listOf(fixedWait5000, waitFor1000, persistedVerify(3, "1")),
        )
        assertTrue(mixed.error, mixed.ok)
        assertEquals(7_500L, mixed.workflow!!.steps.single().timeoutMs)
        val overCap = AiRepairDraftBuilder.build(
            mixedOriginal.copy(
                steps = listOf(mixedOriginal.steps[0].copy(timeoutMs = 60_000)),
            ),
            listOf(fixedWait5000, waitFor1000, persistedVerify(3, "1")),
        )
        assertFalse("window over 60s must be rejected", overCap.ok)
        assertTrue(overCap.error.orEmpty().contains("无法等价"))

        // Unrepresentable pure fixed wait on a wait_for step is rejected instead of returning a no-op draft.
        val waitForOriginal = original.copy(
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "wait_for", label = "等待", packageName = "com.android.settings",
                    expect = Feature(type = "visible_text", text = "结果"), timeoutMs = 2_000,
                ),
            ),
        )
        val rejected = AiRepairDraftBuilder.build(
            waitForOriginal,
            listOf(
                persistedAction(1, "1", 1, "wait", repairStep = null, repairActionDispatched = false, args = waitArgs),
                persistedVerify(2, "1"),
            ),
        )
        assertFalse(rejected.ok)
        assertTrue(rejected.error!!.contains("无法等价"))
    }

    @Test
    fun h11DraftSequenceRequiresVerifyLastSingleVerifyAndRealDispatchFact() {
        val original = WorkflowDefinition(
            id = "wf_seq", name = "序列", policy = WorkflowPolicy(aiFallback = true),
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "tap", label = "点击旧按钮", packageName = "com.android.settings",
                    target = Selector(text = "旧按钮"),
                ),
            ),
        )
        val repair = WorkflowStep(
            type = "tap", label = "点击确定", packageName = "com.android.settings",
            target = Selector(text = "确定", resourceId = "btn_ok", bounds = "10,10,90,90"),
        )
        val actionAfterVerify = AiRepairDraftBuilder.build(
            original,
            listOf(
                persistedAction(1, "1", 1, "tap", repairStep = repair),
                persistedVerify(2, "1"),
                persistedAction(3, "1", 2, "tap", repairStep = repair),
            ),
        )
        assertFalse(actionAfterVerify.ok)
        assertTrue(actionAfterVerify.error!!.contains("verify"))
        val multipleVerify = AiRepairDraftBuilder.build(
            original,
            listOf(
                persistedAction(1, "1", 1, "tap", repairStep = repair),
                persistedVerify(2, "1"),
                persistedVerify(3, "1"),
            ),
        )
        assertFalse(multipleVerify.ok)
        assertTrue(multipleVerify.error!!.contains("多个完成校验"))
        val missingDispatch = AiRepairDraftBuilder.build(
            original,
            listOf(
                persistedAction(1, "1", 1, "tap", repairStep = repair, repairActionDispatched = false),
                persistedVerify(2, "1"),
            ),
        )
        assertFalse(missingDispatch.ok)
        assertTrue(missingDispatch.error!!.contains("真实派发事实"))
    }

    @Test
    fun h01MixedFieldsCandidateCountAndHitIdentityUseTheSameRule() = runBlocking {
        val original = WorkflowStep(
            id = "s1", type = "tap", label = "确定", packageName = "com.android.settings",
            target = Selector(contentDescription = "确定", resourceId = "btn_ok", bounds = "100,900,300,950"),
        )
        val rowDesc = element(
            id = 1, text = "", description = "确定", viewId = "btn_ok", bounds = "100,100,300,200", clickable = true,
        )
        val rowText = element(
            id = 2, text = "确定", description = "", viewId = "btn_ok", bounds = "100,500,300,600", clickable = true,
        )
        val elements = listOf(rowDesc, rowText)
        assertEquals(2, WorkflowTargetPolicy.semanticCandidateCount(original.target, elements))
        assertFalse(WorkflowTargetPolicy.isSemanticHitUnique(original.target, elements))
        val wf = WorkflowDefinition(id = "wf_mixed", name = "wf", steps = listOf(original), policy = WorkflowPolicy(aiFallback = true))
        val risk = WorkflowTargetPolicy.assessPointFallback(
            workflow = wf,
            step = original,
            snapshot = snapshot(elements = elements, pageText = "确定"),
            liveElements = elements,
            centerPx = 200f to 550f,
            settings = AppSettings(),
            targetPackage = "com.android.settings",
            safetyGate = SafetyGate(),
        )
        assertEquals("确定", risk.hitIdentity?.text)
        assertEquals(false, risk.hitIdentity?.unique)
        assertFalse(WorkflowRepairTargetPolicy.matchesOriginalHit(original, risk.hitIdentity))
    }

    @Test
    fun h02SuccessSemanticsRejectNegationsAndAcceptRealPositives() = runBlocking {
        assertFalse(VisibleTextMatcher.contains("发送不成功", "成功"))
        assertFalse(VisibleTextMatcher.contains("未完成", "完成"))
        assertTrue(VisibleTextMatcher.contains("发送成功", "成功"))
        assertTrue(VisibleTextMatcher.contains("已完成", "完成"))
        assertFalse(VisibleTextMatcher.contains("Send unsuccessful", "success"))
        assertFalse(VisibleTextMatcher.contains("not successful", "successful"))
        assertFalse(VisibleTextMatcher.contains("Send not yet successful", "successful"))
        assertFalse(VisibleTextMatcher.contains("Send not yet successful", "success"))
        assertFalse(VisibleTextMatcher.contains("Send successful: false", "success"))
        assertFalse(VisibleTextMatcher.contains("Send successful: false", "successful"))
        assertFalse(VisibleTextMatcher.contains("Send completed: no", "complete"))
        assertFalse(VisibleTextMatcher.contains("Send completed: no", "completed"))
        assertTrue(VisibleTextMatcher.contains("Send successful: true", "success"))
        assertTrue(VisibleTextMatcher.contains("Send successful: true", "successful"))
        assertTrue(VisibleTextMatcher.contains("Send completed", "complete"))
        assertTrue(VisibleTextMatcher.contains("Send completed", "completed"))
        assertFalse(VisibleTextMatcher.contains("发送成功：否", "成功"))
        assertFalse(VisibleTextMatcher.contains("发送成功 = 否", "成功"))
        assertFalse(VisibleTextMatcher.contains("发送成功 - 否", "成功"))
        assertFalse(VisibleTextMatcher.contains("发送成功, 否", "成功"))
        assertFalse(VisibleTextMatcher.contains("发送成功 否", "成功"))
        assertTrue(VisibleTextMatcher.contains("Send successful", "success"))
        assertTrue(VisibleTextMatcher.contains("发送成功", "成功"))
        assertTrue(VisibleTextMatcher.contains("成功：是", "成功"))
        assertTrue(VisibleTextMatcher.hasSuccessSemantics("Send successful"))
        assertTrue(VisibleTextMatcher.hasSuccessSemantics("发送成功"))
        assertFalse(VisibleTextMatcher.hasSuccessSemantics("Send not yet successful"))
        assertFalse(VisibleTextMatcher.hasSuccessSemantics("Send successful: false"))
        assertFalse(VisibleTextMatcher.hasSuccessSemantics("Send completed: no"))
        assertTrue(VisibleTextMatcher.hasSuccessSemantics("Send successful: true"))
        assertTrue(VisibleTextMatcher.hasSuccessSemantics("Send completed"))
        assertFalse(VisibleTextMatcher.hasSuccessSemantics("发送成功：否"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("Send successful: false"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("Send completed: no"))
        assertFalse(VisibleTextMatcher.looksLikeFailure("Send successful: true"))
        assertFalse(VisibleTextMatcher.looksLikeFailure("Send completed"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("Send unsuccessful"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("not successful"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("Send not yet successful"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("发送成功：否"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("failed"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("fail"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("error"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("发送不成功"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("发送成功：\nfalse"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("发送成功：\nno"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("发送成功：false"))
        assertFalse(VisibleTextMatcher.looksLikeFailure("发送成功：\ntrue"))
        assertFalse(VisibleTextMatcher.looksLikeFailure("发送成功：\n是"))
        assertFalse(VisibleTextMatcher.looksLikeFailure("发送成功： true\nAuto backup: false"))
        assertFalse(VisibleTextMatcher.hasSuccessSemantics("发送成功：\nfalse"))
        assertFalse(VisibleTextMatcher.hasSuccessSemantics("发送成功：\nno"))
        assertTrue(VisibleTextMatcher.hasSuccessSemantics("发送成功：\ntrue"))
        assertFalse(VisibleTextMatcher.looksLikeFailure("Send successful"))
        // M-1 residual (v0.15.25): sentence-end punctuation + same-element/multiline negation.
        assertFalse(VisibleTextMatcher.contains("发送成功！\nfalse", "发送成功"))
        assertFalse(VisibleTextMatcher.contains("发送成功！\n否", "发送成功"))
        assertFalse(VisibleTextMatcher.contains("发送成功。\nfalse", "发送成功"))
        assertFalse(VisibleTextMatcher.contains("发送成功?\nno", "成功"))
        assertFalse(VisibleTextMatcher.contains("Send successful!\nfalse", "successful"))
        assertTrue(VisibleTextMatcher.contains("发送成功！\ntrue", "发送成功"))
        assertTrue(VisibleTextMatcher.contains("发送成功！\n是", "发送成功"))
        assertTrue(VisibleTextMatcher.contains("Send successful!\ntrue", "successful"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("发送成功！\nfalse"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("发送成功！\n否"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("Send successful!\nfalse"))
        assertFalse(VisibleTextMatcher.looksLikeFailure("发送成功！\ntrue"))
        assertFalse(VisibleTextMatcher.looksLikeFailure("Send successful!\ntrue"))
        // M-1 residual (v0.15.25): pageText success line + intermediate description + negative value.
        assertFalse(VisibleTextMatcher.contains("发送成功\n点击查看\nfalse", "发送成功"))
        assertTrue(VisibleTextMatcher.looksLikeFailure("发送成功\n点击查看\nfalse"))
        assertFalse(VisibleTextMatcher.looksLikeFailure("发送成功\n点击查看\ntrue"))
        assertFalse(VisibleTextMatcher.looksLikeFailure("发送成功！\n点击查看\nAuto backup: false"))

        val sendStep = WorkflowStep(
            id = "s1", type = "tap", label = "Send", packageName = "com.android.settings",
            target = Selector(text = "Send", resourceId = "send"),
        )
        suspend fun verifyEvidence(evidence: String): WorkflowRepairVerification = WorkflowRepairVerifyPolicy.verify(
            sendStep,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot(id = "s2", pageText = evidence, fingerprint = "fp2"),
            evidence,
            explicitOnly = false,
            context = WorkflowRepairVerifyContext(
                request = request(sendStep),
                actions = listOf(actionFact("tap")),
                baselineSnapshot = snapshot(id = "s1", pageText = "Home", fingerprint = "fp1"),
            ),
        )
        for (negative in listOf(
            "Send unsuccessful", "Send not successful", "Send failed", "Send fail", "Send error",
            "Send not yet successful", "Send successful: false", "Send completed: no", "发送成功：否",
        )) {
            val result = verifyEvidence(negative)
            assertFalse("negative evidence must fail: $negative", result.ok)
        }
        val positive = verifyEvidence("Send successful")
        assertTrue(positive.detail, positive.ok)
        for (positiveEvidence in listOf("Send successful: true", "Send completed")) {
            val result = verifyEvidence(positiveEvidence)
            assertTrue("$positiveEvidence: ${result.detail}", result.ok)
        }

        // H-02/H-03 (round 8): multi-line labels keep their complete context; matching the first
        // line must not truncate the following negative result of the SAME label.
        suspend fun verifyMultiLine(pageAfter: String, evidence: String): WorkflowRepairVerification =
            WorkflowRepairVerifyPolicy.verify(
                sendStep,
                RepairableFailureKind.SELECTOR_NOT_FOUND,
                snapshot(
                    id = "s2", pageText = pageAfter, fingerprint = "fp2-multiline",
                    elements = listOf(
                        element(
                            id = 1, text = pageAfter, viewId = "txt_result", bounds = "10,110,90,190",
                            clickable = false,
                        ),
                    ),
                ),
                evidence,
                explicitOnly = false,
                context = WorkflowRepairVerifyContext(
                    request = request(sendStep),
                    actions = listOf(actionFact("tap")),
                    baselineSnapshot = snapshot(id = "s1", pageText = "Home", fingerprint = "fp1"),
                ),
            )
        val multiLineNegative = verifyMultiLine("Send successful:\nfalse", "Send successful:")
        assertFalse("multi-line negation must fail evidence: ${multiLineNegative.detail}", multiLineNegative.ok)
        val multiLineCompletedNegative = verifyMultiLine("Send completed:\nno", "Send completed:")
        assertFalse(
            "multi-line completed negation must fail evidence: ${multiLineCompletedNegative.detail}",
            multiLineCompletedNegative.ok,
        )
        val multiLinePositive = verifyMultiLine("Send successful:\ntrue", "Send successful:\ntrue")
        assertTrue(multiLinePositive.detail, multiLinePositive.ok)
        assertTrue(
            "element match contexts must keep the complete raw multi-line label",
            WorkflowRepairVerifyPolicy.evidenceMatchContexts(
                snapshot(
                    id = "s2", pageText = "Send successful:\nfalse",
                    elements = listOf(element(id = 1, text = "Send successful:\nfalse", clickable = false)),
                ),
                "Send successful:",
            ).any { it.contains("false") },
        )

        // H-02/H-03 (round 9): results assembled from two adjacent non-interactive controls. The
        // immediate non-empty adjacent value is part of the matched result context; unrelated
        // page regions are not pulled in.
        val sendZhStep = sendStep.copy(
            label = "发送",
            target = Selector(text = "发送", resourceId = "send"),
        )
        suspend fun verifyAdjacent(
            title: String,
            value: String,
            evidence: String,
            targetStep: WorkflowStep = sendStep,
            extra: List<ScreenElement> = emptyList(),
        ): WorkflowRepairVerification {
            val elements = listOf(
                element(1, text = title, viewId = "txt_result_title", bounds = "10,110,90,150", clickable = false),
                element(2, text = value, viewId = "txt_result_value", bounds = "10,150,90,190", clickable = false),
            ) + extra
            val pageText = (listOf(title, value) + extra.map { it.text }).joinToString("\n")
            return WorkflowRepairVerifyPolicy.verify(
                targetStep,
                RepairableFailureKind.SELECTOR_NOT_FOUND,
                snapshot(
                    id = "s2", pageText = pageText, fingerprint = "fp2-adj-${pageText.hashCode()}",
                    elements = elements,
                ),
                evidence,
                explicitOnly = false,
                context = WorkflowRepairVerifyContext(
                    request = request(targetStep),
                    actions = listOf(actionFact("tap")),
                    baselineSnapshot = snapshot(id = "s1", pageText = "Home", fingerprint = "fp1"),
                ),
            )
        }
        for ((title, value, evidence) in listOf(
            Triple("Send successful:", "false", "Send successful:"),
            Triple("Send completed:", "no", "Send completed:"),
            Triple("Send successful:", "false", "Send successful: false"),
        )) {
            val result = verifyAdjacent(title, value, evidence)
            assertFalse("adjacent negative result must fail: $title + $value / $evidence", result.ok)
        }
        val adjacentZhNegative = verifyAdjacent("发送成功：", "否", "发送成功：", targetStep = sendZhStep)
        assertFalse("adjacent Chinese negative result must fail: ${adjacentZhNegative.detail}", adjacentZhNegative.ok)
        val adjacentFullPositive = verifyAdjacent("Send successful:", "true", "Send successful: true")
        assertTrue("adjacent complete positive result: ${adjacentFullPositive.detail}", adjacentFullPositive.ok)
        val adjacentTitlePositive = verifyAdjacent("Send successful:", "true", "Send successful:")
        assertTrue("adjacent positive value with title evidence: ${adjacentTitlePositive.detail}", adjacentTitlePositive.ok)
        val adjacentZhPositive = verifyAdjacent("发送成功：", "是", "发送成功：", targetStep = sendZhStep)
        assertTrue("adjacent Chinese positive result: ${adjacentZhPositive.detail}", adjacentZhPositive.ok)
        for (value in listOf("false", "no")) {
            val result = verifyAdjacent("发送成功：", value, "发送成功：", targetStep = sendZhStep)
            assertFalse("adjacent Chinese negative result must fail: 发送成功： + $value / ${result.detail}", result.ok)
        }
        val adjacentZhBooleanPositive = verifyAdjacent("发送成功：", "true", "发送成功：", targetStep = sendZhStep)
        assertTrue(
            "adjacent Chinese positive boolean result with title evidence: ${adjacentZhBooleanPositive.detail}",
            adjacentZhBooleanPositive.ok,
        )
        val unrelatedFalse = listOf(
            element(3, text = "Auto backup: false", viewId = "txt_unrelated", bounds = "10,210,90,250", clickable = false),
        )
        for (evidence in listOf("Send successful: true", "Send successful:")) {
            val result = verifyAdjacent("Send successful:", "true", evidence, extra = unrelatedFalse)
            assertTrue("unrelated false region must not reject $evidence: ${result.detail}", result.ok)
        }
        val adjacentZhUnrelatedFalse = verifyAdjacent(
            "发送成功：", "true", "发送成功：", targetStep = sendZhStep, extra = unrelatedFalse,
        )
        assertTrue(
            "unrelated false region must not reject Chinese title evidence: ${adjacentZhUnrelatedFalse.detail}",
            adjacentZhUnrelatedFalse.ok,
        )
        val adjacentZhTitleContexts = WorkflowRepairVerifyPolicy.evidenceMatchContexts(
            snapshot(
                id = "s2", pageText = "发送成功：\nfalse",
                elements = listOf(
                    element(1, text = "发送成功：", clickable = false),
                    element(2, text = "false", clickable = false),
                ),
            ),
            "发送成功：",
        )
        assertTrue(
            "separator-ending title context must be the complete result, not the bare title: $adjacentZhTitleContexts",
            adjacentZhTitleContexts.isNotEmpty() && adjacentZhTitleContexts.all { it.contains("false") },
        )
        val adjacentContexts = WorkflowRepairVerifyPolicy.evidenceMatchContexts(
            snapshot(
                id = "s2", pageText = "Send successful:\nfalse",
                elements = listOf(
                    element(1, text = "Send successful:", clickable = false),
                    element(2, text = "false", clickable = false),
                ),
            ),
            "Send successful:",
        )
        assertTrue(
            "adjacent control match context must include the immediate result value: $adjacentContexts",
            adjacentContexts.any { it.contains("false") },
        )
        val adjacentPositiveContexts = WorkflowRepairVerifyPolicy.evidenceMatchContexts(
            snapshot(
                id = "s2", pageText = "Send successful:\ntrue\nAuto backup: false",
                elements = listOf(
                    element(1, text = "Send successful:", clickable = false),
                    element(2, text = "true", clickable = false),
                    element(3, text = "Auto backup: false", clickable = false),
                ),
            ),
            "Send successful:",
        )
        assertTrue(
            "complete-result evidence must match across adjacent controls: $adjacentPositiveContexts",
            WorkflowRepairVerifyPolicy.evidenceMatchContexts(
                snapshot(
                    id = "s2", pageText = "Send successful:\ntrue\nAuto backup: false",
                    elements = listOf(
                        element(1, text = "Send successful:", clickable = false),
                        element(2, text = "true", clickable = false),
                        element(3, text = "Auto backup: false", clickable = false),
                    ),
                ),
                "Send successful: true",
            ).isNotEmpty(),
        )
        assertTrue(
            "contexts must not include unrelated page regions: $adjacentPositiveContexts",
            adjacentPositiveContexts.none { it.contains("Auto backup") },
        )
        // M-1 residual (v0.15.24): multi-field / multi-line success titles with an adjacent
        // negative value keep the matched line + adjacent value context, so repair readback
        // rejects the same way as containsText.
        for ((title, description) in listOf(
            "发送成功" to "点击查看",
            "发送成功\n点击查看详情" to "",
        )) {
            val elements = listOf(
                element(
                    1, text = title, description = description, viewId = "txt_title",
                    bounds = "10,110,90,150", clickable = false,
                ),
                element(
                    2, text = "false", viewId = "txt_value", bounds = "10,150,90,190",
                    clickable = false,
                ),
            )
            val contexts = WorkflowRepairVerifyPolicy.evidenceMatchContexts(
                snapshot(id = "s2", pageText = "发送成功\nfalse", elements = elements),
                "发送成功",
            )
            assertTrue(
                "multi-field/multi-line title must keep failure context: $title -> $contexts",
                contexts.any { VisibleTextMatcher.looksLikeFailure(it) },
            )
        }

        // H-02/H-03 (round 9): no-element pageText-only fallback keeps multi-line negation and
        // accepts the multi-line complete positive result.
        suspend fun verifyPageOnly(
            pageAfter: String,
            evidence: String,
            targetStep: WorkflowStep = sendStep,
        ): WorkflowRepairVerification = WorkflowRepairVerifyPolicy.verify(
            targetStep,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot(id = "s2", pageText = pageAfter, fingerprint = "fp2-page"),
            evidence,
            explicitOnly = false,
            context = WorkflowRepairVerifyContext(
                request = request(targetStep),
                actions = listOf(actionFact("tap")),
                baselineSnapshot = snapshot(id = "s1", pageText = "Home", fingerprint = "fp1"),
            ),
        )
        for ((pageAfter, evidence) in listOf(
            "Send successful:\nfalse" to "Send successful:",
            "Send completed:\nno" to "Send completed:",
        )) {
            val result = verifyPageOnly(pageAfter, evidence)
            assertFalse("no-element multi-line negation must fail: $pageAfter / $evidence", result.ok)
        }
        val pageOnlyZhNegative = verifyPageOnly("发送成功：\n否", "发送成功：", targetStep = sendZhStep)
        assertFalse("no-element Chinese multi-line negation must fail: ${pageOnlyZhNegative.detail}", pageOnlyZhNegative.ok)
        for ((pageAfter, evidence) in listOf(
            "Send successful:\ntrue" to "Send successful:\ntrue",
            "Send successful:\ntrue" to "Send successful: true",
            "Send successful:\ntrue" to "Send successful:",
        )) {
            val result = verifyPageOnly(pageAfter, evidence)
            assertTrue("no-element multi-line positive must pass: $pageAfter / $evidence / ${result.detail}", result.ok)
        }
        val pageOnlyZhPositive = verifyPageOnly("发送成功：\n是", "发送成功：", targetStep = sendZhStep)
        assertTrue("no-element Chinese multi-line positive must pass: ${pageOnlyZhPositive.detail}", pageOnlyZhPositive.ok)

        val expectStep = sendStep.copy(expect = Feature(type = "visible_text", text = "成功"))
        val negatedFeature = WorkflowRepairVerifyPolicy.verify(
            expectStep,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot(id = "s2", pageText = "发送不成功", fingerprint = "fp2"),
            null,
            explicitOnly = true,
            context = WorkflowRepairVerifyContext(
                request = request(expectStep),
                actions = listOf(actionFact("tap")),
                baselineSnapshot = snapshot(id = "s1", pageText = "Home", fingerprint = "fp1"),
            ),
        )
        assertFalse(negatedFeature.ok)
        val negatedResultFeature = WorkflowRepairVerifyPolicy.verify(
            expectStep,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot(id = "s2", pageText = "发送成功：否", fingerprint = "fp2b"),
            null,
            explicitOnly = true,
            context = WorkflowRepairVerifyContext(
                request = request(expectStep),
                actions = listOf(actionFact("tap")),
                baselineSnapshot = snapshot(id = "s1", pageText = "Home", fingerprint = "fp1"),
            ),
        )
        assertFalse("explicit expect must reject 发送成功：否", negatedResultFeature.ok)
        val positiveFeature = WorkflowRepairVerifyPolicy.verify(
            expectStep,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot(id = "s2", pageText = "发送成功", fingerprint = "fp2"),
            null,
            explicitOnly = true,
            context = WorkflowRepairVerifyContext(
                request = request(expectStep),
                actions = listOf(actionFact("tap")),
                baselineSnapshot = snapshot(id = "s1", pageText = "Home", fingerprint = "fp1"),
            ),
        )
        assertTrue(positiveFeature.detail, positiveFeature.ok)

        // M-1 residual (v0.15.25): OCR description-field copies, punctuation variants and
        // no-element intermediate-description pageText must reject repair readback consistently.
        val zhStep = sendStep.copy(
            label = "发送",
            target = Selector(text = "发送", resourceId = "send"),
        )
        val enStep = sendStep.copy(
            label = "Send",
            target = Selector(text = "Send", resourceId = "send"),
        )
        suspend fun verifyReadback(
            snapshot: UiSnapshot,
            evidence: String,
            step: WorkflowStep = zhStep,
            ocrEnrich: (suspend (UiSnapshot) -> UiSnapshot?)? = null,
        ): WorkflowRepairVerification = WorkflowRepairVerifyPolicy.verify(
            step,
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            snapshot,
            evidence,
            explicitOnly = false,
            context = WorkflowRepairVerifyContext(
                request = request(step),
                actions = listOf(actionFact("tap")),
                baselineSnapshot = snapshot(id = "s1", pageText = "Home", fingerprint = "fp1"),
            ),
            ocrEnrich = ocrEnrich,
        )
        for ((text, description, evidence) in listOf(
            Triple("发送成功！", "false", "发送成功！"),
            Triple("发送成功！", "否", "发送成功！"),
            Triple("发送成功！\nfalse", "", "发送成功！"),
            Triple("发送成功", "false", "发送成功"),
        )) {
            val negative = verifyReadback(
                snapshot(
                    id = "s2",
                    pageText = "$text\n$description",
                    elements = listOf(
                        element(
                            2, text = text, description = description, viewId = "txt_result",
                            bounds = "10,110,90,190", clickable = false,
                        ),
                    ),
                ),
                evidence,
            )
            assertFalse("punctuation/multiline negative readback must fail: $text/$description", negative.ok)
        }
        val enPunctuationNegative = verifyReadback(
            snapshot(
                id = "s2",
                pageText = "Send successful!\nfalse",
                elements = listOf(
                    element(
                        2, text = "Send successful!", description = "false", viewId = "txt_result",
                        bounds = "10,110,90,190", clickable = false,
                    ),
                ),
            ),
            "Send successful!",
            step = enStep,
        )
        assertFalse("English punctuation negative readback must fail", enPunctuationNegative.ok)
        for ((description, evidence) in listOf("true" to "发送成功！", "是" to "发送成功！")) {
            val positive = verifyReadback(
                snapshot(
                    id = "s2",
                    pageText = "发送成功！\n$description",
                    elements = listOf(
                        element(
                            2, text = "发送成功！", description = description, viewId = "txt_result",
                            bounds = "10,110,90,190", clickable = false,
                        ),
                    ),
                ),
                evidence,
            )
            assertTrue("positive punctuation readback must pass: $description / ${positive.detail}", positive.ok)
        }
        val enPunctuationPositive = verifyReadback(
            snapshot(
                id = "s2",
                pageText = "Send successful!\ntrue",
                elements = listOf(
                    element(
                        2, text = "Send successful!", description = "true", viewId = "txt_result",
                        bounds = "10,110,90,190", clickable = false,
                    ),
                ),
            ),
            "Send successful!",
            step = enStep,
        )
        assertTrue(enPunctuationPositive.detail, enPunctuationPositive.ok)

        class FixedRecognizer(private val result: RecognizedText) : TextRecognizer {
            override val available: Boolean = true
            var calls = 0
            override suspend fun recognize(
                imageJpeg: ByteArray,
                width: Int,
                height: Int,
                deadlineElapsedMs: Long?,
            ): List<RecognizedText> {
                calls++
                return listOf(result)
            }
        }
        val shot = android.util.Base64.encodeToString(byteArrayOf(1, 2, 3), android.util.Base64.NO_WRAP)
        fun enricherFor(
            text: String,
            bounds: String = "10,110,90,150",
        ): Pair<SnapshotOcrEnricher, FixedRecognizer> {
            val parts = bounds.split(",").map { it.toInt() }
            val recognizer = FixedRecognizer(
                RecognizedText(text, parts[0], parts[1], parts[2], parts[3], 0.99f),
            )
            return SnapshotOcrEnricher(
                recognizer,
                { true },
                { true },
                { l, t, r, b -> Rect(l, t, r, b) },
            ) to recognizer
        }
        run {
            val (enricher, recognizer) = enricherFor("发送成功")
            val tree = snapshot(
                id = "s2",
                pageText = "状态\n发送成功 false",
                elements = listOf(
                    element(
                        2, text = "状态", description = "发送成功 false", viewId = "txt_result",
                        bounds = "10,110,90,150", clickable = false,
                    ),
                ),
                screenshotBase64 = shot,
                screenshotWidth = 1000,
                screenshotHeight = 1000,
            )
            val readback = verifyReadback(tree, "发送成功", ocrEnrich = { enricher.enrich(it, force = true) })
            assertFalse("OCR description-field copy must not satisfy readback: ${readback.detail}", readback.ok)
            assertEquals("repair readback must really run OCR enrichment", 1, recognizer.calls)
            val waitStep = WorkflowStep(
                id = "w1", type = "wait_for", label = "等待", packageName = "com.android.settings",
                expect = Feature(type = "visible_text", text = "发送成功"),
            )
            val (waitEnricher, waitRecognizer) = enricherFor("发送成功")
            val featureResult = WorkflowRepairVerifyPolicy.verify(
                waitStep,
                RepairableFailureKind.SELECTOR_NOT_FOUND,
                tree,
                null,
                explicitOnly = false,
                context = WorkflowRepairVerifyContext(
                    request = request(waitStep),
                    actions = emptyList(),
                    baselineSnapshot = snapshot(id = "s1", pageText = "Home", fingerprint = "fp1"),
                ),
                ocrEnrich = { waitEnricher.enrich(it, force = true) },
            )
            assertFalse("OCR copy must not satisfy explicit wait_for feature: ${featureResult.detail}", featureResult.ok)
            assertTrue("feature OCR enrichment must really run", waitRecognizer.calls >= 1)
        }
        run {
            val (enricher, recognizer) = enricherFor("发送成功！")
            val tree = snapshot(
                id = "s2",
                pageText = "发送成功\nfalse",
                elements = listOf(
                    element(
                        2, text = "发送成功", description = "false", viewId = "txt_result",
                        bounds = "10,110,90,150", clickable = false,
                    ),
                ),
                screenshotBase64 = shot,
                screenshotWidth = 1000,
                screenshotHeight = 1000,
            )
            val readback = verifyReadback(tree, "发送成功！", ocrEnrich = { enricher.enrich(it, force = true) })
            assertFalse("punctuation OCR copy must not satisfy readback: ${readback.detail}", readback.ok)
            assertEquals("punctuation OCR copy readback must really run OCR enrichment", 1, recognizer.calls)
        }
        run {
            val page = snapshot(id = "s2", pageText = "发送成功\n点击查看\nfalse")
            val contexts = WorkflowRepairVerifyPolicy.evidenceMatchContexts(page, "发送成功")
            assertTrue(
                "pageText fallback must keep matched line + adjacent non-empty line: $contexts",
                contexts.any { it.contains("发送成功") && it.contains("点击查看") },
            )
            val readback = verifyReadback(page, "发送成功")
            assertFalse("intermediate description pageText readback must fail: ${readback.detail}", readback.ok)
            for (positivePage in listOf(
                "发送成功\n点击查看\ntrue",
                "发送成功\n点击查看\n是",
                "发送成功\n点击查看\nAuto backup: false",
            )) {
                val positive = verifyReadback(snapshot(id = "s2", pageText = positivePage), "发送成功")
                assertTrue("positive pageText must pass: $positivePage / ${positive.detail}", positive.ok)
            }
        }

        val blocked = ActionResult.Blocked("com.android.settings", "sensitive_field_page", "当前页面包含密码或验证码输入框", dispatched = false)
        val merged = DispatchOutcomePolicy.withDispatchFact(blocked, dispatched = true)
        assertTrue(merged is ActionResult.Blocked)
        val mergedBlocked = merged as ActionResult.Blocked
        assertTrue(mergedBlocked.dispatched)
        assertEquals("sensitive_field_page", mergedBlocked.code)
    }

    @Test
    fun h07PostDispatchGuardMessageDistinguishesPreDispatchAndKeepsBlockCode() {
        val preSensitive = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                activePackage = "com.android.settings",
                windowPackages = listOf("com.android.settings"),
                sensitiveState = FieldScanState.SENSITIVE,
                phase = DispatchPhase.PRE_DISPATCH,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.SENSITIVE_SCREEN, preSensitive.kind)
        assertTrue(preSensitive.message.contains("未派发动作"))

        val postSensitive = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                activePackage = "com.android.settings",
                windowPackages = listOf("com.android.settings"),
                sensitiveState = FieldScanState.SENSITIVE,
                phase = DispatchPhase.POST_VERIFY,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.SENSITIVE_SCREEN, postSensitive.kind)
        assertFalse(postSensitive.message.contains("未派发动作"))
        assertTrue(postSensitive.message.contains("已派发"))
        assertTrue(postSensitive.message.contains("回读"))
        assertTrue(postSensitive.message.contains("安全策略"))
        val postBlocked = DispatchDenyResultPolicy.toActionResult(postSensitive) as ActionResult.Blocked
        assertEquals("sensitive_field_page", postBlocked.code)
        assertFalse(postBlocked.dispatched)
        val mergedPost = DispatchOutcomePolicy.withDispatchFact(postBlocked, dispatched = true) as ActionResult.Blocked
        assertEquals("sensitive_field_page", mergedPost.code)
        assertTrue(mergedPost.dispatched)
        assertEquals(postSensitive.message, mergedPost.message)
        assertFalse(mergedPost.message.contains("未派发动作"))

        val postDialog = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                activePackage = "com.android.permissioncontroller",
                windowPackages = listOf("com.android.permissioncontroller"),
                phase = DispatchPhase.POST_VERIFY,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.SYSTEM_DIALOG, postDialog.kind)
        assertFalse(postDialog.message.contains("未派发动作"))
        val mergedDialog = DispatchOutcomePolicy.withDispatchFact(
            DispatchDenyResultPolicy.toActionResult(postDialog), dispatched = true,
        ) as ActionResult.Blocked
        assertEquals(ScreenAccessPolicy.CODE_SYSTEM_DIALOG, mergedDialog.code)
        assertTrue(mergedDialog.dispatched)
        assertFalse(mergedDialog.message.contains("未派发动作"))

        // Defense-in-depth: a legacy/pre-dispatch wording merged with a real dispatch fact is
        // rewritten consistently without losing the structured block code/package.
        val legacy = ActionResult.Blocked(
            "com.android.settings", "sensitive_field_page",
            "当前页面包含密码或验证码输入框，未派发动作。", dispatched = false,
        )
        val legacyMerged = DispatchOutcomePolicy.withDispatchFact(legacy, dispatched = true) as ActionResult.Blocked
        assertEquals("sensitive_field_page", legacyMerged.code)
        assertEquals("com.android.settings", legacyMerged.packageName)
        assertTrue(legacyMerged.dispatched)
        assertFalse(legacyMerged.message.contains("未派发动作"))
        assertTrue(legacyMerged.message.contains("已派发"))
        assertEquals(legacyMerged, DispatchOutcomePolicy.withDispatchFact(legacyMerged, dispatched = true))
    }

    @Test
    fun round8GuardPostPhaseSafetyBlocksWinOverBudgetExpiryAndPreDispatchStaysZeroDispatch() {
        // POST_VERIFY + budgetExpired + system permission dialog: keep the real safety block.
        val dialogDeny = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                budgetExpired = true,
                maxDurationMs = 2_000L,
                activePackage = "com.android.permissioncontroller",
                windowPackages = listOf("com.android.permissioncontroller"),
                phase = DispatchPhase.POST_VERIFY,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.SYSTEM_DIALOG, dialogDeny.kind)
        assertEquals("com.android.permissioncontroller", dialogDeny.packageName)
        assertFalse(dialogDeny.message.contains("未派发动作"))
        val dialogBlocked = DispatchDenyResultPolicy.toActionResult(dialogDeny) as ActionResult.Blocked
        assertEquals(ScreenAccessPolicy.CODE_SYSTEM_DIALOG, dialogBlocked.code)
        assertEquals("com.android.permissioncontroller", dialogBlocked.packageName)
        val mergedDialog = DispatchOutcomePolicy.withDispatchFact(dialogBlocked, dispatched = true)
        assertTrue(mergedDialog is ActionResult.Blocked && mergedDialog.dispatched)

        // POST_VERIFY + budgetExpired + sensitive page: keep the sensitive-page block.
        val sensitiveDeny = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                budgetExpired = true,
                maxDurationMs = 2_000L,
                activePackage = "com.android.settings",
                windowPackages = listOf("com.android.settings"),
                sensitiveState = FieldScanState.SENSITIVE,
                phase = DispatchPhase.POST_VERIFY,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.SENSITIVE_SCREEN, sensitiveDeny.kind)
        val sensitiveBlocked = DispatchDenyResultPolicy.toActionResult(sensitiveDeny) as ActionResult.Blocked
        assertEquals("sensitive_field_page", sensitiveBlocked.code)

        // POST_VERIFY + budgetExpired + normal page: plain timeout remains.
        val timeoutDeny = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                budgetExpired = true,
                maxDurationMs = 2_000L,
                activePackage = "com.android.settings",
                windowPackages = listOf("com.android.settings"),
                phase = DispatchPhase.POST_VERIFY,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.BUDGET_EXPIRED, timeoutDeny.kind)
        val timeoutResult = DispatchDenyResultPolicy.toActionResult(timeoutDeny) as ActionResult.Failure
        assertTrue(timeoutResult.cancelled)

        // POST_DISPATCH + budgetExpired shares the same post-phase safety-first branch: observed
        // system dialog / sensitive / unknown screens win, plain timeout remains otherwise.
        val postDispatchDialog = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                budgetExpired = true,
                maxDurationMs = 2_000L,
                activePackage = "com.android.settings",
                windowPackages = listOf("com.android.settings", "com.android.permissioncontroller"),
                phase = DispatchPhase.POST_DISPATCH,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.SYSTEM_DIALOG, postDispatchDialog.kind)
        assertEquals("com.android.permissioncontroller", postDispatchDialog.packageName)
        assertTrue(postDispatchDialog.message.contains("已派发"))
        assertFalse(postDispatchDialog.message.contains("未派发动作"))
        val postDispatchDialogBlocked = DispatchDenyResultPolicy.toActionResult(postDispatchDialog) as ActionResult.Blocked
        assertEquals(ScreenAccessPolicy.CODE_SYSTEM_DIALOG, postDispatchDialogBlocked.code)
        assertEquals("com.android.permissioncontroller", postDispatchDialogBlocked.packageName)
        val mergedPostDispatchDialog = DispatchOutcomePolicy.withDispatchFact(
            postDispatchDialogBlocked, dispatched = true,
        ) as ActionResult.Blocked
        assertTrue(mergedPostDispatchDialog.dispatched)
        assertEquals("com.android.permissioncontroller", mergedPostDispatchDialog.packageName)

        val postDispatchSensitive = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                budgetExpired = true,
                maxDurationMs = 2_000L,
                activePackage = "com.android.settings",
                windowPackages = listOf("com.android.settings"),
                sensitiveState = FieldScanState.SENSITIVE,
                phase = DispatchPhase.POST_DISPATCH,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.SENSITIVE_SCREEN, postDispatchSensitive.kind)
        assertEquals("com.android.settings", postDispatchSensitive.packageName)
        assertTrue(postDispatchSensitive.message.contains("已派发"))

        val postDispatchUnknown = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                budgetExpired = true,
                maxDurationMs = 2_000L,
                activePackage = "com.android.settings",
                windowPackages = listOf("com.android.settings"),
                sensitiveState = FieldScanState.UNKNOWN,
                phase = DispatchPhase.POST_DISPATCH,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.UNKNOWN_SCREEN, postDispatchUnknown.kind)
        assertEquals("com.android.settings", postDispatchUnknown.packageName)

        val postDispatchTimeout = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                budgetExpired = true,
                maxDurationMs = 2_000L,
                activePackage = "com.android.settings",
                windowPackages = listOf("com.android.settings"),
                phase = DispatchPhase.POST_DISPATCH,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.BUDGET_EXPIRED, postDispatchTimeout.kind)
        assertTrue((DispatchDenyResultPolicy.toActionResult(postDispatchTimeout) as ActionResult.Failure).cancelled)

        // PRE_DISPATCH + budgetExpired (even with a dialog/sensitive scene): zero dispatch.
        val guard = dev.droidcue.app.execution.ActionDispatchGuard(
            isBudgetExpired = { true },
            expectedPackage = "com.android.settings",
        )
        assertTrue(guard.isBudgetExpired())
        val preDeny = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                budgetExpired = guard.isBudgetExpired(),
                activePackage = "com.android.permissioncontroller",
                windowPackages = listOf("com.android.permissioncontroller"),
                sensitiveState = FieldScanState.SENSITIVE,
                expectedPackage = guard.expectedPackage,
                phase = DispatchPhase.PRE_DISPATCH,
            ),
        ) as DispatchDecision.Deny
        assertEquals(DispatchDenyKind.BUDGET_EXPIRED, preDeny.kind)
        val preResult = DispatchDenyResultPolicy.toActionResult(preDeny) as ActionResult.Failure
        assertTrue(preResult.cancelled)
    }

    @Test
    fun h02ProductionSnapshotCollectorPreservesRawInputTextForStrictVerification() = runBlocking {
        val service = Robolectric.buildService(DroidCueAccessibilityService::class.java).create().get()
        try {
            val node = AccessibilityNodeInfo.obtain()
            node.text = " 123456 "
            node.contentDescription = ""
            node.isVisibleToUser = true
            node.isEditable = true
            node.isEnabled = true
            node.isClickable = true
            node.className = "android.widget.EditText"
            node.packageName = "com.android.settings"
            node.viewIdResourceName = "et_input"
            node.setBoundsInScreen(Rect(10, 10, 90, 90))
            val out = mutableListOf<ScreenElement>()
            var sensitive = false
            val complete = service.collectElements(
                node, 0, false, out, { sensitive = true }, 0, intArrayOf(0),
                "id=1|title=Main|class=MainActivity",
            )
            assertTrue(complete)
            assertFalse(sensitive)
            val element = out.single()
            assertEquals("123456", element.text)
            assertEquals(" 123456 ", element.inputRawText)
            assertFalse(InputActionPolicy.inputTextEquals(element.inputRawText!!, "123456"))
            assertTrue(InputActionPolicy.inputTextEquals(element.inputRawText!!, " 123456 "))

            val receiverSpec = InputActionPolicy.inputIdentitySpec(ElementTargetResolver.specOf(element))
            suspend fun verifyExpected(text: String): WorkflowRepairVerification {
                val step = WorkflowStep(
                    id = "s1", type = "type", label = "输入", packageName = "com.android.settings",
                    target = Selector(text = "输入框", resourceId = "et_input"), text = text,
                    expect = Feature(type = "visible_text", text = "完成"),
                )
                val args = buildJsonObject {
                    put("snapshotId", "s2")
                    put("elementId", 1)
                    put("text", text)
                }
                return WorkflowRepairVerifyPolicy.verify(
                    step,
                    RepairableFailureKind.POSTCHECK_FAILED,
                    snapshot(
                        id = "s2", pageText = "完成", fingerprint = "fp2",
                        elements = listOf(element),
                    ),
                    null,
                    explicitOnly = true,
                    context = WorkflowRepairVerifyContext(
                        request = request(step),
                        actions = listOf(actionFact("type", args = args, inputTarget = receiverSpec)),
                        baselineSnapshot = snapshot(id = "s1", pageText = "旧页", fingerprint = "fp1"),
                    ),
                )
            }
            val trimmedExpected = verifyExpected("123456")
            assertFalse("raw ' 123456 ' must not equal expected '123456'", trimmedExpected.ok)
            assertTrue(trimmedExpected.detail.contains("回读内容与原步骤文本不一致"))
            val spacedExpected = verifyExpected(" 123456 ")
            assertTrue(spacedExpected.detail, spacedExpected.ok)
        } finally {
            DroidCueAccessibilityService.setInstanceForTest(null)
        }
    }

    @Test
    fun t3RepairModelTurnTimeoutIsIndependentFromFlowBudget() = runBlocking {
        assertEquals(30_000L, WORKFLOW_AI_REPAIR_MODEL_TURN_TIMEOUT_MS)
        assertEquals(30_000L, repairModelTurnTimeoutMs(60_000L))
        assertEquals(5_000L, repairModelTurnTimeoutMs(5_000L))

        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击", packageName = "com.android.settings",
            target = Selector(text = "按钮"),
        )
        val req = request(step).copy(maxDurationMs = 60_000L, deadlineElapsedMs = 0L)
        val provider = object : ModelProvider {
            override val displayName: String = "hanging"
            override suspend fun decide(
                systemPrompt: String,
                turn: ModelTurn,
                tools: List<ToolSpec>,
                maxOutputTokens: Int?,
                onDelta: ((String) -> Unit)?,
            ): ModelDecision {
                delay(10_000)
                return ModelDecision(null, emptyList())
            }
            override suspend fun complete(
                systemPrompt: String,
                userPrompt: String,
                screenshotBase64: String?,
                maxOutputTokens: Int?,
                onDelta: ((String) -> Unit)?,
            ): String = error("unused")
        }
        var captures = 0
        val host = object : WorkflowRepairHost {
            override suspend fun capture(): WorkflowRepairCapture {
                captures++
                return WorkflowRepairCapture.Ok(snapshot())
            }
            override suspend fun execute(
                call: ModelToolCall,
                snapshot: UiSnapshot,
                request: WorkflowRepairRequest,
                readOnlyUncertain: Boolean,
            ): dev.droidcue.app.agent.WorkflowRepairActionOutcome = error("unused")
        }
        val callbacks = WorkflowRepairCallbacks(
            isCancelled = { false },
            awaitConfirmation = { ConfirmationChoice.APPROVED },
            onStep = { _, _, _ -> },
            onProgress = {},
            onAudit = { _, _, _, _, _ -> },
            verify = { _, _, _, _ -> WorkflowRepairVerification(false, "unverified") },
        )
        val started = System.nanoTime()
        val outcome = WorkflowRepairLoopController.run(
            request = req,
            callbacks = callbacks,
            host = host,
            provider = provider,
            maxModelTurnTimeoutMs = 120L,
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("capture should precede the model turn", captures >= 1)
        assertTrue("expected independent turn timeout, got $outcome", outcome is WorkflowRepairOutcome.Failed)
        assertEquals("ai_repair_timeout", (outcome as WorkflowRepairOutcome.Failed).code)
        assertTrue("model turn should be cancelled by its own 120ms turn timeout, took ${elapsedMs}ms", elapsedMs < 3_000)
    }

    @Test
    fun h10AutomationFinalizeSavesOldTerminalRunEvenWhenNewTaskOwnsBinding() {
        val binding = TaskInstanceBinding()
        val hold = TaskAttentionHoldGate()
        var current: ActiveTaskState? = null
        var saved: TaskRecord? = null
        val oldSteps = listOf(
            TaskStepData(seq = 0, actor = "workflow", iterationPath = "1", actionSummary = "步骤", result = "success"),
            TaskStepData(seq = 1, actor = "ai_repair", iterationPath = "1.repair[1]", actionSummary = "修复", result = "success"),
        )
        val run = ActiveRunState(
            id = "old-run",
            workflowId = "wf",
            workflowName = "流程",
            workflowVersion = 1,
            triggerType = "instruction",
            manual = ManualRepeatSpec(),
            status = TaskStatus.SUCCEEDED,
            steps = oldSteps,
            resultSummary = "完成",
            startedAt = 1L,
            finishedAt = 2L,
        )
        val wf = WorkflowDefinition(
            id = "wf", name = "流程",
            steps = listOf(WorkflowStep(id = "s1", type = "press_key", key = "back")),
        )
        val initial = TaskRecord(
            id = "old-run", source = TaskSource.MCP.wire, instruction = "执行", status = TaskStatus.RUNNING,
        )
        val coordinator = AutomationFinalizeCoordinator(
            binding = binding,
            attentionHold = hold,
            currentState = { current },
            updateCurrent = { current = it },
            updateRecord = {},
            snapshotVoiceLines = { emptyList() },
            clearDeferredInstructions = {},
            saveTask = { saved = it },
            requestDrain = {},
        )
        binding.start("new-run") {
            current = ActiveTaskState(
                id = "new-run", instruction = "新任务", source = TaskSource.MCP, status = TaskStatus.RUNNING,
            )
        }
        coordinator.finish(
            run = run,
            workflow = wf,
            instruction = "执行",
            source = TaskSource.MCP,
            clientName = null,
            sessionId = null,
            initialRecord = initial,
            runVoiceLines = emptyList(),
        )
        assertNotNull(saved)
        assertEquals("old-run", saved!!.id)
        assertEquals(TaskStatus.SUCCEEDED, saved!!.status)
        assertEquals(oldSteps, saved!!.steps)
        assertEquals("new-run", current?.id)
        assertEquals(TaskStatus.RUNNING, current?.status)
    }
}
