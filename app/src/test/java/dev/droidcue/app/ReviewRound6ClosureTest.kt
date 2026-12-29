package dev.droidcue.app

import android.graphics.Rect
import dev.droidcue.app.accessibility.ApprovedTargetPolicy
import dev.droidcue.app.accessibility.ElementBounds
import dev.droidcue.app.accessibility.ElementResolveResult
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.InputActionPolicy
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.approvalTargetFingerprint
import dev.droidcue.app.agent.effectiveTargetForScreenElement
import dev.droidcue.app.agent.externalApprovalAllowsExecution
import dev.droidcue.app.agent.screenElementIdentity
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.execution.ActionDispatchBoundary
import dev.droidcue.app.execution.ActionDispatchPolicy
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchDecision
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.DispatchPhase
import dev.droidcue.app.execution.ElementGestureExecutor
import dev.droidcue.app.execution.GestureDispatchState
import dev.droidcue.app.realtime.LiveActionExecutor
import dev.droidcue.app.realtime.LiveBounds
import dev.droidcue.app.realtime.LiveExecutionResult
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveToolBridge
import dev.droidcue.app.realtime.LiveToolContext
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.realtime.RealtimeToolElement
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.EffectiveTargetPolicy
import dev.droidcue.app.safety.FieldScanState
import dev.droidcue.app.safety.PointActionKind
import dev.droidcue.app.safety.RiskAssessment
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.workflow.WorkflowRiskResult
import dev.droidcue.app.workflow.WorkflowTargetLookup
import dev.droidcue.app.workflow.WorkflowTargetPolicy
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Final pre-closure patch tests: B2/H7 full-range target binding, B3 page identity, Live approval. */
class ReviewRound6ClosureTest {
    private val settingsAllOn = AppSettings(
        confirmSend = true,
        confirmSecurity = true,
        confirmChange = true,
        confirmDelete = true,
        confirmMoney = true,
    )
    private val gate = SafetyGate()

    /** android.graphics.Rect constructors are no-ops in local JVM tests; allocate fields directly. */
    private fun fakeRect(left: Int, top: Int, right: Int, bottom: Int): Rect {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val rect = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, Rect::class.java) as Rect
        rect.left = left
        rect.top = top
        rect.right = right
        rect.bottom = bottom
        return rect
    }

    private fun screenElement(
        id: Int,
        text: String,
        viewId: String = "com.example.app:id/item$id",
        bounds: Rect? = fakeRect(0, 0, 10, 10),
        clickable: Boolean = true,
        longClickable: Boolean = false,
        editable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        source: String = "tree",
        className: String = "Button",
        packageName: String = "com.example.app",
    ) = ScreenElement(
        id = id,
        text = text,
        description = "",
        hint = "",
        viewId = viewId,
        className = className,
        bounds = bounds,
        clickable = clickable,
        longClickable = longClickable,
        scrollable = false,
        editable = editable,
        checkable = checkable,
        checked = checked,
        enabled = true,
        packageName = packageName,
        source = source,
        labelHint = "",
    )

    private fun snapshot(
        elements: List<ScreenElement>,
        width: Int = 1000,
        height: Int = 1000,
        fingerprint: String = "fp-target",
        secureProbed: Boolean = true,
        packageName: String = "com.example.app",
    ) = UiSnapshot(
        id = "A1",
        packageName = packageName,
        windowPackages = listOf(packageName),
        width = width,
        height = height,
        rotation = 0,
        timestamp = 0L,
        elements = elements,
        pageText = elements.joinToString("\n") { it.label },
        fingerprint = fingerprint,
        busy = false,
        hasSensitiveField = false,
        secureProbed = secureProbed,
        contentVersion = 5L,
        windowVersion = 3L,
        windowIdentity = "id=1|title=Example|class=MainActivity",
    )

    // ------------------------------------------------------------------
    // B2 / H7: target outside the 120-element snapshot still requires confirmation
    // ------------------------------------------------------------------

    @Test
    fun workflowTargetBeyondSnapshotCapBindsRealDeleteNodeAndNeverClicksUnconfirmed() {
        val filler = (0 until 120).map { index ->
            screenElement(
                id = index,
                text = "项目$index",
                clickable = false,
                bounds = fakeRect(0, 0, 5, 5),
            )
        }
        val deleteNode = screenElement(
            id = 120,
            text = "删除",
            viewId = "com.example:id/primary",
            bounds = fakeRect(200, 800, 400, 900),
            clickable = true,
        )
        val fullRange = filler + deleteNode
        val truncated = snapshot(elements = filler)
        val selector = Selector(resourceId = "com.example:id/primary")
        // The snapshot alone does not contain the 121st node (the old empty-approval bypass).
        assertEquals(null, truncated.find(selector))
        // Full live-range resolution (same range as execution collectNodes) sees the real node.
        val lookup = WorkflowTargetPolicy.resolveTreeTarget(fullRange, selector)
        assertTrue(lookup is WorkflowTargetLookup.Found)
        assertEquals(deleteNode, (lookup as WorkflowTargetLookup.Found).target)

        val workflow = WorkflowDefinition(id = "wf", name = "wf", steps = emptyList())
        val step = WorkflowStep(id = "s1", type = "tap", target = selector)
        val risk = WorkflowTargetPolicy.assessTreeTarget(
            workflow, step, truncated, fullRange, deleteNode, settingsAllOn, "com.example.app", gate,
        )
        assertEquals(RiskLevel.DELETE, risk.assessment.level)
        assertTrue(risk.assessment.mustConfirm)
        assertTrue(risk.riskText.contains("删除"))
        assertTrue(risk.approvedTargets.isNotEmpty())
        assertTrue(risk.treeTargetResolved)
        assertTrue(ApprovedTargetPolicy.allows(ElementTargetResolver.specOf(deleteNode), risk.approvedTargets))
        // Empty approval sets never authorize node actions.
        assertFalse(ApprovedTargetPolicy.allows(ElementTargetResolver.specOf(deleteNode), emptyList()))
        assertTrue(
            ApprovedTargetPolicy.approvedActionableIndices(
                listOf(ElementTargetResolver.specOf(deleteNode)), emptyList(), longPress = false,
            ).isEmpty(),
        )

        // Exercises the real decision components: full-range target resolution + risk assessment
        // + ApprovedTargetPolicy + ElementGestureExecutor/ActionDispatchBoundary (confirmation
        // gate mirrors WorkflowRunner; only the Android node/gesture transport is simulated).
        var clicks = 0
        var gestures = 0
        var clicked: ScreenElement? = null
        fun attempt(confirmed: Boolean): String = runBlocking {
            val now = WorkflowTargetPolicy.resolveTreeTarget(fullRange, selector) as? WorkflowTargetLookup.Found
                ?: return@runBlocking "stale"
            val liveRisk = WorkflowTargetPolicy.assessTreeTarget(
                workflow, step, truncated, fullRange, now.target, settingsAllOn, "com.example.app", gate,
            )
            if (liveRisk.assessment.mustConfirm && !confirmed) return@runBlocking "confirmation_required"
            val liveSpec = ElementTargetResolver.specOf(now.target)
            if (!ApprovedTargetPolicy.allows(liveSpec, liveRisk.approvedTargets)) return@runBlocking "stale"
            val boundary = ActionDispatchBoundary(
                state = {
                    DispatchCheckState(
                        activePackage = "com.example.app",
                        windowPackages = listOf("com.example.app"),
                        expectedPackage = "com.example.app",
                        sensitiveState = FieldScanState.CLEAN,
                        contentVersion = 5L,
                        expectedContentVersion = 5L,
                        pageFingerprint = "fp-target",
                        expectedFingerprint = "fp-target",
                    )
                },
            )
            val executor = ElementGestureExecutor(
                nodeAction = {
                    val allowed = ApprovedTargetPolicy.approvedActionableIndices(
                        listOf(liveSpec), liveRisk.approvedTargets, longPress = false,
                    )
                    if (allowed.isEmpty()) {
                        false
                    } else {
                        clicks++
                        clicked = now.target
                        true
                    }
                },
                gestureAction = {
                    boundary.dispatchGesture {
                        gestures++
                        GestureDispatchState.COMPLETED
                    }.gestureState
                },
            )
            when (executor.execute(SecureScreenState.ALLOWED, nodeAvailable = true)) {
                ElementGestureExecutor.Result.NodeCompleted -> "ok"
                is ElementGestureExecutor.Result.GestureAttempted -> "gesture"
                is ElementGestureExecutor.Result.Failed -> "failed"
            }
        }
        assertEquals("confirmation_required", attempt(false))
        assertEquals(0, clicks)
        assertEquals(0, gestures)
        assertEquals("ok", attempt(true))
        assertEquals(1, clicks)
        assertEquals(0, gestures)
        assertEquals(deleteNode, clicked)

        // A target whose label changed after assessment no longer matches the approved set.
        val changed = deleteNode.copy(text = "清空")
        assertFalse(ApprovedTargetPolicy.allows(ElementTargetResolver.specOf(changed), risk.approvedTargets))
        // Long-press chain uses the same approved constraint.
        val longClickNode = deleteNode.copy(longClickable = true)
        val longRange = filler + longClickNode
        val longStep = WorkflowStep(id = "s2", type = "long_press", target = selector)
        val longRisk = WorkflowTargetPolicy.assessTreeTarget(
            workflow, longStep, truncated, longRange, longClickNode, settingsAllOn, "com.example.app", gate,
        )
        assertEquals(RiskLevel.DELETE, longRisk.assessment.level)
        assertTrue(longRisk.assessment.mustConfirm)
        assertTrue(
            ApprovedTargetPolicy.approvedActionableIndices(
                listOf(ElementTargetResolver.specOf(longClickNode)), longRisk.approvedTargets, longPress = true,
            ).isNotEmpty(),
        )
    }

    @Test
    fun workflowNormalInSnapshotTargetPathKeepsOriginalBehavior() {
        val openNode = screenElement(
            id = 2,
            text = "打开",
            viewId = "com.example:id/open",
            bounds = fakeRect(200, 800, 400, 900),
            clickable = true,
        )
        val elements = listOf(
            screenElement(0, "标题", clickable = false, bounds = fakeRect(0, 0, 100, 20)),
            screenElement(1, "说明", clickable = false, bounds = fakeRect(0, 30, 100, 50)),
            openNode,
        )
        val snap = snapshot(elements = elements)
        val selector = Selector(resourceId = "com.example:id/open")
        assertEquals(openNode, snap.find(selector))
        val workflow = WorkflowDefinition(id = "wf", name = "wf", steps = emptyList())
        val step = WorkflowStep(id = "s1", type = "tap", target = selector)
        val risk = WorkflowTargetPolicy.assessTreeTarget(
            workflow, step, snap, elements, openNode, settingsAllOn, "com.example.app", gate,
        )
        assertEquals(RiskLevel.NONE, risk.assessment.level)
        assertFalse(risk.assessment.mustConfirm)
        assertTrue(ApprovedTargetPolicy.allows(ElementTargetResolver.specOf(openNode), risk.approvedTargets))
        var clicks = 0
        var clicked: ScreenElement? = null
        fun attempt(confirmed: Boolean): String {
            val found = WorkflowTargetPolicy.resolveTreeTarget(elements, selector) as? WorkflowTargetLookup.Found
                ?: return "stale"
            if (risk.assessment.mustConfirm && !confirmed) return "confirmation_required"
            if (!ApprovedTargetPolicy.allows(ElementTargetResolver.specOf(found.target), risk.approvedTargets)) {
                return "stale"
            }
            clicks++
            clicked = found.target
            return "ok"
        }
        assertEquals("ok", attempt(false))
        assertEquals(1, clicks)
        assertEquals(openNode, clicked)
    }

    @Test
    fun workflowOcrFallbackAssessesRealLabelAndRefusesConflictingTreeHit() {
        val workflow = WorkflowDefinition(id = "wf", name = "wf", steps = emptyList())
        val step = WorkflowStep(id = "s1", type = "tap", target = Selector(text = "删除"))
        val snap = snapshot(elements = emptyList())
        val ocrDelete = screenElement(
            id = 0,
            text = "删除",
            viewId = "",
            bounds = fakeRect(200, 800, 400, 900),
            clickable = true,
            source = "ocr",
            className = "ocr",
        )
        // OCR high-risk label on an otherwise empty tree: must ask confirmation, stays unidentified.
        val blankResult = WorkflowTargetPolicy.assessOcrTarget(
            workflow, step, snap, emptyList(), ocrDelete, settingsAllOn, "com.example.app", gate,
        )
        assertTrue(blankResult is WorkflowRiskResult.Ready)
        val blankRisk = (blankResult as WorkflowRiskResult.Ready).risk
        assertEquals(RiskLevel.DELETE, blankRisk.assessment.level)
        assertTrue(blankRisk.assessment.mustConfirm)
        assertTrue(blankRisk.pointUnidentified)
        assertEquals(ocrDelete, blankRisk.ocrTarget)
        assertTrue(blankRisk.approvedTargets.isEmpty())

        // A live control under the OCR point with a different label is inconsistent -> stale.
        val sendNode = screenElement(
            id = 5,
            text = "发送",
            bounds = fakeRect(200, 800, 400, 900),
            clickable = true,
        )
        val conflict = WorkflowTargetPolicy.assessOcrTarget(
            workflow, step, snap, listOf(sendNode), ocrDelete, settingsAllOn, "com.example.app", gate,
        )
        assertTrue(conflict is WorkflowRiskResult.Stale)

        // A matching live control is bound as the approved landing target.
        val deleteRow = screenElement(
            id = 6,
            text = "删除",
            bounds = fakeRect(200, 800, 400, 900),
            clickable = true,
        )
        val matching = WorkflowTargetPolicy.assessOcrTarget(
            workflow, step, snap, listOf(deleteRow), ocrDelete, settingsAllOn, "com.example.app", gate,
        )
        assertTrue(matching is WorkflowRiskResult.Ready)
        val matchRisk = (matching as WorkflowRiskResult.Ready).risk
        assertFalse(matchRisk.pointUnidentified)
        assertTrue(matchRisk.approvedTargets.isNotEmpty())
        assertTrue(ApprovedTargetPolicy.allows(ElementTargetResolver.specOf(deleteRow), matchRisk.approvedTargets))
    }

    @Test
    fun workflowWeakBoundsFallbackAssessesPointAndBindsControl() {
        val workflow = WorkflowDefinition(id = "wf", name = "wf", steps = emptyList())
        val selector = Selector(bounds = "200,800,400,900")
        val step = WorkflowStep(id = "s1", type = "tap", target = selector)
        val snap = snapshot(elements = emptyList())
        val deleteNode = screenElement(
            id = 3,
            text = "删除",
            bounds = fakeRect(200, 800, 400, 900),
            clickable = true,
        )
        val hitRisk = WorkflowTargetPolicy.assessPointFallback(
            workflow, step, snap, listOf(deleteNode), 300f to 850f, settingsAllOn, "com.example.app", gate,
        )
        assertEquals(RiskLevel.DELETE, hitRisk.assessment.level)
        assertTrue(hitRisk.assessment.mustConfirm)
        assertFalse(hitRisk.pointUnidentified)
        assertTrue(hitRisk.weakBoundsFallback)
        assertTrue(hitRisk.approvedTargets.isNotEmpty())
        assertTrue(ApprovedTargetPolicy.allows(ElementTargetResolver.specOf(deleteNode), hitRisk.approvedTargets))

        val blankRisk = WorkflowTargetPolicy.assessPointFallback(
            workflow, step, snap, emptyList(), 300f to 850f, settingsAllOn, "com.example.app", gate,
        )
        assertTrue(blankRisk.pointUnidentified)
        assertTrue(blankRisk.assessment.mustConfirm)
        assertTrue(blankRisk.approvedTargets.isEmpty())
    }

    @Test
    fun workflowWeakBoundsLongPressAssessesLongClickableChildAndConstrainsDispatch() {
        val workflow = WorkflowDefinition(id = "wf", name = "wf", steps = emptyList())
        // Clickable parent "列表" covering the screen; off-center child "删除" is only long-clickable.
        val listParent = screenElement(
            id = 10,
            text = "列表",
            viewId = "com.example:id/list",
            bounds = fakeRect(0, 0, 1000, 1000),
            clickable = true,
            longClickable = false,
        )
        val deleteChild = screenElement(
            id = 11,
            text = "删除",
            viewId = "com.example:id/delete",
            bounds = fakeRect(600, 700, 800, 800),
            clickable = false,
            longClickable = true,
        )
        val liveElements = listOf(listParent, deleteChild)
        // Weak bounds center (700,750) lands inside the child and matches no node bounds exactly.
        val selector = Selector(bounds = "650,720,750,780")
        val step = WorkflowStep(id = "s1", type = "long_press", target = selector)
        val snap = snapshot(elements = emptyList())
        val center = 700f to 750f

        val risk = WorkflowTargetPolicy.assessPointFallback(
            workflow, step, snap, liveElements, center, settingsAllOn, "com.example.app", gate,
        )
        assertEquals(RiskLevel.DELETE, risk.assessment.level)
        assertTrue(risk.assessment.mustConfirm)
        assertTrue(risk.riskText.contains("删除"))
        assertTrue(risk.weakBoundsFallback)
        assertFalse(risk.pointUnidentified)
        val deleteSpec = ElementTargetResolver.specOf(deleteChild)
        val parentSpec = ElementTargetResolver.specOf(listParent)
        assertTrue(ApprovedTargetPolicy.allows(deleteSpec, risk.approvedTargets))
        assertFalse(ApprovedTargetPolicy.allows(parentSpec, risk.approvedTargets))
        assertTrue(risk.targetIdentity.contains("删除"))

        // Long-press classification resolves the long-clickable child; plain tap keeps preferring
        // the outer clickable labeled container (existing tap behavior unchanged).
        val targets = WorkflowTargetPolicy.riskTargetsOf(liveElements)
        val longIntent = ActionRiskPolicy.classifyLongPress(targets, 700.0, 750.0, 1000, 1000)
        assertEquals("删除", longIntent.target?.label)
        assertTrue(longIntent.forceConfirm)
        assertTrue(longIntent.riskText.contains("删除"))
        assertEquals("列表", ActionRiskPolicy.classifyTap(targets, 700.0, 750.0, 1000, 1000).target?.label)

        val boundary = ActionDispatchBoundary(
            state = {
                DispatchCheckState(
                    activePackage = "com.example.app",
                    windowPackages = listOf("com.example.app"),
                    expectedPackage = "com.example.app",
                    sensitiveState = FieldScanState.CLEAN,
                    contentVersion = 5L,
                    expectedContentVersion = 5L,
                    pageFingerprint = "fp-target",
                    expectedFingerprint = "fp-target",
                )
            },
        )
        var longPressGestures = 0
        fun attempt(confirmed: Boolean, approved: List<ElementTargetSpec>): String = runBlocking {
            val liveRisk = WorkflowTargetPolicy.assessPointFallback(
                workflow, step, snap, liveElements, center, settingsAllOn, "com.example.app", gate,
            )
            if (liveRisk.assessment.mustConfirm && !confirmed) return@runBlocking "confirmation_required"
            if (!ApprovedTargetPolicy.pointMatchesApproved(
                    center.first,
                    center.second,
                    1000,
                    1000,
                    WorkflowTargetPolicy.riskTargetsOf(liveElements),
                    approved,
                    PointActionKind.LONG_PRESS,
                )
            ) {
                return@runBlocking "stale"
            }
            val executor = ElementGestureExecutor(
                nodeAction = { false },
                gestureAction = {
                    boundary.dispatchGesture {
                        longPressGestures++
                        GestureDispatchState.COMPLETED
                    }.gestureState
                },
            )
            when (executor.execute(SecureScreenState.ALLOWED, nodeAvailable = true)) {
                is ElementGestureExecutor.Result.GestureAttempted -> "dispatched"
                else -> "failed"
            }
        }
        // Unconfirmed long press never reaches dispatch (0 gestures).
        assertEquals("confirmation_required", attempt(false, risk.approvedTargets))
        assertEquals(0, longPressGestures)
        // Approval bound only to the outer clickable container cannot authorize the long press
        // landing on the long-clickable child.
        assertEquals("stale", attempt(true, listOf(parentSpec)))
        assertEquals(0, longPressGestures)
        // Confirmed dispatch is constrained to the child candidate and dispatches once.
        assertEquals("dispatched", attempt(true, risk.approvedTargets))
        assertEquals(1, longPressGestures)

        // EffectiveTargetPolicy folds long-clickable candidates into label/force/identity/ids and
        // evaluates the real landing point, never another node's center.
        val effective = EffectiveTargetPolicy.resolveExplicitWithGesture(
            elements = targets,
            target = targets.first { it.label == "列表" },
            longPress = true,
            screenWidth = 1000,
            screenHeight = 1000,
            includeGesture = true,
            pointPx = center.first.toDouble() to center.second.toDouble(),
        )
        assertTrue(effective.forceConfirm)
        assertTrue(effective.label.contains("删除"))
        assertTrue(effective.candidateIds.contains(deleteChild.id))
        assertTrue(effective.identity.contains("删除"))
        assertTrue(effective.gestureIdentity.contains("删除"))
    }

    @Test
    fun workflowWeakBoundsLongPressAtPixelBoundaryStillResolvesLongClickableChild() {
        // 1080x2400: normalized 624/1080*1000 round-trips to 624 - 1e-13 px (623.9999999999999).
        // A long-clickable child whose left edge is 624 must still be hit at the boundary.
        val listParent = screenElement(
            id = 10,
            text = "列表",
            viewId = "com.example:id/list",
            bounds = fakeRect(0, 0, 1080, 2400),
            clickable = true,
            longClickable = false,
        )
        val deleteChild = screenElement(
            id = 11,
            text = "删除",
            viewId = "com.example:id/delete",
            bounds = fakeRect(624, 700, 824, 800),
            clickable = false,
            longClickable = true,
        )
        val liveElements = listOf(listParent, deleteChild)
        val targets = WorkflowTargetPolicy.riskTargetsOf(liveElements)
        val px = 624f
        val py = 750f
        val xNorm = px.toDouble() / 1080 * 1000.0
        val yNorm = py.toDouble() / 2400 * 1000.0

        val intent = ActionRiskPolicy.classifyLongPress(targets, xNorm, yNorm, 1080, 2400)
        assertEquals("删除", intent.target?.label)
        assertTrue(intent.forceConfirm)
        assertEquals("列表", ActionRiskPolicy.classifyTap(targets, xNorm, yNorm, 1080, 2400).target?.label)

        val deleteSpec = ElementTargetResolver.specOf(deleteChild)
        val parentSpec = ElementTargetResolver.specOf(listParent)
        assertTrue(
            ApprovedTargetPolicy.pointMatchesApproved(
                px, py, 1080, 2400, targets, listOf(deleteSpec), PointActionKind.LONG_PRESS,
            ),
        )
        assertFalse(
            ApprovedTargetPolicy.pointMatchesApproved(
                px, py, 1080, 2400, targets, listOf(parentSpec), PointActionKind.LONG_PRESS,
            ),
        )

        // The workflow weak-bounds path (bounds 574,720,674,780 → center 624,750) binds the child.
        val workflow = WorkflowDefinition(id = "wf", name = "wf", steps = emptyList())
        val step = WorkflowStep(id = "s1", type = "long_press", target = Selector(bounds = "574,720,674,780"))
        val snap = snapshot(elements = emptyList(), width = 1080, height = 2400)
        val risk = WorkflowTargetPolicy.assessPointFallback(
            workflow, step, snap, liveElements, px to py, settingsAllOn, "com.example.app", gate,
        )
        assertEquals(RiskLevel.DELETE, risk.assessment.level)
        assertTrue(risk.assessment.mustConfirm)
        assertTrue(risk.riskText.contains("删除"))
        assertTrue(ApprovedTargetPolicy.allows(deleteSpec, risk.approvedTargets))
        assertFalse(ApprovedTargetPolicy.allows(parentSpec, risk.approvedTargets))

        val effective = EffectiveTargetPolicy.resolveExplicitWithGesture(
            elements = targets,
            target = targets.first { it.label == "列表" },
            longPress = true,
            screenWidth = 1080,
            screenHeight = 2400,
            includeGesture = true,
            pointPx = px.toDouble() to py.toDouble(),
        )
        assertTrue(effective.forceConfirm)
        assertTrue(effective.label.contains("删除"))
        assertTrue(effective.candidateIds.contains(deleteChild.id))
    }

    @Test
    fun workflowNormalLongPressPathsKeepNoConfirmation() {
        val workflow = WorkflowDefinition(id = "wf", name = "wf", steps = emptyList())
        // Tree long press on a long-clickable labeled element stays confirmation-free.
        val holdNode = screenElement(
            id = 4,
            text = "确认",
            viewId = "com.example:id/hold",
            bounds = fakeRect(200, 300, 400, 400),
            clickable = true,
            longClickable = true,
        )
        val elements = listOf(holdNode)
        val snap = snapshot(elements = elements)
        val treeStep = WorkflowStep(
            id = "s1", type = "long_press", target = Selector(resourceId = "com.example:id/hold"),
        )
        val treeRisk = WorkflowTargetPolicy.assessTreeTarget(
            workflow, treeStep, snap, elements, holdNode, settingsAllOn, "com.example.app", gate,
        )
        assertEquals(RiskLevel.NONE, treeRisk.assessment.level)
        assertFalse(treeRisk.assessment.mustConfirm)
        val holdSpec = ElementTargetResolver.specOf(holdNode)
        assertTrue(ApprovedTargetPolicy.allows(holdSpec, treeRisk.approvedTargets))
        assertTrue(
            ApprovedTargetPolicy.approvedActionableIndices(
                listOf(holdSpec), treeRisk.approvedTargets, longPress = true,
            ).isNotEmpty(),
        )

        // Weak-bounds long press on a normal clickable element still passes without confirmation.
        val tapNode = screenElement(
            id = 5,
            text = "打开",
            viewId = "com.example:id/open",
            bounds = fakeRect(300, 400, 500, 500),
            clickable = true,
            longClickable = false,
        )
        val weakStep = WorkflowStep(
            id = "s2", type = "long_press", target = Selector(bounds = "350,420,450,480"),
        )
        val weakRisk = WorkflowTargetPolicy.assessPointFallback(
            workflow, weakStep, snapshot(elements = emptyList()), listOf(tapNode), 400f to 450f,
            settingsAllOn, "com.example.app", gate,
        )
        assertEquals(RiskLevel.NONE, weakRisk.assessment.level)
        assertFalse(weakRisk.assessment.mustConfirm)
        assertFalse(weakRisk.pointUnidentified)
        val tapSpec = ElementTargetResolver.specOf(tapNode)
        assertTrue(ApprovedTargetPolicy.allows(tapSpec, weakRisk.approvedTargets))
        assertTrue(
            ApprovedTargetPolicy.pointMatchesApproved(
                400f, 450f, 1000, 1000,
                WorkflowTargetPolicy.riskTargetsOf(listOf(tapNode)),
                weakRisk.approvedTargets,
                PointActionKind.LONG_PRESS,
            ),
        )

        // Clickable + long-clickable weak-bounds target also passes with the LONG_PRESS rules.
        val holdWeak = holdNode.copy(id = 6, bounds = fakeRect(300, 400, 500, 500))
        val holdWeakRisk = WorkflowTargetPolicy.assessPointFallback(
            workflow, weakStep, snapshot(elements = emptyList()), listOf(holdWeak), 400f to 450f,
            settingsAllOn, "com.example.app", gate,
        )
        assertEquals(RiskLevel.NONE, holdWeakRisk.assessment.level)
        assertFalse(holdWeakRisk.assessment.mustConfirm)
        assertTrue(
            ApprovedTargetPolicy.pointMatchesApproved(
                400f, 450f, 1000, 1000,
                WorkflowTargetPolicy.riskTargetsOf(listOf(holdWeak)),
                holdWeakRisk.approvedTargets,
                PointActionKind.LONG_PRESS,
            ),
        )
    }

    // ------------------------------------------------------------------
    // B3: page context evidence + allowBoundsChange lookup order
    // ------------------------------------------------------------------

    @Test
    fun pageContextNeedsWindowIdentityOrNonTargetSemanticEvidence() {
        val input = screenElement(
            id = 0,
            text = "",
            viewId = "com.example:id/input",
            bounds = fakeRect(0, 800, 1000, 900),
            clickable = true,
            editable = true,
            className = "EditText",
        )
        val target = InputActionPolicy.inputIdentitySpec(ElementTargetResolver.specOf(input))
        val onlyInput = pageContextEvidence("com.example.app", listOf(input), target)
        assertFalse(onlyInput.hasSemanticEvidence)
        // Same input after typing / IME layout change: still the same page context.
        val typed = input.copy(text = "你好")
        assertEquals(
            onlyInput.fingerprint,
            pageContextEvidence("com.example.app", listOf(typed), target).fingerprint,
        )
        assertEquals(
            onlyInput.fingerprint,
            pageContextEvidence("com.example.app", listOf(input), target).fingerprint,
        )

        val noWindow = DispatchCheckState(
            activePackage = "com.example.app",
            windowPackages = listOf("com.example.app"),
            expectedPackage = "com.example.app",
            sensitiveState = FieldScanState.CLEAN,
            contentVersion = 6L,
            expectedContentVersion = 5L,
            pageContextFingerprint = onlyInput.fingerprint,
            expectedContextFingerprint = onlyInput.fingerprint,
            windowIdentity = null,
            expectedWindowIdentity = null,
            contextHasSemanticEvidence = false,
            phase = DispatchPhase.POST_DISPATCH,
        )
        // No window identity and no non-target semantic text -> insufficient evidence, re-observe.
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(noWindow) as DispatchDecision.Deny).kind,
        )
        // Same page with the window identity available and unchanged passes normal IME/input flow.
        val sameWindow = noWindow.copy(
            windowIdentity = "id=1|title=Example|class=MainActivity",
            expectedWindowIdentity = "id=1|title=Example|class=MainActivity",
        )
        assertEquals(DispatchDecision.Allow, ActionDispatchPolicy.evaluate(sameWindow))
        // Window identity mismatch denies even if the context fingerprint matches.
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(
                sameWindow.copy(windowIdentity = "id=2|title=Example|class=MainActivity"),
            ) as DispatchDecision.Deny).kind,
        )
    }

    @Test
    fun pageContextBeyondSnapshotCapUses121stElementAndRejectsCrossPageWrite() {
        val packageName = "com.chat.app"
        val input = screenElement(
            id = 0,
            text = "",
            viewId = "com.chat.app:id/input",
            bounds = fakeRect(0, 800, 1000, 900),
            clickable = true,
            editable = true,
            className = "EditText",
            packageName = packageName,
        )
        val filler = (1..119).map { index ->
            screenElement(
                id = index,
                text = "公共文本$index",
                viewId = "com.chat.app:id/text$index",
                bounds = fakeRect(0, index * 5, 100, index * 5 + 4),
                clickable = false,
                className = "TextView",
                packageName = packageName,
            )
        }
        fun page(title: String): List<ScreenElement> = listOf(input) + filler + screenElement(
            id = 120,
            text = title,
            viewId = "com.chat.app:id/title",
            bounds = fakeRect(0, 0, 1000, 40),
            clickable = true,
            className = "TextView",
            packageName = packageName,
        )
        val pageA = page("联系人A")
        val pageB = page("联系人B")
        val target = InputActionPolicy.inputIdentitySpec(ElementTargetResolver.specOf(input))

        // The 120-element snapshot summary alone cannot distinguish the two pages (old root cause).
        assertEquals(
            pageContextEvidence(packageName, pageA.take(120), target).fingerprint,
            pageContextEvidence(packageName, pageB.take(120), target).fingerprint,
        )
        // Full-range evidence includes the 121st clickable title and distinguishes the pages.
        val evidenceA = pageContextEvidence(packageName, pageA, target, scanComplete = true)
        val evidenceB = pageContextEvidence(packageName, pageB, target, scanComplete = true)
        assertTrue(evidenceA.complete)
        assertTrue(evidenceA.hasSemanticEvidence)
        assertNotEquals(evidenceA.fingerprint, evidenceB.fingerprint)

        // Same-page typing and IME bounds shift keep the exact same page context.
        val typedAndShifted = pageA.map { element ->
            if (element.id == input.id) {
                element.copy(text = "你好", bounds = fakeRect(0, 500, 1000, 900))
            } else {
                element
            }
        }
        val samePage = pageContextEvidence(packageName, typedAndShifted, target, scanComplete = true)
        assertEquals(evidenceA.fingerprint, samePage.fingerprint)

        val base = DispatchCheckState(
            activePackage = packageName,
            windowPackages = listOf(packageName),
            expectedPackage = packageName,
            sensitiveState = FieldScanState.CLEAN,
            contentVersion = 11L,
            expectedContentVersion = 10L,
            pageContextFingerprint = evidenceB.fingerprint,
            expectedContextFingerprint = evidenceA.fingerprint,
            contextEvidenceComplete = true,
            expectedContextEvidenceComplete = true,
            windowIdentity = "id=3|title=Chat|class=MainActivity",
            expectedWindowIdentity = "id=3|title=Chat|class=MainActivity",
            contextHasSemanticEvidence = evidenceB.hasSemanticEvidence,
            phase = DispatchPhase.POST_DISPATCH,
        )
        // Focus -> delay -> re-parse -> paste on a switched page with the same window identity and
        // identical first 120 elements is denied because the 121st title changed.
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(base) as DispatchDecision.Deny).kind,
        )
        // Same page after typing + IME shift still allows the paste (contentVersion advanced).
        assertEquals(
            DispatchDecision.Allow,
            ActionDispatchPolicy.evaluate(
                base.copy(
                    pageContextFingerprint = samePage.fingerprint,
                    contextHasSemanticEvidence = samePage.hasSemanticEvidence,
                ),
            ),
        )

        // Truncated evidence (scan hit budget/depth/child-read limit) fails closed on both the
        // observation side and the dispatch re-check side, requiring a fresh observation.
        val truncated = pageContextEvidence(packageName, pageA.take(120), target, scanComplete = false)
        assertFalse(truncated.complete)
        val currentTruncated = ActionDispatchPolicy.evaluate(
            base.copy(
                pageContextFingerprint = samePage.fingerprint,
                contextHasSemanticEvidence = samePage.hasSemanticEvidence,
                contextEvidenceComplete = false,
            ),
        )
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, (currentTruncated as DispatchDecision.Deny).kind)
        assertTrue(currentTruncated.message.contains("重新观察"))
        val expectedTruncated = ActionDispatchPolicy.evaluate(
            base.copy(
                pageContextFingerprint = samePage.fingerprint,
                contextHasSemanticEvidence = samePage.hasSemanticEvidence,
                expectedContextEvidenceComplete = truncated.complete,
            ),
        )
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, (expectedTruncated as DispatchDecision.Deny).kind)
        assertTrue(expectedTruncated.message.contains("重新观察"))
    }

    @Test
    fun allowBoundsChangeLookupAcceptsImeLayoutShiftAndRejectsWithoutFlag() {
        val approved = ElementTargetSpec(
            bounds = ElementBounds(0, 800, 1000, 900),
            viewId = "com.example:id/input",
            className = "EditText",
            editable = true,
            clickable = true,
            checkable = false,
            scrollable = false,
            enabled = true,
            packageName = "com.example.app",
        )
        val identity = InputActionPolicy.inputIdentitySpec(approved)
        val moved = approved.copy(
            bounds = ElementBounds(0, 600, 1000, 900),
            text = "你",
            description = "",
            labelHint = "",
        )
        assertTrue(ElementTargetResolver.boundsMatchForLookup(approved.bounds, moved.bounds, allowBoundsChange = true))
        assertFalse(ElementTargetResolver.boundsMatchForLookup(approved.bounds, moved.bounds, allowBoundsChange = false))
        assertEquals(
            ElementResolveResult.Unique(0),
            ElementTargetResolver.resolve(identity, listOf(moved), allowBoundsChange = true),
        )
        assertEquals(
            ElementResolveResult.NotFound,
            ElementTargetResolver.resolve(identity, listOf(moved), allowBoundsChange = false),
        )
    }

    // ------------------------------------------------------------------
    // Live regression: approved high-risk element executes with frozen gesture scope
    // ------------------------------------------------------------------

    private fun liveElement(
        id: Int = 0,
        label: String = "删除",
        bounds: LiveBounds = LiveBounds(100, 100, 300, 200),
        clickable: Boolean = true,
    ) = RealtimeToolElement(
        id = id,
        label = label,
        checkable = false,
        checked = false,
        editable = false,
        source = "tree",
        bounds = bounds,
        clickable = clickable,
        viewId = "com.example.app:id/delete",
        className = "Button",
        longClickable = false,
        description = "",
        hint = "",
        text = label,
    )

    @Test
    fun liveApprovedHighRiskElementExecutesWhileTargetOrRiskChangeStillRejects() = runBlocking {
        val element = liveElement()
        val liveSnapshot = LiveScreenSnapshot(
            snapshotId = "A1",
            packageName = "com.example.app",
            fingerprint = "fp1",
            hasSensitiveField = false,
            secureBlocked = false,
            summary = "summary",
            elements = listOf(element),
            width = 1000,
            height = 1000,
            windowPackages = listOf("com.example.app"),
            riskElements = listOf(element),
            secureProbed = true,
            windowIdentity = "id=1|title=Example|class=MainActivity",
        )
        var confirmations = 0
        var captured: LiveToolContext? = null
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ ->
                confirmations++
                ConfirmationChoice.APPROVED
            },
            executor = LiveActionExecutor { _, ctx, _ ->
                captured = ctx
                LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
        )
        val outcome = bridge.handle(
            RealtimeToolCall("c1", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 0) }),
            LiveToolContext(settings = settingsAllOn, snapshot = liveSnapshot, sessionId = "live-1"),
        )
        assertTrue(outcome.ok)
        assertEquals(1, confirmations)
        val approval = captured?.approval
        assertNotNull(approval)
        approval!!
        assertTrue(approval.gestureIdentityIncluded)
        assertTrue(approval.targetFingerprint.contains("\u0002gesture="))

        // Execution captures the leaf element action tree-only (secureProbed=false) but must
        // rebuild the identity with the approval's frozen gesture scope.
        val freshElement = screenElement(
            id = 0,
            text = "删除",
            viewId = "com.example.app:id/delete",
            bounds = fakeRect(100, 100, 300, 200),
            clickable = true,
            className = "Button",
            packageName = "com.example.app",
        )
        val freshUi = snapshot(
            elements = listOf(freshElement),
            fingerprint = "fp1",
            secureProbed = false,
            packageName = "com.example.app",
        )
        val effective = effectiveTargetForScreenElement(
            elements = freshUi.elements,
            target = freshElement,
            longPress = false,
            toggle = false,
            screenWidth = 1000,
            screenHeight = 1000,
            includeGesture = approval.gestureIdentityIncluded,
        )
        assertNotNull(effective)
        assertTrue(effective!!.identity.contains("\u0002gesture="))
        val targetFp = approvalTargetFingerprint(screenElementIdentity(freshElement), effective.identity)
        val mustConfirm = RiskAssessment(RiskLevel.DELETE, "delete", mustConfirm = true)
        val args = approval.arguments
        assertTrue(
            externalApprovalAllowsExecution(
                mustConfirm, approval, "c1", "tap", args, "com.example.app", freshUi, 0, "删除", targetFp, 0,
            ),
        )
        // Regression guard: recomputing WITHOUT the frozen gesture scope (old execution path)
        // must not match the approval fingerprint.
        val withoutGesture = effectiveTargetForScreenElement(
            elements = freshUi.elements,
            target = freshElement,
            longPress = false,
            toggle = false,
            screenWidth = 1000,
            screenHeight = 1000,
            includeGesture = false,
        )!!
        val oldTargetFp = approvalTargetFingerprint(screenElementIdentity(freshElement), withoutGesture.identity)
        assertFalse(
            externalApprovalAllowsExecution(
                mustConfirm, approval, "c1", "tap", args, "com.example.app", freshUi, 0, "删除", oldTargetFp, 0,
            ),
        )

        // Changed target after approval: label/bounds change breaks the bound identity.
        val changedElement = freshElement.copy(text = "支付")
        val changedEffective = effectiveTargetForScreenElement(
            elements = listOf(changedElement),
            target = changedElement,
            longPress = false,
            toggle = false,
            screenWidth = 1000,
            screenHeight = 1000,
            includeGesture = approval.gestureIdentityIncluded,
        )!!
        val changedFp = approvalTargetFingerprint(screenElementIdentity(changedElement), changedEffective.identity)
        assertFalse(
            externalApprovalAllowsExecution(
                mustConfirm.copy(level = RiskLevel.MONEY),
                approval, "c1", "tap", args, "com.example.app", freshUi, 0, "支付", changedFp, 0,
            ),
        )
        // Changed risk level with the same target identity also rejects.
        assertFalse(
            externalApprovalAllowsExecution(
                mustConfirm.copy(level = RiskLevel.MONEY),
                approval, "c1", "tap", args, "com.example.app", freshUi, 0, "删除", targetFp, 0,
            ),
        )
    }
}
