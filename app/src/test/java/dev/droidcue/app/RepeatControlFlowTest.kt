package dev.droidcue.app

import android.graphics.Rect
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.fingerprintOf
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentBatchCallResult
import dev.droidcue.app.agent.AgentBatchFreshnessPolicy
import dev.droidcue.app.agent.AgentBatchOutcome
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentLoopState
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.AgentTaskBudget
import dev.droidcue.app.agent.ApprovalLedger
import dev.droidcue.app.agent.BatchCallBinding
import dev.droidcue.app.agent.BatchSnapshotBindingPolicy
import dev.droidcue.app.agent.ExternalToolApproval
import dev.droidcue.app.agent.LoopGuard
import dev.droidcue.app.agent.RepeatCaptureOutcome
import dev.droidcue.app.agent.RepeatIterationOutcome
import dev.droidcue.app.agent.RepeatLoopController
import dev.droidcue.app.agent.RepeatLoopHost
import dev.droidcue.app.agent.RepeatPolicy
import dev.droidcue.app.agent.ScreenContinuityPolicy
import dev.droidcue.app.agent.ScreenContinuityResult
import dev.droidcue.app.agent.approvalPageIdentity
import dev.droidcue.app.agent.confirmationSignature
import dev.droidcue.app.agent.externalApprovalAllowsExecution
import dev.droidcue.app.agent.runAgentBatch
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.execution.ActionDispatchPolicy
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchDecision
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.DispatchPhase
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveScreenSummary
import dev.droidcue.app.realtime.LiveToolPolicy
import dev.droidcue.app.realtime.LiveToolSchema
import dev.droidcue.app.realtime.RealtimeToolElement
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.FieldScanState
import dev.droidcue.app.safety.RiskAssessment
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.RiskTextPolicy
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.task.ConfirmationChoice
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepeatControlFlowTest {
    // ------------------------------------------------------------------
    // Helpers (pure JVM: allocate Rect via Unsafe like other local tests)
    // ------------------------------------------------------------------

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

    private fun element(
        id: Int,
        text: String = "",
        description: String = "",
        labelHint: String = "",
        viewId: String = "",
        className: String = "android.widget.Button",
        left: Int = 0,
        top: Int = 0,
        right: Int = 100,
        bottom: Int = 50,
        checkable: Boolean = false,
        checked: Boolean = false,
        clickable: Boolean = true,
        enabled: Boolean = true,
        scrollable: Boolean = false,
        source: String = "tree",
        packageName: String = "com.example.app",
    ): ScreenElement = ScreenElement(
        id = id,
        text = text,
        description = description,
        hint = "",
        viewId = viewId,
        className = className,
        bounds = fakeRect(left, top, right, bottom),
        clickable = clickable,
        longClickable = false,
        scrollable = scrollable,
        editable = false,
        checkable = checkable,
        checked = checked,
        enabled = enabled,
        packageName = packageName,
        source = source,
        labelHint = labelHint,
    )

    private fun snapshot(
        id: String,
        elements: List<ScreenElement>,
        packageName: String = "com.example.app",
        windowIdentity: String = "win-1",
        windowPackages: List<String> = listOf(packageName),
        pageText: String = elements.map { it.label }.filter { it.isNotBlank() }.joinToString("\n"),
        fingerprint: String? = null,
        ocrApplied: Boolean = false,
    ): UiSnapshot {
        val tree = elements.filter { it.source != "ocr" }
        return UiSnapshot(
            id = id,
            packageName = packageName,
            windowPackages = windowPackages,
            width = 1000,
            height = 1000,
            rotation = 0,
            timestamp = 1L,
            elements = elements,
            pageText = pageText,
            fingerprint = fingerprint ?: fingerprintOf(packageName, tree),
            busy = false,
            hasSensitiveField = false,
            windowIdentity = windowIdentity,
            ocrApplied = ocrApplied,
        )
    }

    private fun repeatArgs(
        action: String = "tap",
        count: Int = 3,
        snapshotId: String = "D1",
        text: String? = "删除",
        description: String? = null,
        resourceId: String? = null,
        value: Boolean? = null,
        direction: String? = null,
    ): JsonObject = buildJsonObject {
        put("snapshotId", snapshotId)
        put("action", action)
        put("count", count)
        if (text != null) put("text", text)
        if (description != null) put("description", description)
        if (resourceId != null) put("resourceId", resourceId)
        if (value != null) put("value", value)
        if (direction != null) put("direction", direction)
    }

    private fun repeatCall(
        action: String = "tap",
        count: Int = 3,
        snapshotId: String = "D1",
        text: String? = "删除",
        description: String? = null,
        resourceId: String? = null,
        value: Boolean? = null,
        direction: String? = null,
    ): ModelToolCall = ModelToolCall(
        id = "rep",
        name = "repeat",
        arguments = repeatArgs(
            action = action,
            count = count,
            snapshotId = snapshotId,
            text = text,
            description = description,
            resourceId = resourceId,
            value = value,
            direction = direction,
        ),
    )

    private fun finishCall(summary: String = "完成", evidence: String? = null): ModelToolCall = ModelToolCall(
        id = "finish",
        name = "finish",
        arguments = buildJsonObject {
            put("summary", summary)
            if (evidence != null) put("evidence", evidence)
        },
    )

    private fun tapCall(elementId: Int, snapshotId: String = "D1"): ModelToolCall = ModelToolCall(
        id = "tap_$elementId",
        name = "tap",
        arguments = buildJsonObject {
            put("snapshotId", snapshotId)
            put("elementId", elementId)
        },
    )

    private fun header(text: String = "列表页", id: Int = 1): ScreenElement =
        element(id = id, text = text, className = "android.widget.TextView", left = 10, top = 0, right = 300, bottom = 40, clickable = false)

    private fun rowTitle(id: Int, title: String, top: Int): ScreenElement =
        element(
            id = id,
            text = title,
            className = "android.widget.TextView",
            left = 10,
            top = top,
            right = 400,
            bottom = top + 50,
            clickable = false,
        )

    private fun deleteButton(id: Int, top: Int, description: String = ""): ScreenElement =
        element(
            id = id,
            text = "删除",
            description = description,
            viewId = "com.example.app:id/row_delete",
            left = 500,
            top = top,
            right = 700,
            bottom = top + 50,
        )

    /** Rows A/B/C: title + identical delete button per row. */
    private fun rowsSnapshot(
        id: String,
        rows: List<Pair<String, Int>>,
        headerText: String = "列表页",
        windowIdentity: String = "win-1",
    ): UiSnapshot {
        val elements = mutableListOf(header(headerText))
        var nextId = 10
        rows.forEach { (title, top) ->
            elements += rowTitle(nextId++, title, top)
            elements += deleteButton(nextId++, top)
        }
        return snapshot(id = id, elements = elements, windowIdentity = windowIdentity)
    }

    private fun callbacks(
        isCancelled: () -> Boolean = { false },
        steps: MutableList<TaskStepData> = mutableListOf(),
        audits: MutableList<String> = mutableListOf(),
        progress: MutableList<String> = mutableListOf(),
    ): AgentCallbacks = AgentCallbacks(
        isCancelled = isCancelled,
        awaitConfirmation = { ConfirmationChoice.DENIED },
        consumeExtraInstruction = { null },
        onStep = { steps += it },
        onProgress = { progress += it },
        onAudit = { actionType, risk, decision, _, _ -> audits += "$actionType|$risk|$decision" },
    )

    private class FakeHost(
        private val captures: MutableList<RepeatCaptureOutcome>,
        private val executions: MutableList<RepeatIterationOutcome>,
    ) : RepeatLoopHost {
        val executedCalls = mutableListOf<ModelToolCall>()
        val executedSnapshots = mutableListOf<UiSnapshot>()
        val iterations = mutableListOf<Int>()
        var captureCalls = 0

        override suspend fun capture(): RepeatCaptureOutcome {
            captureCalls++
            return if (captures.isNotEmpty()) captures.removeAt(0)
            else error("unexpected capture #$captureCalls")
        }

        override suspend fun execute(
            call: ModelToolCall,
            snapshot: UiSnapshot,
            iterationPath: String,
            stepSeq: Int,
            round: Int,
        ): RepeatIterationOutcome {
            executedCalls += call
            executedSnapshots += snapshot
            iterations += round
            return if (executions.isNotEmpty()) executions.removeAt(0)
            else error("unexpected execution #${executedCalls.size}")
        }
    }

    private data class ControllerResult(
        val result: AgentBatchCallResult,
        val state: AgentLoopState,
        val budget: AgentTaskBudget,
        val steps: MutableList<TaskStepData>,
        val audits: MutableList<String>,
        val progress: MutableList<String>,
        val latestSnapshots: MutableList<UiSnapshot?>,
    )

    private suspend fun runController(
        base: UiSnapshot,
        host: FakeHost,
        args: JsonObject = repeatArgs(snapshotId = base.id),
        budget: AgentTaskBudget = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 30, clock = { 0L }),
        state: AgentLoopState? = null,
        guard: LoopGuard = LoopGuard(),
        approvals: ApprovalLedger = ApprovalLedger(),
        isCancelled: () -> Boolean = { false },
    ): ControllerResult {
        val loopState = state ?: AgentLoopState(budget = budget)
        val steps = mutableListOf<TaskStepData>()
        val audits = mutableListOf<String>()
        val progress = mutableListOf<String>()
        val latest = mutableListOf<UiSnapshot?>()
        val callbacks = callbacks(isCancelled, steps, audits, progress)
        val result = RepeatLoopController.run(
            rawCall = repeatCall().copy(arguments = args),
            baseSnapshot = base,
            selfPackage = "dev.droidcue.app",
            budget = budget,
            loopState = loopState,
            loopGuard = guard,
            approvals = approvals,
            callbacks = callbacks,
            host = host,
            onLatestSnapshot = { latest += it },
            clock = { 0L },
        )
        return ControllerResult(result, loopState, budget, steps, audits, progress, latest)
    }

    private fun successStep(
        summary: String = "点击「删除」",
        postcheck: String = "执行后前台 com.example.app · 指纹 fp",
        targetPackage: String = "com.example.app",
        result: String = "success",
        error: String? = null,
    ): TaskStepData = TaskStepData(
        seq = 0,
        actor = "ai",
        actionJson = "{}",
        actionSummary = summary,
        targetSummary = targetPackage,
        precheck = "snapshot A1 · fp",
        postcheck = postcheck,
        result = result,
        error = error,
        elapsedMs = 0,
    )

    // ------------------------------------------------------------------
    // B1: risk text sees text + description + labelHint + effective target
    // ------------------------------------------------------------------

    @Test
    fun b1_riskTextIncludesAllTargetLabelsAndDescriptionHitTriggersDeleteConfirmation() {
        val settings = AppSettings(confirmDelete = true)
        val target = element(
            id = 5,
            text = "确定",
            description = "删除",
            labelHint = "",
            viewId = "com.example.app:id/confirm",
            clickable = true,
        )
        // Repeat selector description=删除 matches this element (text=确定).
        val candidate = RepeatPolicy.candidateOf(target)
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 2, description = "删除")
        assertTrue(RepeatPolicy.matches(candidate, params))

        // Shared risk text includes both fields; SafetyGate escalates to DELETE confirmation.
        val riskText = RiskTextPolicy.target(
            checkable = false,
            target.text,
            target.description,
            target.hint,
            target.labelHint,
            "确定",
        )
        assertTrue(riskText.contains("确定"))
        assertTrue(riskText.contains("删除"))
        val assessment = SafetyGate().assess("点击「确定」", riskText, "com.example.app", settings)
        assertEquals(RiskLevel.DELETE, assessment.level)
        assertTrue(assessment.mustConfirm)

        // Normal coordinate tap path consumes the same combined risk label.
        val score = target.riskLabel
        assertTrue(score.contains("删除"))
        val intent = ActionRiskPolicy.classifyTap(
            listOf(RiskTarget(1, score, 0, 0, 1000, 1000, clickable = true)),
            200.0,
            200.0,
            1000,
            1000,
        )
        assertTrue(intent.riskText.contains("删除"))
        assertEquals(
            RiskLevel.DELETE,
            SafetyGate().assess("点击坐标 (200,200)", intent.riskText, "com.example.app", settings).level,
        )

        // Normal element-tap risk label (effectiveTarget path) also sees description.
        val effective = dev.droidcue.app.agent.effectiveTargetForScreenElement(
            elements = listOf(target),
            target = target,
            longPress = false,
            toggle = false,
            screenWidth = 1000,
            screenHeight = 1000,
            includeGesture = true,
        )
        assertNotNull(effective)
        val effectiveRisk = RiskTextPolicy.join(target.text, target.description, effective!!.label)
        assertEquals(
            RiskLevel.DELETE,
            SafetyGate().assess("点击「确定」", effectiveRisk, "com.example.app", settings).level,
        )
    }

    @Test
    fun b1_liveTapDescriptionRiskAlsoTriggersDeleteConfirmation() {
        val live = RealtimeToolElement(
            id = 3,
            label = "确定",
            checkable = false,
            checked = false,
            editable = false,
            source = "tree",
            bounds = dev.droidcue.app.realtime.LiveBounds(0, 0, 200, 100),
            clickable = true,
            viewId = "com.example.app:id/confirm",
            className = "Button",
            text = "确定",
            description = "删除",
        )
        val snapshot = LiveScreenSnapshot(
            snapshotId = "A1",
            packageName = "com.example.app",
            fingerprint = "fp",
            hasSensitiveField = false,
            secureBlocked = false,
            summary = "summary",
            elements = listOf(live),
            width = 1000,
            height = 1000,
            windowPackages = listOf("com.example.app"),
            riskElements = listOf(live),
        )
        val desc = LiveToolPolicy.describe(
            "tap",
            buildJsonObject { put("snapshotId", "A1"); put("elementId", 3) },
            live,
            snapshot,
            "com.example.app",
        )
        assertTrue(desc.riskText.contains("删除"))
        val assessment = SafetyGate().assess(
            desc.actionSummary,
            desc.riskText,
            desc.targetPackage,
            AppSettings(confirmDelete = true),
        )
        assertEquals(RiskLevel.DELETE, assessment.level)
        assertTrue(assessment.mustConfirm)
    }

    // ------------------------------------------------------------------
    // H5: field-scoped selectors + resourceId name boundary
    // ------------------------------------------------------------------

    private fun candidate(
        id: Int,
        text: String = "",
        description: String = "",
        labelHint: String = "",
        viewId: String = "",
        top: Int = 0,
        left: Int = 0,
        checkable: Boolean = false,
        checked: Boolean = false,
        className: String = "android.widget.TextView",
    ): RepeatPolicy.Candidate = RepeatPolicy.Candidate(
        id = id,
        text = text,
        description = description,
        labelHint = labelHint,
        viewId = viewId,
        className = className,
        boundsLeft = left,
        boundsTop = top,
        boundsRight = left + 100,
        boundsBottom = top + 50,
        checkable = checkable,
        checked = checked,
    )

    @Test
    fun h5_textAndDescriptionAreFieldScopedAndResourceIdSuffixNeedsBoundary() {
        val hidden = candidate(id = 1, text = "确定", description = "删除")
        val textOnly = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 1, text = "删除")
        val descOnly = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 1, description = "删除")
        assertFalse("text must not match description", RepeatPolicy.matches(hidden, textOnly))
        assertTrue(RepeatPolicy.matches(hidden, descOnly))

        // description must not match text
        val visibleText = candidate(id = 2, text = "删除", description = "确定")
        assertFalse(RepeatPolicy.matches(visibleText, descOnly))

        // switch labelHint compatibility is restricted to checkable switch targets
        val checkableSwitch = candidate(id = 3, labelHint = "WLAN", checkable = true)
        val plain = candidate(id = 4, labelHint = "WLAN", checkable = false)
        val textWlan = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 1, text = "WLAN")
        assertTrue(RepeatPolicy.matches(checkableSwitch, textWlan))
        assertFalse(RepeatPolicy.matches(plain, textWlan))

        // resourceId suffix requires a name boundary: :id/agree matches agree, disagree does not
        val agree = candidate(id = 5, viewId = "com.example.app:id/agree")
        val disagree = candidate(id = 6, viewId = "com.example.app:id/disagree")
        val agreeAll = candidate(id = 7, viewId = "com.example.app:id/agree_all")
        val idAgree = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 1, resourceId = "agree")
        assertTrue(RepeatPolicy.matches(agree, idAgree))
        assertFalse(RepeatPolicy.matches(disagree, idAgree))
        assertFalse(RepeatPolicy.matches(agreeAll, idAgree))
        assertTrue(
            RepeatPolicy.matches(
                agree,
                RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 1, resourceId = "com.example.app:id/agree"),
            )
        )

        // visual order must not let the opposite "不同意" (description "同意") win text selector 同意
        val opposite = candidate(id = 8, text = "不同意", description = "同意", top = 10)
        val yes = candidate(id = 9, text = "同意", description = "", top = 100)
        val selection = RepeatPolicy.selectTarget(
            listOf(opposite, yes),
            RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 1, text = "同意"),
            emptySet(),
        )
        assertEquals(RepeatPolicy.Selection.Found(yes), selection)
    }

    // ------------------------------------------------------------------
    // H2: contextual row identity, OCR merge, ambiguity stop
    // ------------------------------------------------------------------

    @Test
    fun h2_trackerHandlesShiftedRowsWithStableRowContextAndSamePositionNewRow() {
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 3, text = "删除")
        val tracker = RepeatPolicy.TargetTracker(params)

        val first = rowsSnapshot("A1", listOf("条目A" to 100, "条目B" to 200, "条目C" to 300))
        val candidates1 = first.elements.map { RepeatPolicy.candidateOf(it) }
        val selected1 = tracker.select(candidates1)
        assertTrue(selected1 is RepeatPolicy.Selection.Found)
        assertEquals(100, (selected1 as RepeatPolicy.Selection.Found).candidate.boundsTop)
        tracker.markProcessed()

        // After deleting A, B shifts into A's old coordinates; B must NOT be skipped.
        val shifted = rowsSnapshot("A2", listOf("条目B" to 100, "条目C" to 200))
        val selected2 = tracker.select(shifted.elements.map { RepeatPolicy.candidateOf(it) })
        assertTrue("B shifted up must be selected, got $selected2", selected2 is RepeatPolicy.Selection.Found)
        val b = (selected2 as RepeatPolicy.Selection.Found).candidate
        assertEquals(100, b.boundsTop)
        // The selected row context belongs to "条目B" (id of B's delete button is 14 in 2-row layout: 10 title,11 button? verify via context identity).
        val bIdentity = tracker.selectedIdentity().orEmpty()
        assertTrue(bIdentity.contains("条目B"))
        tracker.markProcessed()

        val shiftedAgain = rowsSnapshot("A3", listOf("条目C" to 100))
        val cProfile = tracker.select(shiftedAgain.elements.map { RepeatPolicy.candidateOf(it) })
        assertTrue(cProfile is RepeatPolicy.Selection.Found)
        assertTrue(tracker.selectedIdentity().orEmpty().contains("条目C"))

        // Same position, different row item must get a NEW identity (not skipped as processed).
        val tracker2 = RepeatPolicy.TargetTracker(params)
        tracker2.select(rowsSnapshot("A1", listOf("条目A" to 100)).elements.map { RepeatPolicy.candidateOf(it) })
        tracker2.markProcessed()
        val replaced = rowsSnapshot("A2", listOf("新条目" to 100))
        val replacedSelection = tracker2.select(replaced.elements.map { RepeatPolicy.candidateOf(it) })
        assertTrue("same-position new row must be selected", replacedSelection is RepeatPolicy.Selection.Found)
        assertTrue(tracker2.selectedIdentity().orEmpty().contains("新条目"))
    }

    @Test
    fun h2_trackerStopsWhenRowsCannotBeReliablyDistinguished() {
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 3, text = "删除")
        val tracker = RepeatPolicy.TargetTracker(params)
        val noTitles = listOf(
            deleteButton(id = 10, top = 100),
            deleteButton(id = 11, top = 200),
            deleteButton(id = 12, top = 300),
        )
        val snap1 = snapshot("A1", noTitles)
        val selected = tracker.select(snap1.elements.map { RepeatPolicy.candidateOf(it) })
        assertTrue(selected is RepeatPolicy.Selection.Found)
        tracker.markProcessed()

        // A removed and B shifted into A's coordinates: cannot tell if this is the old A or a new B.
        val shifted = snapshot(
            "A2",
            listOf(deleteButton(id = 11, top = 100), deleteButton(id = 12, top = 200)),
        )
        assertEquals(
            RepeatPolicy.Selection.None(RepeatPolicy.STOP_TARGET_AMBIGUOUS),
            tracker.select(shifted.elements.map { RepeatPolicy.candidateOf(it) }),
        )

        // Same position with a changed description is also ambiguous (no double-click).
        val tracker2 = RepeatPolicy.TargetTracker(params)
        val original = listOf(deleteButton(id = 20, top = 100, description = "删除A"))
        tracker2.select(snapshot("B1", original).elements.map { RepeatPolicy.candidateOf(it) })
        tracker2.markProcessed()
        val changed = snapshot("B2", listOf(deleteButton(id = 21, top = 100, description = "删除X")))
        assertEquals(
            RepeatPolicy.Selection.None(RepeatPolicy.STOP_TARGET_AMBIGUOUS),
            tracker2.select(changed.elements.map { RepeatPolicy.candidateOf(it) }),
        )
    }

    @Test
    fun h2_mergesTreeAndOcrDuplicatesIntoOneIdentityAndDoesNotClickTwice() {
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 5, text = "删除")
        val tree = deleteButton(id = 10, top = 100)
        val ocr = element(
            id = 20,
            text = "删除",
            className = "ocr",
            left = 502,
            top = 101,
            right = 698,
            bottom = 149,
            source = "ocr",
            clickable = true,
        )
        val tracker = RepeatPolicy.TargetTracker(params)
        val snapshotWithDuplicates = snapshot("A1", listOf(tree, ocr), ocrApplied = true)
        val selection = tracker.select(snapshotWithDuplicates.elements.map { RepeatPolicy.candidateOf(it) })
        assertTrue(selection is RepeatPolicy.Selection.Found)
        assertEquals(10, (selection as RepeatPolicy.Selection.Found).candidate.id)
        tracker.markProcessed()
        // Same tree+OCR duplicate must not be treated as a second unprocessed target.
        val nextSelection = tracker.select(snapshotWithDuplicates.elements.map { RepeatPolicy.candidateOf(it) })
        assertFalse("duplicate tree/OCR target must never be selected again", nextSelection is RepeatPolicy.Selection.Found)

        // Controller end-to-end: only ONE execution happens for a duplicate tree/OCR target.
        val host = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(snapshotWithDuplicates),
                RepeatCaptureOutcome.Ok(snapshotWithDuplicates),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(),
                    screenChanged = true,
                    nextSnapshot = snapshotWithDuplicates,
                ),
            ),
        )
        val result = runBlocking {
            runController(
                base = snapshotWithDuplicates,
                host = host,
                args = repeatArgs(count = 5, snapshotId = "A1"),
            )
        }
        assertEquals(1, host.executedCalls.size)
        assertTrue(result.result is AgentBatchCallResult.Step)
        assertFalse((result.result as AgentBatchCallResult.Step).success)
        assertTrue(
            (result.result as AgentBatchCallResult.Step).errorText.orEmpty().let {
                it.contains("未找到更多匹配目标") || it.contains("无法可靠区分剩余目标")
            },
        )
    }

    @Test
    fun h2_statelessSelectTargetUsesRowContextAndMergesOcrDuplicates() {
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 3, text = "删除")
        val abc = rowsSnapshot("A1", listOf("条目A" to 100, "条目B" to 200, "条目C" to 300))
        val candidatesAbc = abc.elements.map { RepeatPolicy.candidateOf(it) }
        val first = RepeatPolicy.selectTarget(candidatesAbc, params, emptySet())
        assertTrue(first is RepeatPolicy.Selection.Found)
        val a = (first as RepeatPolicy.Selection.Found).candidate
        assertEquals(100, a.boundsTop)
        // Legacy identityKey(selected) as processed must still let shifted B be selected via row context.
        val shifted = rowsSnapshot("A2", listOf("条目B" to 100, "条目C" to 200))
        val second = RepeatPolicy.selectTarget(
            shifted.elements.map { RepeatPolicy.candidateOf(it) },
            params,
            setOf(RepeatPolicy.identityKey(a)),
        )
        assertTrue(second is RepeatPolicy.Selection.Found)
        assertEquals(100, (second as RepeatPolicy.Selection.Found).candidate.boundsTop)

        // Tree + OCR duplicate matches collapse to one target and are not selected again.
        val tree = deleteButton(id = 10, top = 100)
        val ocr = element(
            id = 20,
            text = "删除",
            className = "ocr",
            left = 502,
            top = 101,
            right = 698,
            bottom = 149,
            source = "ocr",
            clickable = true,
        )
        val dup = snapshot("A3", listOf(tree, ocr), ocrApplied = true).elements.map { RepeatPolicy.candidateOf(it) }
        val dupSelected = RepeatPolicy.selectTarget(dup, params, emptySet())
        assertEquals(RepeatPolicy.Selection.Found(dup.first { it.id == 10 }), dupSelected)
        assertEquals(
            RepeatPolicy.Selection.None(RepeatPolicy.STOP_NO_TARGET),
            RepeatPolicy.selectTarget(dup, params, setOf(RepeatPolicy.identityKey(dup.first { it.id == 10 }))),
        )
    }

    @Test
    fun h2_controllerDeletesAThenBAfterShiftWithoutLoopGuardFalseStop() = runBlocking {
        val base = snapshot(
            "D1",
            listOf(
                header("列表页"),
                rowTitle(10, "条目A", 100), deleteButton(11, 100),
                rowTitle(12, "条目B", 200), deleteButton(13, 200),
                rowTitle(14, "条目C", 300), deleteButton(15, 300),
            ),
        )
        val shiftedB = snapshot(
            "D2",
            listOf(
                header("列表页"),
                rowTitle(12, "条目B", 100), deleteButton(13, 100),
                rowTitle(14, "条目C", 200), deleteButton(15, 200),
            ),
        )
        val shiftedC = snapshot(
            "D3",
            listOf(
                header("列表页"),
                rowTitle(14, "条目C", 100), deleteButton(15, 100),
            ),
        )
        val host = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(shiftedB),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = shiftedB),
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = shiftedC),
            ),
        )
        val result = runController(base, host, args = repeatArgs(count = 2, snapshotId = "D1"))
        assertEquals(2, host.executedCalls.size)
        // First target: delete button in row A (id 11); second: row B's own button (id 13).
        assertEquals(11, host.executedCalls[0].arguments["elementId"]?.jsonPrimitive?.content?.toInt())
        assertEquals(13, host.executedCalls[1].arguments["elementId"]?.jsonPrimitive?.content?.toInt())
        val step = result.result as AgentBatchCallResult.Step
        assertTrue(step.success)
        assertTrue(step.actionSummary.contains("完成 2/2 次"))
    }

    // ------------------------------------------------------------------
    // H1: window/page continuity (pure policy + controller anchor)
    // ------------------------------------------------------------------

    private fun preDispatchState(): DispatchCheckState = DispatchCheckState(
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
        contextEvidenceComplete = true,
        expectedContextEvidenceComplete = true,
        windowIdentity = "id=1|title=Main|class=MainActivity",
        expectedWindowIdentity = "id=1|title=Main|class=MainActivity",
        contextHasSemanticEvidence = true,
        phase = DispatchPhase.PRE_DISPATCH,
    )

    @Test
    fun h1_preDispatchRejectsSamePackageNewWindowAndPageContextChange() {
        val base = preDispatchState()
        assertEquals(DispatchDecision.Allow, ActionDispatchPolicy.evaluate(base))

        // Same package + same fingerprint/context, different window identity -> deny.
        val newWindow = base.copy(windowIdentity = "id=2|title=Main|class=MainActivity")
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(newWindow) as DispatchDecision.Deny).kind,
        )
        // Same window, non-target page context changed -> deny.
        val pageChanged = base.copy(pageContextFingerprint = "ctxB")
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(pageChanged) as DispatchDecision.Deny).kind,
        )
        // Missing/unreadable context evidence fails closed.
        val missingContext = base.copy(expectedContextFingerprint = "")
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(missingContext) as DispatchDecision.Deny).kind,
        )
        val incomplete = base.copy(expectedContextEvidenceComplete = false)
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            (ActionDispatchPolicy.evaluate(incomplete) as DispatchDecision.Deny).kind,
        )
    }

    @Test
    fun h1_screenContinuityRejectsNewWindowAndSameActivityPageSwitch() {
        val target = deleteButton(id = 10, top = 100)
        val expected = snapshot(
            id = "D1",
            elements = listOf(header("列表页"), target),
            windowIdentity = "win-A",
        )
        // Same package/layout/fingerprint but a new window -> stale.
        val newWindow = expected.copy(id = "D2A", windowIdentity = "win-B")
        val newWindowResult = ScreenContinuityPolicy.evaluate(expected, newWindow)
        assertTrue(newWindowResult is ScreenContinuityResult.Stale)

        // Same Activity/window switched to another page (non-target controls changed) -> stale.
        val switchedPage = snapshot(
            id = "D2B",
            elements = listOf(header("隐私设置"), target),
            windowIdentity = "win-A",
        )
        val switchResult = ScreenContinuityPolicy.evaluate(expected, switchedPage)
        assertTrue(switchResult is ScreenContinuityResult.Stale)

        // Even if a (hand-built) fingerprint field stayed identical, page context catches it.
        val forgedExpected = expected.copy(fingerprint = "same")
        val forgedCurrent = switchedPage.copy(fingerprint = "same")
        assertTrue(ScreenContinuityPolicy.evaluate(forgedExpected, forgedCurrent) is ScreenContinuityResult.Stale)

        // Same page/window/target -> Same.
        assertTrue(
            ScreenContinuityPolicy.evaluate(
                expected,
                expected.copy(id = "D2C"),
                contextTarget = ElementTargetResolver.specOf(target),
            ) is ScreenContinuityResult.Same,
        )
    }

    @Test
    fun h1_repeatControllerStopsBeforeDispatchOnWindowOrPageChange() = runBlocking {
        val base = rowsSnapshot("D1", listOf("条目A" to 100), headerText = "列表页")
        val newWindow = rowsSnapshot("D2", listOf("条目A" to 100), headerText = "列表页", windowIdentity = "win-2")
        val hostWindow = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(newWindow)),
            executions = mutableListOf(),
        )
        val windowResult = runController(base, hostWindow)
        assertEquals(0, hostWindow.executedCalls.size)
        val windowStep = windowResult.result as AgentBatchCallResult.Step
        assertFalse(windowStep.success)
        assertTrue(windowStep.errorText.orEmpty().contains("界面已切换"))
        assertEquals(0, windowStep.actionsConsumed)

        // Same package/window but page context changed (same Activity page switch) before dispatch.
        val switched = rowsSnapshot("D3", listOf("条目A" to 100), headerText = "其他页面")
        val hostPage = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(switched)),
            executions = mutableListOf(),
        )
        val pageResult = runController(base, hostPage)
        assertEquals(0, hostPage.executedCalls.size)
        val pageStep = pageResult.result as AgentBatchCallResult.Step
        assertFalse(pageStep.success)
        assertTrue(pageStep.errorText.orEmpty().contains("界面已切换"))

        // Post-action page switch in the same window stops the repeat and requires re-observe.
        val postSwitched = rowsSnapshot("D4", listOf("条目A" to 100), headerText = "其他页面")
        val hostPost = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = postSwitched),
            ),
        )
        val postResult = runController(base, hostPost, args = repeatArgs(count = 3, snapshotId = "D1"))
        assertEquals(1, hostPost.executedCalls.size)
        val postStep = postResult.result as AgentBatchCallResult.Step
        assertFalse(postStep.success)
        assertTrue(postStep.actionSummary.contains("界面已切换"))
        assertEquals(1, postStep.actionsConsumed)
    }

    // ------------------------------------------------------------------
    // H3: post-dispatch readback failure stops repeat and clears cache
    // ------------------------------------------------------------------

    @Test
    fun h3_readbackMissingStopsRepeatClearsCacheAndRecordsStep() = runBlocking {
        val base = rowsSnapshot("D1", listOf("条目A" to 100, "条目B" to 200))
        val host = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(postcheck = "动作已执行，回读失败：no window"),
                    screenChanged = null,
                    nextSnapshot = null,
                    readbackMissing = true,
                ),
            ),
        )
        val result = runController(base, host, args = repeatArgs(count = 5, snapshotId = "D1"))
        assertEquals(1, host.executedCalls.size)
        val step = result.result as AgentBatchCallResult.Step
        assertFalse(step.success)
        assertTrue(step.errorText.orEmpty().contains("snapshot_stale"))
        assertTrue(step.actionSummary.contains("动作已派发但无法回读界面"))
        assertEquals(1, step.actionsConsumed)
        // Cache must end cleared so the next model turn cannot verify old pre-action text.
        assertNull(result.latestSnapshots.last())
        assertTrue(result.steps.any { it.result == "failed" && it.iterationPath != null })
    }

    @Test
    fun h3_scrollReadbackFailureStopsAndTogglePostCaptureFailureClearsCache() = runBlocking {
        val base = rowsSnapshot("D1", listOf("条目A" to 100))
        val scrollHost = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "滚动页面 down", postcheck = "动作已执行，回读失败"),
                    screenChanged = null,
                    nextSnapshot = null,
                    readbackMissing = true,
                ),
            ),
        )
        val scrollResult = runController(
            base,
            scrollHost,
            args = repeatArgs(action = "scroll", count = 5, snapshotId = "D1", text = null, direction = "down"),
        )
        assertEquals(1, scrollHost.executedCalls.size)
        assertEquals(1, (scrollResult.result as AgentBatchCallResult.Step).actionsConsumed)
        assertFalse((scrollResult.result as AgentBatchCallResult.Step).success)
        assertNull(scrollResult.latestSnapshots.last())

        // Toggle success needs a follow-up capture; capture error must stop + clear cache.
        val switch = element(
            id = 30,
            text = "WLAN",
            labelHint = "WLAN",
            viewId = "com.example.app:id/wlan",
            checkable = true,
            checked = false,
        )
        val toggleSnap = snapshot("D2", listOf(header("设置"), switch))
        val toggleHost = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(toggleSnap),
                RepeatCaptureOutcome.Error("no window"),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "打开「WLAN」"),
                    screenChanged = true,
                    nextSnapshot = null,
                ),
            ),
        )
        val toggleResult = runController(
            toggleSnap,
            toggleHost,
            args = repeatArgs(action = "set_toggle", count = 2, snapshotId = "D2", text = "WLAN", value = true),
        )
        assertEquals(2, toggleHost.captureCalls)
        assertEquals(1, toggleHost.executedCalls.size)
        val toggleStep = toggleResult.result as AgentBatchCallResult.Step
        assertFalse(toggleStep.success)
        assertTrue(toggleStep.errorText.orEmpty().contains("snapshot_stale"))
        assertNull(toggleResult.latestSnapshots.last())
    }

    // ------------------------------------------------------------------
    // H4: batch snapshot-id validation before rebind
    // ------------------------------------------------------------------

    @Test
    fun h4_batchBindingRejectsArbitraryStaleIdBeforeRebinding() = runBlocking {
        val stale = BatchSnapshotBindingPolicy.bind(
            call = repeatCall(snapshotId = "OLD"),
            decisionSnapshotId = "D1",
            producedSnapshotIds = setOf("D2"),
            currentSnapshotId = "D3",
        )
        assertTrue(stale is BatchCallBinding.Stale)
        assertTrue((stale as BatchCallBinding.Stale).error.contains("snapshot_stale"))

        val fromDecision = BatchSnapshotBindingPolicy.bind(
            call = repeatCall(snapshotId = "D1"),
            decisionSnapshotId = "D1",
            producedSnapshotIds = setOf("D2"),
            currentSnapshotId = "D3",
        )
        val rebound = fromDecision as BatchCallBinding.Execute
        assertEquals("D3", rebound.call.arguments["snapshotId"]?.jsonPrimitive?.content)

        val fromProduced = BatchSnapshotBindingPolicy.bind(
            call = repeatCall(snapshotId = "D2"),
            decisionSnapshotId = "D1",
            producedSnapshotIds = setOf("D2"),
            currentSnapshotId = "D3",
        )
        assertTrue(fromProduced is BatchCallBinding.Execute)
        assertEquals("D3", (fromProduced as BatchCallBinding.Execute).call.arguments["snapshotId"]?.jsonPrimitive?.content)

        // Navigation tools do not carry snapshotId binding.
        val launch = ModelToolCall("nav", "launch_app", buildJsonObject { put("package", "com.android.settings") })
        val navBinding = BatchSnapshotBindingPolicy.bind(launch, "D1", emptySet(), "D3")
        assertTrue(navBinding is BatchCallBinding.Execute)
        assertEquals(launch, (navBinding as BatchCallBinding.Execute).call)
    }

    // ------------------------------------------------------------------
    // M1: OCR elements never break tree continuity / toggle readback
    // ------------------------------------------------------------------

    @Test
    fun m1_ocrElementsIgnoredInContinuityAndToggleReadback() {
        val switchOff = element(
            id = 1,
            text = "WLAN",
            labelHint = "WLAN",
            viewId = "com.example.app:id/wlan",
            className = "android.widget.Switch",
            checkable = true,
            checked = false,
        )
        val switchOn = switchOff.copy(checked = true)
        val ocrText = element(
            id = 50,
            text = "补充说明",
            className = "ocr",
            left = 10,
            top = 200,
            right = 200,
            bottom = 240,
            source = "ocr",
        )
        val previous = snapshot("A1", listOf(switchOff, ocrText), ocrApplied = true)
        val freshTreeOnly = snapshot("A2", listOf(switchOn))
        assertTrue(
            AgentBatchFreshnessPolicy.isContinuous(previous, freshTreeOnly, allowCheckedOnlyChange = true),
        )
        assertFalse(
            AgentBatchFreshnessPolicy.isContinuous(previous, freshTreeOnly, allowCheckedOnlyChange = false),
        )
        // Window identity change is still rejected for checked-only continuity.
        assertFalse(
            AgentBatchFreshnessPolicy.isContinuous(
                previous,
                freshTreeOnly.copy(windowIdentity = "win-2"),
                allowCheckedOnlyChange = true,
            ),
        )
        // OCR-only text changes are not a real page change.
        val previousOtherOcr = snapshot("A3", listOf(switchOff, ocrText.copy(text = "别的 OCR")), ocrApplied = true)
        assertFalse(AgentBatchFreshnessPolicy.postActionScreenChanged(previous, previousOtherOcr))
        // Toggle confirmation readback is Same despite OCR enrichment + checked flip.
        val targetSpec = ElementTargetResolver.specOf(switchOff)
        assertTrue(
            ScreenContinuityPolicy.evaluate(
                expected = previous,
                current = freshTreeOnly,
                ignoreChecked = true,
                contextTarget = targetSpec,
            ) is ScreenContinuityResult.Same,
        )
    }

    // ------------------------------------------------------------------
    // M2: dispatched terminal outcomes consume budget + record step
    // ------------------------------------------------------------------

    @Test
    fun m2_terminalDispatchedActionCountsAndRecordsStepWhilePreDispatchDoesNot() = runBlocking {
        val base = rowsSnapshot("D1", listOf("条目A" to 100))

        val dispatchedHost = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Terminal(
                    outcome = AgentOutcome.Failed("action_uncertain", "动作已派发但结果无法确认"),
                    dispatched = true,
                    step = successStep(summary = "点击「删除」", result = "failed", error = "uncertain"),
                ),
            ),
        )
        val dispatched = runController(base, dispatchedHost, args = repeatArgs(count = 5, snapshotId = "D1"))
        assertTrue(dispatched.result is AgentBatchCallResult.Terminal)
        assertEquals(1, dispatched.budget.actionCount)
        assertEquals(1, dispatched.steps.size)
        val recorded = dispatched.steps.single()
        assertTrue(recorded.iterationPath.orEmpty().contains(".repeat[1]"))
        assertTrue(recorded.actionSummary.contains("repeat tap「删除」 1/5"))

        val preDispatchHost = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Terminal(
                    outcome = AgentOutcome.Cancelled("confirmation_rejected"),
                    dispatched = false,
                    step = null,
                ),
            ),
        )
        val preDispatch = runController(base, preDispatchHost, args = repeatArgs(count = 5, snapshotId = "D1"))
        assertTrue(preDispatch.result is AgentBatchCallResult.Terminal)
        assertEquals(0, preDispatch.budget.actionCount)
        assertTrue(preDispatch.steps.isEmpty())

        // First iteration succeeded, second terminated after dispatch -> both count + both recorded.
        val mixedBase = rowsSnapshot("D1", listOf("条目A" to 100, "条目B" to 200))
        val mixedHost = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(mixedBase),
                RepeatCaptureOutcome.Ok(mixedBase),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = mixedBase),
                RepeatIterationOutcome.Terminal(
                    outcome = AgentOutcome.Failed("protected_app", "后续受保护"),
                    dispatched = true,
                    step = successStep(summary = "点击「删除」", result = "failed", error = "protected"),
                ),
            ),
        )
        val mixed = runController(mixedBase, mixedHost, args = repeatArgs(count = 5, snapshotId = "D1"))
        assertTrue(mixed.result is AgentBatchCallResult.Terminal)
        assertEquals(2, mixed.budget.actionCount)
        assertEquals(2, mixed.steps.size)
        assertTrue(mixed.steps[0].iterationPath.orEmpty().endsWith("repeat[1]"))
        assertTrue(mixed.steps[1].iterationPath.orEmpty().endsWith("repeat[2]"))
    }

    // ------------------------------------------------------------------
    // M3: budget-trimmed repeat grants a finish-only closing turn
    // ------------------------------------------------------------------

    @Test
    fun m3_budgetTrimmedRepeatGrantsFinishOnlyTurnAndRejectsOtherActions() = runBlocking {
        val base = rowsSnapshot("D1", listOf("条目A" to 100, "条目B" to 200))
        val budget = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 2, clock = { 0L })
        val state = AgentLoopState(budget = budget, maxSteps = 1)
        assertTrue(state.beginDecision())
        val host = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(base),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
            ),
        )
        val outcome = runAgentBatch(listOf(repeatCall(count = 5, snapshotId = "D1")), state) { call ->
            runController(base, host, args = call.arguments, state = state, budget = budget).result
        }
        assertEquals(AgentBatchOutcome.Completed(1), outcome)
        assertEquals(2, state.actionCount)
        assertFalse(state.hasDecisionBudget())
        assertTrue(state.canBeginFinishOnlyTurn())

        // Next model decision is allowed only to call finish; ordinary actions are rejected.
        assertTrue(state.beginDecision())
        assertTrue(state.isFinishOnlyTurn)
        val rejected = runAgentBatch(listOf(tapCall(11, snapshotId = "D1")), state) {
            throw AssertionError("ordinary action must be rejected in finish-only turn")
        }
        assertTrue(rejected is AgentBatchOutcome.Stopped)
        assertEquals("max_steps", (rejected as AgentBatchOutcome.Stopped).outcome.let { it as AgentOutcome.Failed }.code)

        // Fresh state flow: finish in the closing turn is accepted.
        val budget2 = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 2, clock = { 0L })
        val state2 = AgentLoopState(budget = budget2, maxSteps = 1)
        assertTrue(state2.beginDecision())
        val host2 = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(base),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
            ),
        )
        val trimmed = runAgentBatch(listOf(repeatCall(count = 5, snapshotId = "D1")), state2) { call ->
            runController(base, host2, args = call.arguments, state = state2, budget = budget2).result
        }
        assertTrue(trimmed is AgentBatchOutcome.Completed)
        assertTrue(state2.canBeginFinishOnlyTurn())
        assertTrue(state2.beginDecision())
        val finishOutcome = runAgentBatch(listOf(finishCall("已完成")), state2) {
            throw AssertionError("finish is not an action")
        }
        assertTrue(finishOutcome is AgentBatchOutcome.Finish)
        assertEquals(0, (finishOutcome as AgentBatchOutcome.Finish).executedInBatch)

        // M3 round 2: a later ordinary action in the SAME batch after a budget-trimmed repeat
        // is not executed, but the batch ends cleanly (not max_steps) and preserves the single
        // finish-only closing turn for the next model decision.
        val budget3 = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 2, clock = { 0L })
        val state3 = AgentLoopState(budget = budget3)
        assertTrue(state3.beginDecision())
        val host3 = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(base),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
            ),
        )
        val executedInSameBatch = mutableListOf<String>()
        val sameBatch = runAgentBatch(
            listOf(repeatCall(count = 5, snapshotId = "D1"), tapCall(11, snapshotId = "D1")),
            state3,
        ) { call ->
            executedInSameBatch += call.name
            if (call.name == "repeat") {
                runController(base, host3, args = call.arguments, state = state3, budget = budget3).result
            } else {
                throw AssertionError("later ordinary action must not execute after budget trim")
            }
        }
        assertTrue("same batch after trim must end cleanly, got $sameBatch", sameBatch is AgentBatchOutcome.Completed)
        assertEquals(1, (sameBatch as AgentBatchOutcome.Completed).executedInBatch)
        assertEquals(1, (sameBatch as AgentBatchOutcome.Completed).skippedByLimit)
        assertEquals(listOf("repeat"), executedInSameBatch)
        assertTrue(state3.hasDecisionBudget())
        assertTrue(state3.isFinishOnlyPending)
        assertTrue(state3.beginDecision())
        assertTrue(state3.isFinishOnlyTurn)
        val finishAfterTrim = runAgentBatch(listOf(finishCall("已完成")), state3) {
            throw AssertionError("finish is not an action")
        }
        assertTrue(finishAfterTrim is AgentBatchOutcome.Finish)
        assertEquals(0, (finishAfterTrim as AgentBatchOutcome.Finish).executedInBatch)

        // Same-batch finish after a budget-trimmed repeat is handled directly.
        val budget4 = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 2, clock = { 0L })
        val state4 = AgentLoopState(budget = budget4)
        assertTrue(state4.beginDecision())
        val host4 = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(base),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
            ),
        )
        val executedInFinishBatch = mutableListOf<String>()
        val finishBatch = runAgentBatch(
            listOf(repeatCall(count = 5, snapshotId = "D1"), finishCall("已完成")),
            state4,
        ) { call ->
            executedInFinishBatch += call.name
            if (call.name == "repeat") {
                runController(base, host4, args = call.arguments, state = state4, budget = budget4).result
            } else {
                throw AssertionError("finish is not executed as an action")
            }
        }
        assertTrue(finishBatch is AgentBatchOutcome.Finish)
        assertEquals(1, (finishBatch as AgentBatchOutcome.Finish).executedInBatch)
        assertEquals("已完成", finishBatch.call.arguments["summary"]?.jsonPrimitive?.content)
        assertEquals(listOf("repeat"), executedInFinishBatch)

        // In the closing turn, another ordinary action is still rejected with max_steps.
        val budget5 = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 2, clock = { 0L })
        val state5 = AgentLoopState(budget = budget5)
        assertTrue(state5.beginDecision())
        val host5 = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(base),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
            ),
        )
        runAgentBatch(listOf(repeatCall(count = 5, snapshotId = "D1")), state5) { call ->
            runController(base, host5, args = call.arguments, state = state5, budget = budget5).result
        }
        assertTrue(state5.hasDecisionBudget())
        assertTrue(state5.beginDecision())
        assertTrue(state5.isFinishOnlyTurn)
        val closingRejected = runAgentBatch(listOf(tapCall(11, snapshotId = "D1")), state5) {
            throw AssertionError("ordinary action must be rejected in the finish-only closing turn")
        }
        assertTrue(closingRejected is AgentBatchOutcome.Stopped)
        assertEquals("max_steps", (closingRejected as AgentBatchOutcome.Stopped).outcome.let { it as AgentOutcome.Failed }.code)
    }

    // ------------------------------------------------------------------
    // M4: LoopGuard failure reset, set_toggle participation, real toggle flag
    // ------------------------------------------------------------------

    @Test
    fun m4_failedRepeatIterationResetsLoopGuardAndSetToggleParticipates() = runBlocking {
        val guard = LoopGuard()
        val tapArgs1 = buildJsonObject { put("elementId", 1) }
        val tapArgs2 = buildJsonObject { put("elementId", 2) }
        assertFalse(guard.observe("tap", tapArgs1, success = true, screenChanged = false).stop)
        assertFalse(guard.observe("tap", tapArgs2, success = true, screenChanged = false).stop)
        // Controller failure must reset the no-progress window (third unchanged tap would otherwise stop).
        val base = rowsSnapshot("D1", listOf("条目A" to 100))
        val host = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(result = "failed", error = "snapshot_stale"),
                    screenChanged = false,
                ),
            ),
        )
        runController(base, host, args = repeatArgs(count = 2, snapshotId = "D1"), guard = guard)
        val afterReset = guard.observe(
            "tap",
            buildJsonObject { put("elementId", 3) },
            success = true,
            screenChanged = false,
        )
        assertFalse("failed iteration must reset LoopGuard no-progress window", afterReset.stop)

        // set_toggle now participates in repeated-action / no-progress detection.
        val setToggleGuard = LoopGuard()
        val toggleArgs = buildJsonObject { put("elementId", 5); put("value", true) }
        val verdicts = (1..3).map {
            setToggleGuard.observe("set_toggle", toggleArgs, success = true, screenChanged = true)
        }
        assertTrue("set_toggle must participate in LoopGuard detection", verdicts.any { it.stop })
    }

    @Test
    fun m4_repeatReportsRealToggleFlagOnlyForActualCheckableTargets() = runBlocking {
        val nonCheckableBase = rowsSnapshot("D1", listOf("条目A" to 100))
        val nonToggleHost = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(nonCheckableBase),
                RepeatCaptureOutcome.Ok(nonCheckableBase),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(),
                    screenChanged = true,
                    nextSnapshot = nonCheckableBase,
                ),
            ),
        )
        val nonToggle = runController(nonCheckableBase, nonToggleHost, args = repeatArgs(count = 1, snapshotId = "D1"))
        val nonToggleStep = nonToggle.result as AgentBatchCallResult.Step
        assertTrue(nonToggleStep.success)
        assertFalse("repeat tap on a normal button must not report toggleAction", nonToggleStep.toggleAction)

        val switch = element(
            id = 40,
            text = "WLAN",
            labelHint = "WLAN",
            viewId = "com.example.app:id/wlan",
            className = "android.widget.Switch",
            checkable = true,
            checked = false,
        )
        val toggleBase = snapshot("D1", listOf(header("设置"), switch))
        val togglePost = snapshot("D1", listOf(header("设置"), switch.copy(checked = true)))
        val toggleHost = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(toggleBase),
                RepeatCaptureOutcome.Ok(toggleBase),
                RepeatCaptureOutcome.Ok(togglePost),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "打开「WLAN」"),
                    screenChanged = true,
                    nextSnapshot = null,
                ),
            ),
        )
        val toggled = runController(
            toggleBase,
            toggleHost,
            args = repeatArgs(action = "set_toggle", count = 1, snapshotId = "D1", text = "WLAN", value = true),
        )
        val toggledStep = toggled.result as AgentBatchCallResult.Step
        assertTrue(toggledStep.success)
        assertTrue(toggledStep.toggleAction)
    }

    // ------------------------------------------------------------------
    // B2: all matched risk categories (second review)
    // ------------------------------------------------------------------

    @Test
    fun b2_allMatchedRiskCategoriesRequireConfirmationAndBindApprovalKey() {
        val sendButton = element(
            id = 50,
            text = "发送",
            description = "发送到账号",
            viewId = "com.example.app:id/send",
            clickable = true,
        )
        val gate = SafetyGate()
        val sendOnly = AppSettings(
            confirmSend = true,
            confirmSecurity = false,
            confirmChange = false,
            confirmDelete = false,
            confirmMoney = false,
        )
        val sendOnlyAssessment = gate.assess("点击「发送」", sendButton.riskLabel, "com.example.app", sendOnly)
        assertEquals(RiskLevel.SECURITY, sendOnlyAssessment.level)
        assertEquals(setOf(RiskLevel.SEND, RiskLevel.SECURITY), sendOnlyAssessment.matchedRisks)
        assertTrue("confirmSend=true must not be bypassed by SECURITY text", sendOnlyAssessment.mustConfirm)

        val securityOnly = sendOnly.copy(confirmSend = false, confirmSecurity = true)
        val securityAssessment = gate.assess("点击「发送」", sendButton.riskLabel, "com.example.app", securityOnly)
        assertEquals(RiskLevel.SECURITY, securityAssessment.level)
        assertTrue(securityAssessment.mustConfirm)

        val bothOff = sendOnly.copy(confirmSend = false, confirmSecurity = false)
        val noneAssessment = gate.assess("点击「发送」", sendButton.riskLabel, "com.example.app", bothOff)
        assertEquals(RiskLevel.SECURITY, noneAssessment.level)
        assertFalse("both send/security confirmations off and no other risk", noneAssessment.mustConfirm)

        // Workflow policy grants are evaluated per matched category.
        val policySendRequired = gate.assess(
            "点击「发送」", sendButton.riskLabel, "com.example.app", sendOnly.copy(confirmSend = false),
            WorkflowPolicy(sendGranted = false, securityGranted = true, changeGranted = true),
        )
        assertTrue(policySendRequired.mustConfirm)
        val policySecurityRequired = gate.assess(
            "点击「发送」", sendButton.riskLabel, "com.example.app", sendOnly.copy(confirmSecurity = false),
            WorkflowPolicy(sendGranted = true, securityGranted = false, changeGranted = true),
        )
        assertTrue(policySecurityRequired.mustConfirm)
        val policyAllGranted = gate.assess(
            "点击「发送」", sendButton.riskLabel, "com.example.app", sendOnly.copy(confirmSend = false, confirmSecurity = false),
            WorkflowPolicy(sendGranted = true, securityGranted = true, changeGranted = true),
        )
        assertFalse(policyAllGranted.mustConfirm)

        // Repeat selector/risk path sees the same complete label and categories.
        val candidate = RepeatPolicy.candidateOf(sendButton)
        assertTrue(RepeatPolicy.matches(candidate, RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 1, text = "发送")))
        assertTrue(sendButton.riskLabel.contains("发送到账号"))

        // Approval signature/fingerprint includes EVERY matched category: a SECURITY-only grant
        // cannot authorize the combined SECURITY+SEND action.
        val securityOnlyAssessment = gate.assess("点击按钮", "账号", "com.example.app", bothOff)
        val signatureArgs = buildJsonObject { put("elementId", 50) }
        val combinedSig = confirmationSignature(
            tool = "tap", targetPackage = "com.example.app", actionSummary = "点击「发送」", args = signatureArgs,
            riskLevel = sendOnlyAssessment.riskSignature, pageIdentity = "page", targetFingerprint = "target",
        )
        val securitySig = confirmationSignature(
            tool = "tap", targetPackage = "com.example.app", actionSummary = "点击「发送」", args = signatureArgs,
            riskLevel = securityOnlyAssessment.riskSignature, pageIdentity = "page", targetFingerprint = "target",
        )
        assertTrue(sendOnlyAssessment.riskSignature.contains("SEND"))
        assertTrue(sendOnlyAssessment.riskSignature.contains("SECURITY"))
        assertFalse("combined risk signature must differ from lower-risk approval", combinedSig == securitySig)
        val ledger = ApprovalLedger()
        ledger.approve(securitySig)
        assertFalse(ledger.isApproved(combinedSig))

        // Live/external approval binds the same full risk key.
        val snap = snapshot("A1", listOf(sendButton))
        val liveArgs = buildJsonObject { put("snapshotId", "A1"); put("elementId", 50) }
        val lowerRiskApproval = ExternalToolApproval(
            callId = "c1", tool = "tap", arguments = liveArgs,
            snapshotId = "A1", fingerprint = snap.fingerprint, packageName = "com.example.app",
            elementId = 50, elementLabel = "发送", riskLevel = securityOnlyAssessment.riskSignature,
            targetFingerprint = "target", targetElementId = 50, windowIdentity = snap.windowIdentity,
        )
        assertFalse(
            externalApprovalAllowsExecution(
                sendOnlyAssessment, lowerRiskApproval, "c1", "tap", liveArgs, "com.example.app",
                snap, 50, "发送", "target", 50,
            ),
        )
        val fullRiskApproval = lowerRiskApproval.copy(riskLevel = sendOnlyAssessment.riskSignature)
        assertTrue(
            externalApprovalAllowsExecution(
                sendOnlyAssessment, fullRiskApproval, "c1", "tap", liveArgs, "com.example.app",
                snap, 50, "发送", "target", 50,
            ),
        )
    }

    // ------------------------------------------------------------------
    // H6: window identity in approval reuse (second review)
    // ------------------------------------------------------------------

    @Test
    fun h6_windowIdentityBindsApprovalSignatureLedgerAndExternalApproval() {
        val elements = listOf(header("列表页"), deleteButton(id = 10, top = 100))
        val snap1 = snapshot(
            id = "D1", elements = elements,
            windowIdentity = "id=1|title=列表|class=MainActivity", fingerprint = "same-fp",
        )
        val snap2 = snapshot(
            id = "D2", elements = elements,
            windowIdentity = "id=2|title=列表|class=MainActivity", fingerprint = "same-fp",
        )
        assertEquals(snap1.fingerprint, snap2.fingerprint)
        assertTrue(approvalPageIdentity(snap1) != approvalPageIdentity(snap2))
        assertTrue(approvalPageIdentity(snap1).contains("id=1|title=列表|class=MainActivity"))

        val tapArgs = buildJsonObject { put("snapshotId", "D1"); put("elementId", 10) }
        val assessment = RiskAssessment(RiskLevel.DELETE, "涉及删除", mustConfirm = true)
        fun signatureFor(snapshot: UiSnapshot): String = confirmationSignature(
            tool = "tap",
            targetPackage = snapshot.packageName,
            actionSummary = "点击「删除」",
            args = tapArgs,
            riskLevel = assessment.riskSignature,
            pageIdentity = approvalPageIdentity(snapshot),
            targetFingerprint = "delete-target",
        )
        val ledger = ApprovalLedger()
        val window1Signature = signatureFor(snap1)
        ledger.approve(window1Signature)
        // Failed attempt (click failed before dispatch) keeps the approval for the same window.
        assertTrue(ledger.isApproved(window1Signature))
        val window2Signature = signatureFor(snap2)
        assertTrue(window1Signature != window2Signature)
        assertFalse("same-package/same-layout new window must not reuse old approval", ledger.isApproved(window2Signature))

        // External/Live approval matching includes the original window identity even when the
        // snapshot id and fingerprint are identical across both windows.
        val approval = ExternalToolApproval(
            callId = "c1", tool = "tap", arguments = tapArgs,
            snapshotId = snap1.id, fingerprint = snap1.fingerprint, packageName = snap1.packageName,
            elementId = 10, elementLabel = "删除", riskLevel = assessment.riskSignature,
            targetFingerprint = "delete-target", targetElementId = 10, windowIdentity = snap1.windowIdentity,
        )
        assertTrue(
            externalApprovalAllowsExecution(
                assessment, approval, "c1", "tap", tapArgs, snap1.packageName,
                snap1, 10, "删除", "delete-target", 10,
            ),
        )
        val sameSnapshotOtherWindow = snap1.copy(windowIdentity = snap2.windowIdentity)
        assertFalse(
            externalApprovalAllowsExecution(
                assessment, approval, "c1", "tap", tapArgs, snap1.packageName,
                sameSnapshotOtherWindow, 10, "删除", "delete-target", 10,
            ),
        )
        val live1 = LiveScreenSummary.fromSnapshot(snap1)
        val live2 = LiveScreenSummary.fromSnapshot(snap2)
        assertEquals(snap1.windowIdentity, live1.windowIdentity)
        assertTrue(live1.windowIdentity != live2.windowIdentity)
    }

    // ------------------------------------------------------------------
    // H7: context identity uniqueness + stable action identities (second review)
    // ------------------------------------------------------------------

    @Test
    fun h7_duplicateARowsStopAmbiguousInsteadOfSkippingToB() = runBlocking {
        val base = snapshot(
            "A1",
            listOf(
                header("列表页"),
                rowTitle(10, "条目A", 100), deleteButton(11, 100),
                rowTitle(12, "条目A", 200), deleteButton(13, 200),
                rowTitle(14, "条目B", 300), deleteButton(15, 300),
            ),
        )
        val afterFirst = snapshot(
            "A2",
            listOf(
                header("列表页"),
                rowTitle(12, "条目A", 100), deleteButton(13, 100),
                rowTitle(14, "条目B", 200), deleteButton(15, 200),
            ),
        )
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 3, text = "删除")
        // Even without a shift, the second A shares the processed identity; tracker must stop.
        val tracker = RepeatPolicy.TargetTracker(params)
        val firstSelection = tracker.select(base.elements.map { RepeatPolicy.candidateOf(it) })
        assertTrue(firstSelection is RepeatPolicy.Selection.Found)
        assertEquals(11, (firstSelection as RepeatPolicy.Selection.Found).candidate.id)
        tracker.markProcessed()
        assertEquals(
            RepeatPolicy.Selection.None(RepeatPolicy.STOP_TARGET_AMBIGUOUS),
            tracker.select(base.elements.map { RepeatPolicy.candidateOf(it) }),
        )

        val host = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(afterFirst),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = afterFirst),
            ),
        )
        val result = runController(base, host, args = repeatArgs(count = 3, snapshotId = "A1"))
        assertEquals(1, host.executedCalls.size)
        assertEquals(11, host.executedCalls[0].arguments["elementId"]?.jsonPrimitive?.content?.toInt())
        val step = result.result as AgentBatchCallResult.Step
        assertFalse(step.success)
        assertTrue(step.errorText.orEmpty().contains("无法可靠区分剩余目标"))
        assertEquals(1, step.actionsConsumed)
        // Row B's delete button (id 15) was never clicked or skipped into.
        assertFalse(host.executedCalls.any { it.arguments["elementId"]?.jsonPrimitive?.content?.toInt() == 15 })
    }

    @Test
    fun h7_mutableLabelChangeKeepsStableIdentityAndDoesNotClickFirstRowAgain() = runBlocking {
        val title1 = rowTitle(10, "商品1", 100)
        val fav1Before = element(
            id = 11, text = "收藏", viewId = "com.example.app:id/fav_button",
            left = 700, top = 100, right = 900, bottom = 150, clickable = true,
        )
        val title2 = rowTitle(20, "商品2", 200)
        val fav2 = element(
            id = 21, text = "收藏", viewId = "com.example.app:id/fav_button",
            left = 700, top = 200, right = 900, bottom = 250, clickable = true,
        )
        val base = snapshot("D1", listOf(header("收藏列表"), title1, fav1Before, title2, fav2))
        val afterFirst = snapshot(
            "D2",
            listOf(header("收藏列表"), title1, fav1Before.copy(text = "已收藏"), title2, fav2),
        )
        val afterBoth = snapshot(
            "D3",
            listOf(header("收藏列表"), title1, fav1Before.copy(text = "已收藏"), title2, fav2.copy(text = "已收藏")),
        )
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 3, resourceId = "fav_button")
        val baseCandidates = base.elements.map { RepeatPolicy.candidateOf(it) }
        val afterCandidates = afterFirst.elements.map { RepeatPolicy.candidateOf(it) }
        val beforeCandidate = baseCandidates.first { it.id == 11 }
        val afterCandidate = afterCandidates.first { it.id == 11 }
        assertEquals(
            RepeatPolicy.contextualIdentityKey(beforeCandidate, baseCandidates, params),
            RepeatPolicy.contextualIdentityKey(afterCandidate, afterCandidates, params),
        )

        val host = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(afterFirst),
                RepeatCaptureOutcome.Ok(afterBoth),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "点击「收藏」"),
                    screenChanged = true,
                    nextSnapshot = afterFirst,
                ),
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "点击「收藏」"),
                    screenChanged = true,
                    nextSnapshot = afterBoth,
                ),
            ),
        )
        val result = runController(
            base, host,
            args = repeatArgs(count = 3, snapshotId = "D1", text = null, resourceId = "fav_button"),
        )
        // Row 1's label changed 收藏→已收藏 but keeps its identity, so it is skipped; row 2 is
        // clicked next instead of re-clicking row 1 (which would undo the first favorite).
        assertEquals(
            listOf(11, 21),
            host.executedCalls.map { it.arguments["elementId"]!!.jsonPrimitive.content.toInt() },
        )
        val step = result.result as AgentBatchCallResult.Step
        assertFalse(step.success)
        assertTrue(step.errorText.orEmpty().contains("未找到更多匹配目标"))
        assertEquals(2, step.actionsConsumed)
    }

    // ------------------------------------------------------------------
    // H8: noop set_toggle progress vs real repeated toggle (second review)
    // ------------------------------------------------------------------

    private fun syncSwitch(id: Int, top: Int, checked: Boolean): ScreenElement = element(
        id = id,
        text = "同步",
        viewId = "com.example.app:id/sync_switch",
        className = "android.widget.Switch",
        left = 700, top = top, right = 900, bottom = top + 50,
        checkable = true,
        checked = checked,
        clickable = true,
    )

    @Test
    fun h8_noopToggleIterationsDoNotTriggerLoopAndFourthSwitchExecutes() = runBlocking {
        val baseElements = mutableListOf(header("同步设置"))
        baseElements += rowTitle(10, "项目1", 100); baseElements += syncSwitch(11, 100, checked = true)
        baseElements += rowTitle(12, "项目2", 200); baseElements += syncSwitch(13, 200, checked = true)
        baseElements += rowTitle(14, "项目3", 300); baseElements += syncSwitch(15, 300, checked = true)
        baseElements += rowTitle(16, "项目4", 400); baseElements += syncSwitch(17, 400, checked = false)
        val base = snapshot("D1", baseElements)
        val finalSnap = snapshot("D2", baseElements.map { if (it.id == 17) it.copy(checked = true) else it })

        val executions = mutableListOf<RepeatIterationOutcome>()
        repeat(3) {
            executions += RepeatIterationOutcome.Step(
                step = successStep(
                    summary = "「同步」已是开启状态，无需操作",
                    postcheck = "现场回读 checked=true，未点击",
                ),
                screenChanged = false,
                nextSnapshot = null,
                noOp = true,
            )
        }
        executions += RepeatIterationOutcome.Step(
            step = successStep(summary = "打开「同步」"),
            screenChanged = true,
            nextSnapshot = finalSnap,
        )
        val host = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(base),
            ),
            executions = executions,
        )
        val result = runController(
            base, host,
            args = repeatArgs(action = "set_toggle", count = 4, snapshotId = "D1", text = "同步", value = true),
        )
        assertEquals(4, host.executedCalls.size)
        assertEquals(listOf(11, 13, 15, 17), host.executedCalls.map { it.arguments["elementId"]!!.jsonPrimitive.content.toInt() })
        val step = result.result as AgentBatchCallResult.Step
        assertTrue(step.success)
        assertNull("noop iterations must not trigger loop_detected", step.loopStopMessage)
        assertTrue(step.actionSummary.contains("完成 4/4 次"))

        // A real repeated set_toggle still participates in no-progress loop detection.
        val normalGuard = LoopGuard()
        val toggleArgs = buildJsonObject { put("elementId", 77); put("value", true) }
        val verdicts = (1..3).map {
            normalGuard.observe("set_toggle", toggleArgs, success = true, screenChanged = false)
        }
        assertTrue("real repeated no-change set_toggle must still be detected", verdicts.last().stop)
    }

    // ------------------------------------------------------------------
    // H1: scroll page-chrome anchor (second review)
    // ------------------------------------------------------------------

    private fun scrollPageSnapshot(
        id: String,
        headerText: String,
        items: List<String>,
        windowIdentity: String = "win-1",
    ): UiSnapshot {
        val elements = mutableListOf(
            header(headerText, id = 1),
            element(
                id = 2, text = "推荐", className = "android.widget.TextView",
                left = 10, top = 50, right = 200, bottom = 90, clickable = false,
            ),
            element(
                id = 3, viewId = "com.example.app:id/list",
                className = "androidx.recyclerview.widget.RecyclerView",
                left = 0, top = 100, right = 1000, bottom = 900,
                clickable = true, scrollable = true,
            ),
            element(
                id = 4, text = "首页", className = "android.widget.Button",
                left = 10, top = 920, right = 200, bottom = 980, clickable = true,
            ),
        )
        items.forEachIndexed { index, text ->
            val top = 120 + index * 100
            elements += element(
                id = 20 + index, text = text, className = "android.widget.TextView",
                left = 20, top = top, right = 500, bottom = top + 60, clickable = false,
            )
        }
        return snapshot(id = id, elements = elements, windowIdentity = windowIdentity)
    }

    @Test
    fun h1_scrollUsesPageChromeAnchorAndStopsOnSameActivityPageSwitch() = runBlocking {
        val s1 = scrollPageSnapshot("S1", "列表页", listOf("条目1", "条目2"))
        val s2 = scrollPageSnapshot("S2", "列表页", listOf("条目3", "条目4"))
        val s3 = scrollPageSnapshot("S3", "列表页", listOf("条目5", "条目6"))
        // Normal scrolling changes list content/scroll position but not page chrome → continues.
        val scrollHost = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(s1),
                RepeatCaptureOutcome.Ok(s2),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = s2),
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = s3),
            ),
        )
        val scrollResult = runController(
            s1, scrollHost,
            args = repeatArgs(action = "scroll", count = 2, snapshotId = "S1", text = null, direction = "down"),
        )
        assertEquals(2, scrollHost.executedCalls.size)
        val scrollStep = scrollResult.result as AgentBatchCallResult.Step
        assertTrue(scrollStep.success)
        assertTrue(scrollStep.actionSummary.contains("完成 2/2 次"))

        // Same window/same Activity switched to another page (chrome changed) → stop before next scroll.
        val switched = scrollPageSnapshot("P3", "设置页", listOf("条目3", "条目4"))
        val switchHost = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(s1),
                RepeatCaptureOutcome.Ok(switched),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = s2),
            ),
        )
        val switchResult = runController(
            s1, switchHost,
            args = repeatArgs(action = "scroll", count = 3, snapshotId = "S1", text = null, direction = "down"),
        )
        assertEquals(1, switchHost.executedCalls.size)
        val switchStep = switchResult.result as AgentBatchCallResult.Step
        assertFalse(switchStep.success)
        assertTrue(switchStep.actionSummary.contains("界面已切换"))
        assertEquals(1, switchStep.actionsConsumed)

        // Page switch in the post-action readback also stops scroll.
        val postSwitchHost = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(s1)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = switched),
            ),
        )
        val postSwitchResult = runController(
            s1, postSwitchHost,
            args = repeatArgs(action = "scroll", count = 3, snapshotId = "S1", text = null, direction = "down"),
        )
        assertEquals(1, postSwitchHost.executedCalls.size)
        val postStep = postSwitchResult.result as AgentBatchCallResult.Step
        assertFalse(postStep.success)
        assertTrue(postStep.errorText.orEmpty().contains("界面已切换"))
    }

    // ------------------------------------------------------------------
    // M4: all failure stop branches reset LoopGuard (second review)
    // ------------------------------------------------------------------

    @Test
    fun m4_captureFailureAndTargetAmbiguityResetLoopGuardForNextAction() = runBlocking {
        fun noProgressArgs(id: Int): JsonObject = buildJsonObject { put("elementId", id) }
        val guard = LoopGuard()
        assertFalse(guard.observe("tap", noProgressArgs(101), success = true, screenChanged = false).stop)
        assertFalse(guard.observe("tap", noProgressArgs(102), success = true, screenChanged = false).stop)
        val base = rowsSnapshot("D1", listOf("条目A" to 100))
        val captureFailHost = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Error("no window")),
            executions = mutableListOf(),
        )
        val captureFail = runController(base, captureFailHost, guard = guard)
        assertFalse((captureFail.result as AgentBatchCallResult.Step).success)
        val afterCaptureFail = guard.observe("tap", noProgressArgs(103), success = true, screenChanged = false)
        assertFalse("capture failure must reset LoopGuard no-progress window", afterCaptureFail.stop)

        val guard2 = LoopGuard()
        assertFalse(guard2.observe("tap", noProgressArgs(201), success = true, screenChanged = false).stop)
        assertFalse(guard2.observe("tap", noProgressArgs(202), success = true, screenChanged = false).stop)
        val ambBase = snapshot(
            "D1",
            listOf(header("列表页"), deleteButton(20, 100), deleteButton(21, 200)),
        )
        val ambShifted = snapshot(
            "D2",
            listOf(header("列表页"), deleteButton(21, 100)),
        )
        val ambHost = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(ambBase),
                RepeatCaptureOutcome.Ok(ambShifted),
            ),
            executions = mutableListOf(
                // screenChanged=null leaves the two pre-existing no-progress counts untouched.
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = null, nextSnapshot = ambShifted),
            ),
        )
        val ambResult = runController(ambBase, ambHost, guard = guard2)
        val ambStep = ambResult.result as AgentBatchCallResult.Step
        assertFalse(ambStep.success)
        assertTrue(ambStep.errorText.orEmpty().contains("无法可靠区分剩余目标"))
        val afterAmbiguity = guard2.observe("tap", noProgressArgs(203), success = true, screenChanged = false)
        assertFalse("target ambiguity stop must reset LoopGuard no-progress window", afterAmbiguity.stop)
    }

    // ------------------------------------------------------------------
    // H7: dynamic row count changes keep stable identity (third review)
    // ------------------------------------------------------------------

    @Test
    fun h7_dynamicCountChangeDoesNotReclickFirstRowAndProcessesSecond() = runBlocking {
        fun favRow(
            titleId: Int,
            favId: Int,
            countId: Int,
            title: String,
            favText: String,
            count: String,
            top: Int,
        ): List<ScreenElement> = listOf(
            element(
                id = titleId, text = title, viewId = "com.example.app:id/row_title",
                left = 20, top = top, right = 400, bottom = top + 50, clickable = false,
            ),
            element(
                id = favId, text = favText, viewId = "com.example.app:id/fav_button",
                left = 700, top = top, right = 900, bottom = top + 50, clickable = true,
            ),
            element(
                id = countId, text = count, viewId = "com.example.app:id/fav_count",
                left = 910, top = top + 5, right = 990, bottom = top + 45, clickable = false,
            ),
        )

        val base = snapshot(
            "D1",
            listOf(header("收藏列表")) +
                favRow(10, 11, 12, "商品1", "收藏", "12", 100) +
                favRow(20, 21, 22, "商品2", "收藏", "12", 200),
        )
        val afterFirst = snapshot(
            "D2",
            listOf(header("收藏列表")) +
                favRow(10, 11, 12, "商品1", "已收藏", "13", 100) +
                favRow(20, 21, 22, "商品2", "收藏", "12", 200),
        )
        val afterBoth = snapshot(
            "D3",
            listOf(header("收藏列表")) +
                favRow(10, 11, 12, "商品1", "已收藏", "13", 100) +
                favRow(20, 21, 22, "商品2", "已收藏", "13", 200),
        )
        val host = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(afterFirst),
                RepeatCaptureOutcome.Ok(afterBoth),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "点击「收藏」"),
                    screenChanged = true,
                    nextSnapshot = afterFirst,
                ),
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "点击「收藏」"),
                    screenChanged = true,
                    nextSnapshot = afterBoth,
                ),
            ),
        )
        val result = runController(
            base, host,
            args = repeatArgs(count = 3, snapshotId = "D1", text = null, resourceId = "fav_button"),
        )
        // Count 12→13 must not change row identity: first row is skipped after its label changed
        // to 已收藏, second row is clicked, then no more target remains.
        assertEquals(
            listOf(11, 21),
            host.executedCalls.map { it.arguments["elementId"]!!.jsonPrimitive.content.toInt() },
        )
        val step = result.result as AgentBatchCallResult.Step
        assertFalse(step.success)
        assertTrue(step.errorText.orEmpty().contains("未找到更多匹配目标"))
        assertEquals(2, step.actionsConsumed)
    }

    @Test
    fun h7_dynamicOnlyRowsWithoutStableContextStopAmbiguous() = runBlocking {
        fun countOnlyRow(favId: Int, countId: Int, count: String, top: Int): List<ScreenElement> = listOf(
            element(
                id = favId, text = "收藏", viewId = "com.example.app:id/fav_button",
                left = 700, top = top, right = 900, bottom = top + 50, clickable = true,
            ),
            element(
                id = countId, text = count, viewId = "com.example.app:id/fav_count",
                left = 910, top = top + 5, right = 990, bottom = top + 45, clickable = false,
            ),
        )

        val base = snapshot(
            "D1",
            listOf(header("收藏列表")) +
                countOnlyRow(11, 12, "12", 100) +
                countOnlyRow(21, 22, "12", 200),
        )
        val afterFirst = snapshot(
            "D2",
            listOf(header("收藏列表")) +
                countOnlyRow(11, 12, "13", 100).map { if (it.id == 11) it.copy(text = "已收藏") else it } +
                countOnlyRow(21, 22, "12", 200),
        )
        val host = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(afterFirst),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "点击「收藏」"),
                    screenChanged = true,
                    nextSnapshot = afterFirst,
                ),
            ),
        )
        val result = runController(
            base, host,
            args = repeatArgs(count = 3, snapshotId = "D1", text = null, resourceId = "fav_button"),
        )
        // No stable row title/id: both rows share one identity, so after the first click the
        // tracker must stop as ambiguous instead of guessing the next row or re-clicking row 1.
        assertEquals(1, host.executedCalls.size)
        val step = result.result as AgentBatchCallResult.Step
        assertFalse(step.success)
        assertTrue(step.errorText.orEmpty().contains("无法可靠区分剩余目标"))
        assertEquals(1, step.actionsConsumed)
    }

    // ------------------------------------------------------------------
    // H1: scroll folded container label and radio-tab checked changes (third review)
    // ------------------------------------------------------------------

    @Test
    fun h1_scrollIgnoresScrollContainerDerivedLabelHintChanges() = runBlocking {
        fun titledScrollSnapshot(id: String, firstVisibleTitle: String): UiSnapshot = snapshot(
            id = id,
            elements = listOf(
                element(
                    id = 1, text = "列表页", className = "android.widget.TextView",
                    left = 10, top = 20, right = 500, bottom = 70, clickable = false,
                ),
                // Scrollable container without its own text: the accessibility service folds a
                // labelHint from the first visible non-interactive child title.
                element(
                    id = 2, text = "", description = "", labelHint = firstVisibleTitle,
                    viewId = "com.example.app:id/list",
                    className = "androidx.recyclerview.widget.RecyclerView",
                    left = 0, top = 100, right = 1000, bottom = 900,
                    clickable = true, scrollable = true,
                ),
                element(
                    id = 3, text = firstVisibleTitle, className = "android.widget.TextView",
                    left = 20, top = 120, right = 600, bottom = 180, clickable = false,
                ),
                element(
                    id = 4, text = "条目X", className = "android.widget.TextView",
                    left = 20, top = 220, right = 600, bottom = 280, clickable = false,
                ),
            ),
            windowIdentity = "win-scroll",
        )
        val s1 = titledScrollSnapshot("S1", "首个可见标题A")
        val s2 = titledScrollSnapshot("S2", "首个可见标题B")
        val host = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(s1),
                RepeatCaptureOutcome.Ok(s2),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = s2),
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = s2),
            ),
        )
        val result = runController(
            s1, host,
            args = repeatArgs(action = "scroll", count = 2, snapshotId = "S1", text = null, direction = "down"),
        )
        assertEquals(2, host.executedCalls.size)
        val step = result.result as AgentBatchCallResult.Step
        assertTrue(step.success)
        assertTrue(step.actionSummary.contains("完成 2/2 次"))
    }

    @Test
    fun h1_scrollStopsOnRadioTabCheckedChangeOnly() = runBlocking {
        fun radioPage(id: String, recommendationChecked: Boolean): UiSnapshot = snapshot(
            id = id,
            elements = listOf(
                element(
                    id = 1, text = "推荐", checkable = true, checked = recommendationChecked,
                    viewId = "com.example.app:id/tab_recommend",
                    className = "android.widget.RadioButton",
                    left = 10, top = 20, right = 180, bottom = 70, clickable = true,
                ),
                element(
                    id = 2, text = "关注", checkable = true, checked = !recommendationChecked,
                    viewId = "com.example.app:id/tab_follow",
                    className = "android.widget.RadioButton",
                    left = 200, top = 20, right = 370, bottom = 70, clickable = true,
                ),
                element(
                    id = 3, text = "", viewId = "com.example.app:id/list",
                    className = "androidx.recyclerview.widget.RecyclerView",
                    left = 0, top = 100, right = 1000, bottom = 900,
                    clickable = true, scrollable = true,
                ),
                element(
                    id = 4, text = "内容", className = "android.widget.TextView",
                    left = 20, top = 120, right = 600, bottom = 180, clickable = false,
                ),
            ),
            windowIdentity = "win-scroll",
        )
        val pageA = radioPage("P1", recommendationChecked = true)
        val pageB = radioPage("P2", recommendationChecked = false)

        // Pre-round page switch: first scroll runs on page A, the next round observes page B
        // (only radio checked states changed) and must stop before scrolling page B.
        val preSwitchHost = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(pageA),
                RepeatCaptureOutcome.Ok(pageB),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = pageA),
            ),
        )
        val preSwitch = runController(
            pageA, preSwitchHost,
            args = repeatArgs(action = "scroll", count = 3, snapshotId = "P1", text = null, direction = "down"),
        )
        assertEquals(1, preSwitchHost.executedCalls.size)
        val preStep = preSwitch.result as AgentBatchCallResult.Step
        assertFalse(preStep.success)
        assertTrue(preStep.actionSummary.contains("界面已切换"))
        assertEquals(1, preStep.actionsConsumed)

        // Post-action readback detects the checked-only page switch and stops immediately.
        val postSwitchHost = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(pageA)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = pageB),
            ),
        )
        val postSwitch = runController(
            pageA, postSwitchHost,
            args = repeatArgs(action = "scroll", count = 3, snapshotId = "P1", text = null, direction = "down"),
        )
        assertEquals(1, postSwitchHost.executedCalls.size)
        val postStep = postSwitch.result as AgentBatchCallResult.Step
        assertFalse(postStep.success)
        assertTrue(postStep.errorText.orEmpty().contains("界面已切换"))
    }

    // ------------------------------------------------------------------
    // H7/H1 (fifth review): adaptive-width no-title rows + scroll content target
    // ------------------------------------------------------------------

    @Test
    fun h7_fifthReview_noTitleAdaptiveWidthFavoriteStopsAmbiguousInsteadOfReclickingFirstRow() = runBlocking {
        fun adaptiveRow(
            favId: Int,
            favText: String,
            left: Int,
            top: Int,
            right: Int,
        ): ScreenElement = element(
            id = favId, text = favText, viewId = "com.example.app:id/fav_button",
            left = left, top = top, right = right, bottom = top + 50, clickable = true,
        )
        val base = snapshot(
            "D1",
            listOf(
                header("收藏列表"),
                adaptiveRow(11, "收藏", 700, 100, 760),
                adaptiveRow(21, "收藏", 700, 200, 760),
            ),
        )
        // After row 1 becomes 已收藏 its button widens (700..760 → 620..900): bounds changed,
        // identityKey/processedBounds no longer match. Without a stable title the tracker must
        // stop as ambiguous instead of clicking row 2 or re-clicking row 1.
        val afterFirst = snapshot(
            "D2",
            listOf(
                header("收藏列表"),
                adaptiveRow(11, "已收藏", 620, 100, 900),
                adaptiveRow(21, "收藏", 700, 200, 760),
            ),
        )
        val host = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base), RepeatCaptureOutcome.Ok(afterFirst)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "点击「收藏」"),
                    screenChanged = true,
                    nextSnapshot = afterFirst,
                ),
            ),
        )
        val result = runController(
            base, host,
            args = repeatArgs(count = 3, snapshotId = "D1", text = null, resourceId = "fav_button"),
        )
        assertEquals(1, host.executedCalls.size)
        assertEquals(11, host.executedCalls[0].arguments["elementId"]?.jsonPrimitive?.content?.toInt())
        val step = result.result as AgentBatchCallResult.Step
        assertFalse(step.success)
        assertTrue(step.errorText.orEmpty().contains("无法可靠区分剩余目标"))
        assertEquals(1, step.actionsConsumed)
    }

    @Test
    fun h7_fifthReview_hintAndLabelHintNeverBecomeRowPrimaryIdentifier() {
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_TAP, count = 3, resourceId = "fav_button")
        fun candidate(id: Int, top: Int): RepeatPolicy.Candidate = RepeatPolicy.candidateOf(
            element(
                id = id, text = "收藏", viewId = "com.example.app:id/fav_button",
                left = 700, top = top, right = 900, bottom = top + 50, clickable = true,
            )
        )
        val row1 = candidate(11, 100)
        val row2 = candidate(21, 200)
        // A same-row node carrying only hint/labelHint (no stable text/description).
        val hintSibling = RepeatPolicy.candidateOf(
            element(
                id = 12, labelHint = "辅助提示", className = "android.widget.TextView",
                left = 20, top = 100, right = 300, bottom = 150, clickable = false,
            )
        )
        val candidates = listOf(row1, hintSibling, row2)
        val key1 = RepeatPolicy.contextualIdentityKey(row1, candidates, params)
        assertFalse("hint/labelHint must not become a row primary token", key1.contains("辅助提示"))
        // Without a stable primary both rows fall back to bounds identity; tracker stops after
        // processing the first one (ambiguous), never treating the hint as a stable title.
        val tracker = RepeatPolicy.TargetTracker(params)
        val selected = tracker.select(candidates)
        assertTrue(selected is RepeatPolicy.Selection.Found)
        tracker.markProcessed()
        assertEquals(
            RepeatPolicy.Selection.None(RepeatPolicy.STOP_TARGET_AMBIGUOUS),
            tracker.select(candidates),
        )
    }

    @Test
    fun h7_fifthReview_noTitleSingleCountOneCompletesNormally() = runBlocking {
        val base = snapshot(
            "D1",
            listOf(header("收藏列表"), element(
                id = 11, text = "收藏", viewId = "com.example.app:id/fav_button",
                left = 700, top = 100, right = 760, bottom = 150, clickable = true,
            )),
        )
        val host = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "点击「收藏」"),
                    screenChanged = true,
                    nextSnapshot = base,
                ),
            ),
        )
        val result = runController(
            base, host,
            args = repeatArgs(count = 1, snapshotId = "D1", text = null, resourceId = "fav_button"),
        )
        assertEquals(1, host.executedCalls.size)
        val step = result.result as AgentBatchCallResult.Step
        assertTrue(step.success)
        assertTrue(step.actionSummary.contains("完成 1/1 次"))
    }

    // ------------------------------------------------------------------
    // H7/H1 (fourth review): hidden count node identity + horizontal tab bar scroll
    // ------------------------------------------------------------------

    @Test
    fun h7_hiddenCountNodeAppearingKeepsRowIdentityAndProcessesSecondRow() = runBlocking {
        fun favRow(
            titleId: Int,
            favId: Int,
            countId: Int?,
            title: String,
            favText: String,
            count: String?,
            top: Int,
        ): List<ScreenElement> = buildList {
            add(
                element(
                    id = titleId, text = title, viewId = "com.example.app:id/row_title",
                    left = 20, top = top, right = 400, bottom = top + 50, clickable = false,
                )
            )
            add(
                element(
                    id = favId, text = favText, viewId = "com.example.app:id/fav_button",
                    left = 700, top = top, right = 900, bottom = top + 50, clickable = true,
                )
            )
            if (countId != null && count != null) {
                add(
                    element(
                        id = countId, text = count, viewId = "com.example.app:id/fav_count",
                        left = 910, top = top + 5, right = 990, bottom = top + 45, clickable = false,
                    )
                )
            }
        }

        // Row 1 has NO fav_count node before the click; row 2 starts with count 0.
        val base = snapshot(
            "D1",
            listOf(header("收藏列表")) +
                favRow(10, 11, null, "商品1", "收藏", null, 100) +
                favRow(20, 21, 22, "商品2", "收藏", "0", 200),
        )
        // Clicking row 1 changes its button to 已收藏 AND inserts a new fav_count=1 node.
        val afterFirst = snapshot(
            "D2",
            listOf(header("收藏列表")) +
                favRow(10, 11, 12, "商品1", "已收藏", "1", 100) +
                favRow(20, 21, 22, "商品2", "收藏", "0", 200),
        )
        val afterBoth = snapshot(
            "D3",
            listOf(header("收藏列表")) +
                favRow(10, 11, 12, "商品1", "已收藏", "1", 100) +
                favRow(20, 21, 22, "商品2", "已收藏", "1", 200),
        )
        val host = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(base),
                RepeatCaptureOutcome.Ok(afterFirst),
                RepeatCaptureOutcome.Ok(afterBoth),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "点击「收藏」"),
                    screenChanged = true,
                    nextSnapshot = afterFirst,
                ),
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "点击「收藏」"),
                    screenChanged = true,
                    nextSnapshot = afterBoth,
                ),
            ),
        )
        val result = runController(
            base, host,
            args = repeatArgs(count = 3, snapshotId = "D1", text = null, resourceId = "fav_button"),
        )
        assertEquals(
            listOf(11, 21),
            host.executedCalls.map { it.arguments["elementId"]!!.jsonPrimitive.content.toInt() },
        )
        val step = result.result as AgentBatchCallResult.Step
        assertFalse(step.success)
        assertTrue(step.errorText.orEmpty().contains("未找到更多匹配目标"))
        assertEquals(2, step.actionsConsumed)
    }

    @Test
    fun h7_fourthReview_noStablePrimaryWithNodeAppearanceStopsAmbiguous() = runBlocking {
        fun rowWithoutTitle(favId: Int, countId: Int?, favText: String, count: String?, top: Int): List<ScreenElement> =
            buildList {
                add(
                    element(
                        id = favId, text = favText, viewId = "com.example.app:id/fav_button",
                        left = 700, top = top, right = 900, bottom = top + 50, clickable = true,
                    )
                )
                if (countId != null && count != null) {
                    add(
                        element(
                            id = countId, text = count, viewId = "com.example.app:id/fav_count",
                            left = 910, top = top + 5, right = 990, bottom = top + 45, clickable = false,
                        )
                    )
                }
            }

        val base = snapshot(
            "D1",
            listOf(header("收藏列表")) +
                rowWithoutTitle(11, null, "收藏", null, 100) +
                rowWithoutTitle(21, 22, "收藏", "0", 200),
        )
        val afterFirst = snapshot(
            "D2",
            listOf(header("收藏列表")) +
                rowWithoutTitle(11, 12, "已收藏", "1", 100) +
                rowWithoutTitle(21, 22, "收藏", "0", 200),
        )
        val host = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base), RepeatCaptureOutcome.Ok(afterFirst)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(
                    step = successStep(summary = "点击「收藏」"),
                    screenChanged = true,
                    nextSnapshot = afterFirst,
                ),
            ),
        )
        val result = runController(
            base, host,
            args = repeatArgs(count = 3, snapshotId = "D1", text = null, resourceId = "fav_button"),
        )
        assertEquals(1, host.executedCalls.size)
        val step = result.result as AgentBatchCallResult.Step
        assertFalse(step.success)
        assertTrue(step.errorText.orEmpty().contains("无法可靠区分剩余目标"))
        assertEquals(1, step.actionsConsumed)
    }

    @Test
    fun h1_fourthReview_verticalListPlusHorizontalTabBarDetectsCheckedSwitchAndAllowsScroll() = runBlocking {
        fun tabbedPage(
            id: String,
            recommendChecked: Boolean,
            items: List<String>,
            listId: Int = 200,
        ): UiSnapshot {
            val elements = mutableListOf<ScreenElement>()
            elements += element(
                id = 100, viewId = "com.example.app:id/tab_bar",
                className = "android.widget.HorizontalScrollView",
                left = 0, top = 0, right = 1000, bottom = 90,
                clickable = true, scrollable = true,
            )
            elements += element(
                id = 101, text = "推荐", checkable = true, checked = recommendChecked,
                viewId = "com.example.app:id/tab_recommend",
                className = "android.widget.RadioButton",
                left = 10, top = 15, right = 180, bottom = 75, clickable = true,
            )
            elements += element(
                id = 102, text = "关注", checkable = true, checked = !recommendChecked,
                viewId = "com.example.app:id/tab_follow",
                className = "android.widget.RadioButton",
                left = 200, top = 15, right = 370, bottom = 75, clickable = true,
            )
            elements += element(
                id = 103, text = "热榜", checkable = true, checked = false,
                viewId = "com.example.app:id/tab_hot",
                className = "android.widget.RadioButton",
                left = 390, top = 15, right = 560, bottom = 75, clickable = true,
            )
            elements += element(
                id = listId, viewId = "com.example.app:id/list",
                className = "androidx.recyclerview.widget.RecyclerView",
                left = 0, top = 100, right = 1000, bottom = 900,
                clickable = true, scrollable = true,
            )
            items.forEachIndexed { index, text ->
                val top = 120 + index * 100
                elements += element(
                    id = 210 + index, text = text, className = "android.widget.TextView",
                    left = 20, top = top, right = 600, bottom = top + 60, clickable = false,
                )
            }
            return snapshot(id = id, elements = elements, windowIdentity = "win-tabs")
        }

        val s1 = tabbedPage("S1", recommendChecked = true, items = listOf("内容1", "内容2"), listId = 200)
        val s2 = tabbedPage("S2", recommendChecked = true, items = listOf("内容3", "内容4"), listId = 205)
        val s3 = tabbedPage("S3", recommendChecked = true, items = listOf("内容5", "内容6"), listId = 207)
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_SCROLL, count = 2, direction = "down")
        val s1Context = RepeatPolicy.pageContext(s1.elements.map { RepeatPolicy.candidateOf(it) }, params)
        assertFalse(s1Context.ambiguous)
        // Horizontal tab bar (id 100) appears BEFORE the vertical list (id 200): the policy must
        // point at the CONTENT list container, never the first scrollable node (tab bar).
        assertEquals(200, s1Context.scrollTargetElementId)

        // Normal vertical scrolling: list content changes, tab bar unchanged → continues.
        val scrollHost = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(s1),
                RepeatCaptureOutcome.Ok(s2),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = s2),
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = s3),
            ),
        )
        val scrollResult = runController(
            s1, scrollHost,
            args = repeatArgs(action = "scroll", count = 2, snapshotId = "S1", text = null, direction = "down"),
        )
        assertEquals(2, scrollHost.executedCalls.size)
        // Each round uses the CONTENT container elementId from THAT round's fresh snapshot
        // (200 then 205), never the horizontal tab bar (id 100).
        assertEquals(
            listOf(200, 205),
            scrollHost.executedCalls.map { it.arguments["elementId"]?.jsonPrimitive?.content?.toInt() },
        )
        assertEquals("down", scrollHost.executedCalls[0].arguments["direction"]?.jsonPrimitive?.content)
        val scrollStep = scrollResult.result as AgentBatchCallResult.Step
        assertTrue(scrollStep.success)
        assertTrue(scrollStep.actionSummary.contains("完成 2/2 次"))

        // Same window/Activity switches only the tab checked state + list content:
        // pre-round capture sees the new tab selection and stops before scrolling the new page.
        val pageA = tabbedPage("P1", recommendChecked = true, items = listOf("甲1", "甲2"))
        val pageB = tabbedPage("P2", recommendChecked = false, items = listOf("乙1", "乙2"))
        val preSwitchHost = FakeHost(
            captures = mutableListOf(
                RepeatCaptureOutcome.Ok(pageA),
                RepeatCaptureOutcome.Ok(pageB),
            ),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = pageA),
            ),
        )
        val preSwitch = runController(
            pageA, preSwitchHost,
            args = repeatArgs(action = "scroll", count = 3, snapshotId = "P1", text = null, direction = "down"),
        )
        assertEquals(1, preSwitchHost.executedCalls.size)
        assertEquals(200, preSwitchHost.executedCalls[0].arguments["elementId"]?.jsonPrimitive?.content?.toInt())
        val preStep = preSwitch.result as AgentBatchCallResult.Step
        assertFalse(preStep.success)
        assertTrue(preStep.actionSummary.contains("界面已切换"))
        assertEquals(1, preStep.actionsConsumed)

        // Post-action readback sees the checked-only tab switch and stops immediately.
        val postSwitchHost = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(pageA)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(summary = "滚动页面 down"), screenChanged = true, nextSnapshot = pageB),
            ),
        )
        val postSwitch = runController(
            pageA, postSwitchHost,
            args = repeatArgs(action = "scroll", count = 3, snapshotId = "P1", text = null, direction = "down"),
        )
        assertEquals(1, postSwitchHost.executedCalls.size)
        assertEquals(200, postSwitchHost.executedCalls[0].arguments["elementId"]?.jsonPrimitive?.content?.toInt())
        val postStep = postSwitch.result as AgentBatchCallResult.Step
        assertFalse(postStep.success)
        assertTrue(postStep.errorText.orEmpty().contains("界面已切换"))
    }

    @Test
    fun h1_fourthReview_multipleIndistinguishableScrollContainersStopConservatively() = runBlocking {
        fun twoListPage(id: String): UiSnapshot = snapshot(
            id = id,
            elements = listOf(
                header("双列表页"),
                element(
                    id = 10, viewId = "com.example.app:id/list_left",
                    className = "androidx.recyclerview.widget.RecyclerView",
                    left = 0, top = 100, right = 480, bottom = 900,
                    clickable = true, scrollable = true,
                ),
                element(
                    id = 11, text = "左1", className = "android.widget.TextView",
                    left = 20, top = 120, right = 300, bottom = 180, clickable = false,
                ),
                element(
                    id = 12, text = "左2", className = "android.widget.TextView",
                    left = 20, top = 220, right = 300, bottom = 280, clickable = false,
                ),
                element(
                    id = 20, viewId = "com.example.app:id/list_right",
                    className = "androidx.recyclerview.widget.RecyclerView",
                    left = 520, top = 100, right = 1000, bottom = 900,
                    clickable = true, scrollable = true,
                ),
                element(
                    id = 21, text = "右1", className = "android.widget.TextView",
                    left = 540, top = 120, right = 820, bottom = 180, clickable = false,
                ),
                element(
                    id = 22, text = "右2", className = "android.widget.TextView",
                    left = 540, top = 220, right = 820, bottom = 280, clickable = false,
                ),
            ),
            windowIdentity = "win-two-lists",
        )
        val base = twoListPage("S1")
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_SCROLL, count = 2, direction = "down")
        assertTrue(
            RepeatPolicy.pageContext(base.elements.map { RepeatPolicy.candidateOf(it) }, params).ambiguous,
        )
        val host = FakeHost(captures = mutableListOf(), executions = mutableListOf())
        val result = runController(
            base, host,
            args = repeatArgs(action = "scroll", count = 2, snapshotId = "S1", text = null, direction = "down"),
        )
        assertEquals(0, host.executedCalls.size)
        val step = result.result as AgentBatchCallResult.Step
        assertFalse(step.success)
        assertTrue(step.errorText.orEmpty().contains("无法可靠区分页面滚动容器角色"))
        assertEquals(0, step.actionsConsumed)
    }

    @Test
    fun h1_fifthReview_scrollWithoutContentContainerStopsAmbiguous() = runBlocking {
        // Only a horizontal scrollable tab strip exists; there is no CONTENT scroll container to
        // bind, so scroll must stop conservatively rather than falling back to the tab bar.
        val base = snapshot(
            "S1",
            listOf(
                element(
                    id = 100, viewId = "com.example.app:id/tab_bar",
                    className = "android.widget.HorizontalScrollView",
                    left = 0, top = 0, right = 1000, bottom = 90,
                    clickable = true, scrollable = true,
                ),
                element(
                    id = 101, text = "推荐", checkable = true, checked = true,
                    viewId = "com.example.app:id/tab_recommend",
                    className = "android.widget.RadioButton",
                    left = 10, top = 15, right = 180, bottom = 75, clickable = true,
                ),
                element(
                    id = 102, text = "关注", checkable = true, checked = false,
                    viewId = "com.example.app:id/tab_follow",
                    className = "android.widget.RadioButton",
                    left = 200, top = 15, right = 370, bottom = 75, clickable = true,
                ),
            ),
            windowIdentity = "win-tabs-only",
        )
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_SCROLL, count = 2, direction = "down")
        val context = RepeatPolicy.pageContext(base.elements.map { RepeatPolicy.candidateOf(it) }, params)
        assertTrue(context.ambiguous)
        assertNull(context.scrollTargetElementId)
        val host = FakeHost(captures = mutableListOf(), executions = mutableListOf())
        val result = runController(
            base, host,
            args = repeatArgs(action = "scroll", count = 2, snapshotId = "S1", text = null, direction = "down"),
        )
        assertEquals(0, host.executedCalls.size)
        val step = result.result as AgentBatchCallResult.Step
        assertFalse(step.success)
        assertTrue(step.errorText.orEmpty().contains("无法可靠区分页面滚动容器角色"))
        assertEquals(0, step.actionsConsumed)
    }

    // ------------------------------------------------------------------
    // M3: finish-only closing turn strictness and preserved hint (third review)
    // ------------------------------------------------------------------

    @Test
    fun m3_finishOnlyTurnRejectsEmptyTextAndOrdinaryCalls() = runBlocking {
        fun trimmedState(): Pair<AgentLoopState, AgentTaskBudget> {
            val budget = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 2, clock = { 0L })
            return AgentLoopState(budget = budget) to budget
        }
        val base = rowsSnapshot(
            "D1",
            listOf("条目A" to 100, "条目B" to 200, "条目C" to 300, "条目D" to 400),
        )

        val (stateText, budgetText) = trimmedState()
        assertTrue(stateText.beginDecision())
        val hostText = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base), RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
            ),
        )
        runAgentBatch(listOf(repeatCall(count = 5, snapshotId = "D1")), stateText) { call ->
            runController(base, hostText, args = call.arguments, state = stateText, budget = budgetText).result
        }
        assertTrue(stateText.beginDecision())
        assertTrue(stateText.isFinishOnlyTurn)
        // Pure text and empty responses must fail max_steps, never Success.
        val pureText = stateText.emptyDecisionOutcome("任务已经完成")
        assertTrue(pureText is AgentOutcome.Failed)
        assertEquals("max_steps", (pureText as AgentOutcome.Failed).code)
        val empty = stateText.emptyDecisionOutcome("")
        assertTrue(empty is AgentOutcome.Failed)
        assertEquals("max_steps", (empty as AgentOutcome.Failed).code)

        // Ordinary tool call in the closing turn is rejected before execution (no side effect).
        val executed = mutableListOf<String>()
        val rejected = runAgentBatch(listOf(tapCall(11, snapshotId = "D1")), stateText) { call ->
            executed += call.name
            AgentBatchCallResult.Step(true, "should not run")
        }
        assertTrue(rejected is AgentBatchOutcome.Stopped)
        val rejectedOutcome = (rejected as AgentBatchOutcome.Stopped).outcome
        assertTrue(rejectedOutcome is AgentOutcome.Failed)
        assertEquals("max_steps", (rejectedOutcome as AgentOutcome.Failed).code)
        assertTrue(executed.isEmpty())

        // finish in the closing turn is accepted and its evidence is verified against the base snapshot.
        val (stateFinish, budgetFinish) = trimmedState()
        assertTrue(stateFinish.beginDecision())
        val hostFinish = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base), RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
            ),
        )
        runAgentBatch(listOf(repeatCall(count = 5, snapshotId = "D1")), stateFinish) { call ->
            runController(base, hostFinish, args = call.arguments, state = stateFinish, budget = budgetFinish).result
        }
        assertTrue(stateFinish.beginDecision())
        assertTrue(stateFinish.isFinishOnlyTurn)
        val finishBatch = runAgentBatch(
            listOf(finishCall("已完成", evidence = "条目A")),
            stateFinish,
        ) { throw AssertionError("finish is not executed as an action") }
        assertTrue(finishBatch is AgentBatchOutcome.Finish)
        assertEquals(0, (finishBatch as AgentBatchOutcome.Finish).executedInBatch)
        val finishCall = finishBatch.call
        val evidenceSnap = rowsSnapshot(
            "D2",
            listOf("条目A" to 100, "条目B" to 200),
        )
        val verified = stateFinish.finishOutcome(
            argumentSummary = finishCall.arguments["summary"]?.jsonPrimitive?.content,
            decisionText = null,
            evidence = finishCall.arguments["evidence"]?.jsonPrimitive?.content,
            fresh = null,
            base = evidenceSnap,
            executedInBatch = finishBatch.executedInBatch,
        )
        assertTrue(verified.verified)
        val unverified = stateFinish.finishOutcome(
            argumentSummary = "已完成",
            decisionText = null,
            evidence = "不存在的证据",
            fresh = null,
            base = evidenceSnap,
            executedInBatch = 0,
        )
        assertFalse(unverified.verified)
    }

    @Test
    fun m3_budgetTrimBatchSummaryPreservesFinishOnlyHintWithMultipleSuccesses() = runBlocking {
        val budget = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 3, clock = { 0L })
        val state = AgentLoopState(budget = budget)
        assertTrue(state.beginDecision())
        val base = rowsSnapshot(
            "D1",
            listOf("条目A" to 100, "条目B" to 200, "条目C" to 300, "条目D" to 400),
        )
        val host = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base), RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
            ),
        )
        val executed = mutableListOf<String>()
        val outcome = runAgentBatch(
            listOf(tapCall(11, snapshotId = "D1"), repeatCall(count = 5, snapshotId = "D1")),
            state,
        ) { call ->
            executed += call.name
            if (call.name == "repeat") {
                runController(base, host, args = call.arguments, state = state, budget = budget).result
            } else {
                AgentBatchCallResult.Step(
                    success = true,
                    actionSummary = "点击「条目A」",
                    actionsConsumed = 1,
                )
            }
        }
        assertTrue(outcome is AgentBatchOutcome.Completed)
        assertEquals(listOf("tap", "repeat"), executed)
        assertEquals(3, state.actionCount)
        assertTrue(state.isFinishOnlyPending)
        val summary = state.lastResult.orEmpty()
        assertTrue("summary must keep all successes: $summary", summary.contains("成功 2 项"))
        assertTrue("summary must preserve finish-only hint: $summary", summary.contains("仅允许调用 finish"))
        assertTrue(state.beginDecision())
        assertTrue(state.isFinishOnlyTurn)

        // Same-batch ordinary action after trim was already covered: hint retained, not executed.
        val budget2 = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 2, clock = { 0L })
        val state2 = AgentLoopState(budget = budget2)
        assertTrue(state2.beginDecision())
        val host2 = FakeHost(
            captures = mutableListOf(RepeatCaptureOutcome.Ok(base), RepeatCaptureOutcome.Ok(base)),
            executions = mutableListOf(
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
                RepeatIterationOutcome.Step(step = successStep(), screenChanged = true, nextSnapshot = base),
            ),
        )
        val executed2 = mutableListOf<String>()
        val outcome2 = runAgentBatch(
            listOf(repeatCall(count = 5, snapshotId = "D1"), tapCall(11, snapshotId = "D1")),
            state2,
        ) { call ->
            executed2 += call.name
            if (call.name == "repeat") {
                runController(base, host2, args = call.arguments, state = state2, budget = budget2).result
            } else {
                throw AssertionError("ordinary action after budget trim must not execute")
            }
        }
        assertTrue(outcome2 is AgentBatchOutcome.Completed)
        assertEquals(listOf("repeat"), executed2)
        assertTrue(state2.lastResult.orEmpty().contains("仅允许调用 finish"))
        assertTrue(state2.isFinishOnlyPending)
    }

    // ------------------------------------------------------------------
    // L1: Live schema completely filters repeat
    // ------------------------------------------------------------------

    @Test
    fun l1_liveSchemaRejectsRepeatInSpecValidateAndNormalize() {
        assertNull(LiveToolSchema.spec("repeat"))
        val args = repeatArgs(snapshotId = "A1", text = "删除")
        assertNotNull(LiveToolSchema.validate("repeat", args))
        assertTrue(LiveToolSchema.validateAndNormalize("repeat", args) is dev.droidcue.app.provider.ToolArgumentValidator.Result.Invalid)
        val names = LiveToolSchema.functionDeclarations().map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertFalse(names.contains("repeat"))
    }
}
