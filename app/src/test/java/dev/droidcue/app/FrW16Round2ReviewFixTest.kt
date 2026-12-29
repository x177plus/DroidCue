package dev.droidcue.app

import dev.droidcue.app.accessibility.ApprovedTargetPolicy
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.AgentTaskBudget
import dev.droidcue.app.agent.WorkflowAiRepairRunner
import dev.droidcue.app.agent.WorkflowRepairActionFact
import dev.droidcue.app.agent.WorkflowRepairActionOutcome
import dev.droidcue.app.agent.WorkflowRepairArgPolicy
import dev.droidcue.app.agent.WorkflowRepairCallResult
import dev.droidcue.app.agent.WorkflowRepairCallbacks
import dev.droidcue.app.agent.WorkflowRepairCapture
import dev.droidcue.app.agent.WorkflowRepairHost
import dev.droidcue.app.agent.WorkflowRepairLoopController
import dev.droidcue.app.agent.WorkflowRepairOutcome
import dev.droidcue.app.agent.WorkflowRepairPreflight
import dev.droidcue.app.agent.WorkflowRepairPreflightPolicy
import dev.droidcue.app.agent.WorkflowRepairPrompt
import dev.droidcue.app.agent.WorkflowRepairRequest
import dev.droidcue.app.agent.WorkflowRepairScreenPolicy
import dev.droidcue.app.agent.WorkflowRepairTargetPolicy
import dev.droidcue.app.agent.WorkflowRepairTools
import dev.droidcue.app.agent.WorkflowRepairVerification
import dev.droidcue.app.agent.WorkflowRepairVerifyContext
import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.RunRecord
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.record.RecordedElementInfo
import dev.droidcue.app.record.RecordedStepBuilder
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.PointActionKind
import dev.droidcue.app.safety.RiskAssessment
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.ScrollExecutionPolicy
import dev.droidcue.app.safety.ScrollGesturePolicy
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SwipePathPolicy
import dev.droidcue.app.safety.SwipeTargetIdentity
import dev.droidcue.app.safety.WorkflowRepairOriginalRisk
import dev.droidcue.app.safety.WorkflowRepairRiskPolicy
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.workflow.AiRepairDraftBuilder
import dev.droidcue.app.workflow.AiRepairRecordCodec
import dev.droidcue.app.workflow.RepairableFailureKind
import dev.droidcue.app.workflow.WorkflowFallbackPolicy
import dev.droidcue.app.workflow.WorkflowFallbackResolution
import dev.droidcue.app.workflow.WorkflowFallbackSession
import dev.droidcue.app.workflow.WorkflowFallbackState
import dev.droidcue.app.workflow.WorkflowRepairLiveRiskPolicy
import dev.droidcue.app.workflow.WorkflowRepairVerifyPolicy
import dev.droidcue.app.workflow.WorkflowRunStepRecords
import dev.droidcue.app.workflow.WorkflowTargetPolicy
import dev.droidcue.app.workflow.WorkflowTargetLookup
import dev.droidcue.app.workflow.WorkflowToggleReplayPolicy
import dev.droidcue.app.workflow.WorkflowValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrW16Round2ReviewFixTest {
    private fun snapshot(
        id: String = "s1",
        pageText: String = "设置 WLAN 显示",
        packageName: String = "com.android.settings",
        elements: List<ScreenElement> = emptyList(),
        secureBlocked: Boolean = false,
        secureProbed: Boolean = true,
        fingerprint: String = "fp-$id",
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
        secureBlocked = secureBlocked,
        secureProbed = secureProbed,
    )

    private fun element(
        id: Int = 1,
        text: String = "",
        description: String = "",
        viewId: String = "",
        className: String = "android.widget.TextView",
        checkable: Boolean = false,
        checked: Boolean = false,
        clickable: Boolean = false,
        editable: Boolean = false,
        packageName: String = "com.android.settings",
        source: String = "tree",
    ): ScreenElement = ScreenElement(
        id = id,
        text = text,
        description = description,
        hint = "",
        viewId = viewId,
        className = className,
        bounds = null,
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

    private fun rawStep(
        call: ModelToolCall,
        summary: String = "AI 修复动作",
        result: String = "success",
        error: String? = null,
        postcheck: String = "已下发",
    ): TaskStepData = TaskStepData(
        seq = 0,
        actor = "ai",
        actionJson = buildJsonObject {
            put("tool", call.name)
            put("args", call.arguments)
        }.toString(),
        actionSummary = summary,
        targetSummary = "com.android.settings",
        precheck = "snapshot s1",
        postcheck = postcheck,
        result = result,
        error = error,
        elapsedMs = 0,
    )

    private fun tapCall(snapshotId: String = "s1", elementId: Int = 1): ModelToolCall = ModelToolCall(
        id = "tap_$elementId",
        name = "tap",
        arguments = buildJsonObject {
            put("snapshotId", snapshotId)
            put("elementId", elementId)
        },
    )

    private fun typeCall(snapshotId: String = "s1", elementId: Int = 1): ModelToolCall = ModelToolCall(
        id = "type_$elementId",
        name = "type",
        arguments = buildJsonObject {
            put("snapshotId", snapshotId)
            put("elementId", elementId)
        },
    )

    private fun launchCall(packageName: String): ModelToolCall = ModelToolCall(
        id = "launch_$packageName",
        name = "launch_app",
        arguments = buildJsonObject { put("package", packageName) },
    )

    private fun finishCall(summary: String = "已修复", evidence: String? = null): ModelToolCall = ModelToolCall(
        id = "finish_1",
        name = "finish",
        arguments = buildJsonObject {
            put("summary", summary)
            if (evidence != null) put("evidence", evidence)
        },
    )

    private fun actionFact(
        tool: String = "tap",
        succeeded: Boolean = true,
        dispatched: Boolean = true,
        packageName: String = "com.android.settings",
        navigationPackage: String = "",
        args: JsonObject = buildJsonObject { put("snapshotId", "s1"); put("elementId", 1) },
        noOp: Boolean = false,
        targetAuthorized: Boolean = true,
        inputTarget: dev.droidcue.app.accessibility.ElementTargetSpec? = null,
    ): WorkflowRepairActionFact = WorkflowRepairActionFact(
        tool = tool,
        succeeded = succeeded,
        dispatched = dispatched,
        packageName = packageName,
        navigationPackage = navigationPackage,
        args = args,
        noOp = noOp,
        targetAuthorized = targetAuthorized,
        inputTarget = inputTarget,
    )

    private fun request(
        step: WorkflowStep = WorkflowStep(id = "s2", type = "tap", label = "点击设置", target = Selector(text = "设置")),
        failureKind: String = RepairableFailureKind.SELECTOR_NOT_FOUND.wire,
        failureCode: String = "element_not_found",
        failureMessage: String = "目标元素不存在或已消失，未执行动作",
        maxActions: Int = 6,
        maxDurationMs: Long = 60_000L,
        deadlineElapsedMs: Long = 0L,
        failureDispatched: Boolean = false,
        failureStage: String = "pre_dispatch",
        originalRisk: WorkflowRepairOriginalRisk = WorkflowRepairOriginalRisk(),
    ): WorkflowRepairRequest = WorkflowRepairRequest(
        workflowName = "测试流程",
        workflowGoal = "测试流程",
        stepPath = "2",
        step = step,
        failureKind = failureKind,
        failureCode = failureCode,
        failureMessage = failureMessage,
        maxActions = maxActions,
        maxDurationMs = maxDurationMs,
        policy = WorkflowPolicy(aiFallback = true),
        deadlineElapsedMs = deadlineElapsedMs,
        failureDispatched = failureDispatched,
        failureStage = failureStage,
        originalRisk = originalRisk,
    )

    private fun callbacks(
        steps: MutableList<TaskStepData> = mutableListOf(),
        verify: suspend (UiSnapshot, String?, Boolean, WorkflowRepairVerifyContext) -> WorkflowRepairVerification =
            { _, _, _, _ -> WorkflowRepairVerification(false, "未满足") },
    ): WorkflowRepairCallbacks = WorkflowRepairCallbacks(
        isCancelled = { false },
        awaitConfirmation = { ConfirmationChoice.APPROVED },
        onStep = { step, _, _ -> steps += step },
        onProgress = {},
        onAudit = { _, _, _, _, _ -> },
        verify = verify,
    )

    private class FakeProvider(private vararg val script: () -> ModelDecision) : ModelProvider {
        override val displayName: String = "fake"
        val turns = mutableListOf<ModelTurn>()
        val toolSets = mutableListOf<List<ToolSpec>>()
        private var index = 0

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            turns += turn
            toolSets += tools
            val next = script.getOrNull(index) ?: script.lastOrNull() ?: { ModelDecision(null, emptyList()) }
            index++
            return next()
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = error("unused")
    }

    private inner class ScriptHost(
        private val captures: List<WorkflowRepairCapture>,
        private val actions: List<WorkflowRepairActionOutcome> = emptyList(),
        private val onCapture: (Int) -> Unit = {},
        private val onExecute: (Int, ModelToolCall) -> Unit = { _, _ -> },
    ) : WorkflowRepairHost {
        var captureCount = 0
        var executeCount = 0
        val executed = mutableListOf<ModelToolCall>()
        val readOnlyFlags = mutableListOf<Boolean>()
        var lastSnapshot: UiSnapshot = snapshot()

        override suspend fun capture(): WorkflowRepairCapture {
            val idx = captureCount
            captureCount++
            onCapture(idx)
            val result = captures.getOrElse(idx) { captures.lastOrNull() ?: WorkflowRepairCapture.Ok(lastSnapshot) }
            if (result is WorkflowRepairCapture.Ok) lastSnapshot = result.snapshot
            return result
        }

        override suspend fun execute(
            call: ModelToolCall,
            snapshot: UiSnapshot,
            request: WorkflowRepairRequest,
            readOnlyUncertain: Boolean,
        ): WorkflowRepairActionOutcome {
            executed += call
            readOnlyFlags += readOnlyUncertain
            val idx = executeCount
            executeCount++
            onExecute(idx, call)
            return actions.getOrElse(idx) {
                WorkflowRepairActionOutcome(
                    rawStep(call), null, succeeded = true, dispatched = true, packageName = snapshot.packageName,
                )
            }
        }
    }

    private fun workflow(
        name: String = "测试流程",
        steps: List<WorkflowStep>,
        policy: WorkflowPolicy = WorkflowPolicy(aiFallback = true),
    ): WorkflowDefinition = WorkflowDefinition(
        id = "wf_orig",
        name = name,
        steps = steps,
        policy = policy,
    )

    private fun persistedAction(
        seq: Int,
        path: String,
        triggerCode: String = RepairableFailureKind.SELECTOR_NOT_FOUND.wire,
        repairStep: WorkflowStep?,
        tool: String = repairStep?.type ?: "tap",
        args: JsonObject = buildJsonObject {
            put("snapshotId", "s2")
            put("elementId", 1)
            if (repairStep?.value != null) put("value", repairStep.value)
            if (!repairStep?.text.isNullOrEmpty()) put("text", repairStep?.text)
        },
        result: String = "success",
        stepIndex: Int = seq,
        originalDispatched: Boolean = false,
        repairActionDispatched: Boolean? = if (result == "success" && tool !in setOf("wait_for", "wait")) true else null,
        originalRisk: WorkflowRepairOriginalRisk? = null,
    ): TaskStepData = TaskStepData(
        seq = seq,
        actor = "ai_repair",
        iterationPath = "$path.repair[$seq]",
        actionJson = AiRepairRecordCodec.encodeAction(
            rawActionJson = buildJsonObject { put("tool", tool); put("args", args) }.toString(),
            recordedStep = repairStep,
            failedStepPath = path,
            triggerCode = triggerCode,
            triggerMessage = "触发失败",
            stepIndex = stepIndex,
            toolFallback = tool,
            argsFallback = args,
            dispatched = originalDispatched,
            failureStage = if (originalDispatched) "post_dispatch_verify" else "pre_dispatch",
            repairActionDispatched = repairActionDispatched,
            originalRisk = originalRisk,
        ),
        actionSummary = "AI 修复动作",
        targetSummary = "com.android.settings",
        precheck = "触发失败：$triggerCode",
        postcheck = "已下发",
        result = result,
        error = if (result == "success") null else "失败",
        elapsedMs = 100,
    )

    private fun persistedVerify(
        seq: Int,
        path: String,
        triggerCode: String = RepairableFailureKind.SELECTOR_NOT_FOUND.wire,
        originalDispatched: Boolean = false,
    ): TaskStepData = TaskStepData(
        seq = seq,
        actor = "ai_repair",
        iterationPath = "$path.repair[verify]",
        actionJson = AiRepairRecordCodec.encodeVerification(
            failedStepPath = path,
            triggerCode = triggerCode,
            triggerMessage = "触发失败",
            verification = "回读通过",
            dispatched = originalDispatched,
            originalDispatched = originalDispatched,
        ),
        actionSummary = "AI 修复完成校验",
        result = "success",
        postcheck = "回读通过",
    )

    // ------------------------------------------------------------------
    // 阻断1: cross-app original text injection
    // ------------------------------------------------------------------

    @Test
    fun blocker1CrossAppTypeNeverInjectsOriginalTextIntoOtherApp() = runBlocking {
        val step = WorkflowStep(
            id = "s2", type = "type", label = "输入原文", packageName = "com.example.a",
            target = Selector(text = "输入框"), text = "机密原文", timeoutMs = 5000,
        )
        val req = request(step = step)
        val fieldB = element(
            id = 1, text = "输入框", className = "android.widget.EditText", editable = true,
            packageName = "com.example.b",
        )
        val snapB = snapshot("sB", pageText = "B 应用", packageName = "com.example.b", elements = listOf(fieldB))
        val host = ScriptHost(captures = listOf(WorkflowRepairCapture.Ok(snapB)))
        val provider = FakeProvider({
            ModelDecision(null, listOf(ModelToolCall(
                "t1", "type", buildJsonObject { put("snapshotId", "sB"); put("elementId", 1) },
            )))
        })
        val outcome = WorkflowRepairLoopController.run(req, callbacks(), host, provider)
        val blocked = outcome as WorkflowRepairOutcome.Blocked
        assertEquals("needs_user", blocked.code)
        assertEquals(0, host.executeCount)
        assertTrue(host.executed.isEmpty())
        val offered = provider.toolSets.first().map { it.name }.toSet()
        assertTrue("launch_app" in offered)
        assertFalse("type" in offered)
        assertTrue(offered.all { it in WorkflowRepairTools.READ_ONLY_UNCERTAIN || it == "launch_app" })

        // Shared host preflight used by AgentEngine.executeTool matches the controller guard.
        val typePre = WorkflowRepairPreflightPolicy.evaluate(
            "type", buildJsonObject { put("snapshotId", "sB"); put("elementId", 1) },
            "com.example.b", req, readOnlyUncertain = false,
        ) as WorkflowRepairPreflight.Reject
        assertEquals("needs_user", typePre.code)
        assertTrue(typePre.blocked)
        assertTrue(
            WorkflowRepairPreflightPolicy.evaluate(
                "launch_app", buildJsonObject { put("package", "com.example.a") },
                "com.example.b", req, false,
            ) is WorkflowRepairPreflight.Allow,
        )
        val wrongNav = WorkflowRepairPreflightPolicy.evaluate(
            "launch_app", buildJsonObject { put("package", "com.example.b") },
            "com.example.b", req, false,
        ) as WorkflowRepairPreflight.Reject
        assertEquals("ai_repair_wrong_package", wrongNav.code)

        // Replacement input target identity: semantic identity required; bounds-only is never enough.
        assertTrue(WorkflowRepairTargetPolicy.selectorMatchesElement(Selector(text = "输入框"), fieldB))
        assertFalse(WorkflowRepairTargetPolicy.selectorMatchesElement(Selector(bounds = "0,0,100,100"), fieldB))
        assertFalse(WorkflowRepairTargetPolicy.selectorMatchesElement(Selector(text = "别的输入框"), fieldB))
    }

    // ------------------------------------------------------------------
    // 阻断2: first dispatched repair action cannot be re-sent
    // ------------------------------------------------------------------

    @Test
    fun blocker2DispatchedActionLocksReadOnlyEvenDifferentToolAndRequestsHumanOnTimeout() = runBlocking {
        val step = WorkflowStep(
            id = "s2", type = "tap", label = "点击发送", target = Selector(text = "发送"),
            expect = Feature(type = "visible_text", text = "已发送"),
        )
        val provider = FakeProvider(
            { ModelDecision(null, listOf(tapCall())) },
            { ModelDecision(null, listOf(ModelToolCall(
                "s1", "swipe", buildJsonObject {
                    put("snapshotId", "s2"); put("x1", 500); put("y1", 700); put("x2", 500); put("y2", 300); put("durationMs", 300)
                },
            ))) },
        )
        val host = ScriptHost(
            captures = listOf(
                WorkflowRepairCapture.Ok(snapshot("s1", pageText = "聊天")),
                WorkflowRepairCapture.Ok(snapshot("s2", pageText = "聊天")),
            ),
            actions = listOf(
                WorkflowRepairActionOutcome(rawStep(tapCall()), null, succeeded = true, dispatched = true, packageName = "com.android.settings"),
            ),
        )
        val steps = mutableListOf<TaskStepData>()
        val outcome = WorkflowRepairLoopController.run(
            request(step = step, failureDispatched = false),
            callbacks(steps = steps, verify = { _, _, _, _ -> WorkflowRepairVerification(false, "未满足") }),
            host,
            provider,
            sleep = { },
        )
        assertEquals("needs_user", (outcome as WorkflowRepairOutcome.Blocked).code)
        assertEquals(1, outcome.actionsUsed)
        assertEquals(1, host.executeCount)
        assertEquals(1, steps.size)
        assertTrue(provider.toolSets[1].map { it.name }.all { it in WorkflowRepairTools.READ_ONLY_UNCERTAIN })

        // Late success: 100ms remaining but the click settles 380ms later -> timeout, no post screenshot.
        var clock = 0L
        val lateHost = ScriptHost(
            captures = listOf(WorkflowRepairCapture.Ok(snapshot("s1", pageText = "聊天"))),
            actions = listOf(
                WorkflowRepairActionOutcome(rawStep(tapCall()), null, succeeded = true, dispatched = true),
            ),
            onExecute = { _, _ -> clock = 480L },
        )
        val lateProvider = FakeProvider({ ModelDecision(null, listOf(tapCall())) })
        val lateSteps = mutableListOf<TaskStepData>()
        val verifyCalls = mutableListOf<Boolean>()
        val late = WorkflowRepairLoopController.run(
            request(step = step, deadlineElapsedMs = 200L, maxDurationMs = 200L),
            callbacks(steps = lateSteps, verify = { _, _, _, _ ->
                verifyCalls += true
                WorkflowRepairVerification(true, "ok")
            }),
            lateHost,
            lateProvider,
            clock = { clock },
        )
        val timedOut = late as WorkflowRepairOutcome.Failed
        assertEquals("ai_repair_timeout", timedOut.code)
        assertEquals(1, timedOut.actionsUsed)
        assertTrue("timeout must redirect to human verification", timedOut.message.contains("人工核实"))
        assertEquals(1, lateProvider.toolSets.size)
        assertEquals(1, lateHost.executeCount)
        assertEquals("no post-action screenshot after expiry", 1, lateHost.captureCount)
        assertEquals(1, lateSteps.size)
        assertTrue(verifyCalls.isEmpty())
    }

    // ------------------------------------------------------------------
    // 阻断3/B2: original risk floor
    // ------------------------------------------------------------------

    @Test
    fun blocker3RiskAccumulationBoundsOnlyAndDraftRiskPreservation() {
        val policy = WorkflowPolicy(aiFallback = true)
        val gate = SafetyGate()
        val boundsOnly = WorkflowFallbackPolicy.originalStepRisk(
            step = WorkflowStep(type = "tap", label = "", target = Selector(bounds = "0,0,100,100")),
            targetPackage = "com.example.notes",
            policy = policy,
            safetyGate = gate,
        )
        assertTrue("bounds-only has no semantic identity", boundsOnly.uncertain)
        assertTrue(WorkflowRepairRiskPolicy.withOriginal(
            RiskAssessment(RiskLevel.NONE, "低风险", mustConfirm = false), boundsOnly,
        ).mustConfirm)

        val base = WorkflowFallbackPolicy.originalStepRisk(
            step = WorkflowStep(type = "tap", label = "点击", target = Selector(text = "确定"), packageName = "com.example.notes"),
            targetPackage = "com.example.notes", policy = policy, safetyGate = gate,
        )
        val live = WorkflowRepairRiskPolicy.accumulate(
            base = base,
            liveRiskText = "删除记录",
            liveAssessment = gate.assess("点击「删除记录」", "删除记录", "com.example.notes", dev.droidcue.app.data.AppSettings(), policy),
        )
        assertTrue(live.assessment.mustConfirm)
        assertTrue(RiskLevel.DELETE in live.assessment.allRisks)

        // Draft keeps the original "删除记录" semantics even when the repaired control is a plain "确定".
        val original = workflow(
            steps = listOf(
                WorkflowStep(id = "s1", type = "launch_app", label = "打开笔记", packageName = "com.example.notes"),
                WorkflowStep(
                    id = "s2", type = "tap", label = "删除记录", packageName = "com.example.notes",
                    target = Selector(resourceId = "old_delete"),
                ),
                WorkflowStep(id = "s3", type = "press_key", label = "返回", key = "back"),
            ),
        )
        val repair = WorkflowStep(
            type = "tap", label = "点击「确定」", packageName = "com.example.notes", target = Selector(text = "确定"),
        )
        val legacyRisk = WorkflowFallbackPolicy.originalStepRisk(
            original.steps[1], "com.example.notes", policy,
        )
        val okDraft = AiRepairDraftBuilder.build(
            original,
            listOf(
                persistedAction(1, "2", repairStep = repair, tool = "tap", originalRisk = legacyRisk),
                persistedVerify(2, "2"),
            ),
        )
        assertTrue(okDraft.error, okDraft.ok)
        val draftStep = okDraft.workflow!!.steps[1]
        assertTrue(draftStep.label.contains("删除"))
        val reassessed = WorkflowFallbackPolicy.originalStepRisk(draftStep, "com.example.notes", okDraft.workflow!!.policy)
        assertTrue(reassessed.assessment.mustConfirm)
        assertTrue(RiskLevel.DELETE in reassessed.assessment.allRisks)

        // Live-scene risk not present in the original label is persisted through advance metadata.
        val benignOriginal = workflow(
            steps = listOf(
                WorkflowStep(id = "s1", type = "tap", label = "", packageName = "com.example.notes", target = Selector(resourceId = "row_id")),
            ),
        )
        val liveFloor = WorkflowRepairOriginalRisk(
            riskText = "删除记录",
            assessment = RiskAssessment(RiskLevel.DELETE, "删除必须确认", mustConfirm = true, matchedRisks = setOf(RiskLevel.DELETE)),
        )
        val liveDraft = AiRepairDraftBuilder.build(
            benignOriginal,
            listOf(
                persistedAction(1, "1", repairStep = repair, tool = "tap", originalRisk = liveFloor),
                persistedVerify(2, "1"),
            ),
        )
        assertTrue(liveDraft.error, liveDraft.ok)
        val liveStep = liveDraft.workflow!!.steps.single()
        val liveReassessed = WorkflowFallbackPolicy.originalStepRisk(liveStep, "com.example.notes", liveDraft.workflow!!.policy)
        assertTrue(liveReassessed.assessment.mustConfirm)
        assertTrue(RiskLevel.DELETE in liveReassessed.assessment.allRisks)

        // B-01: an unexpressible label still persists the structured risk floor on the draft step,
        // so replay merges it before confirmation instead of rejecting/downgrading the risk.
        val unexpressible = AiRepairDraftBuilder.build(
            benignOriginal,
            listOf(
                persistedAction(
                    1, "1", repairStep = repair, tool = "tap",
                    originalRisk = WorkflowRepairOriginalRisk(
                        riskText = "",
                        assessment = RiskAssessment(RiskLevel.DELETE, "删除必须确认", mustConfirm = true, matchedRisks = setOf(RiskLevel.DELETE)),
                        uncertain = true,
                    ),
                ),
                persistedVerify(2, "1"),
            ),
        )
        assertTrue(unexpressible.error, unexpressible.ok)
        val floorStep = unexpressible.workflow!!.steps.single()
        val floor = WorkflowRepairOriginalRisk.floorOf(floorStep)
        assertNotNull(floor)
        assertTrue(floor!!.assessment.mustConfirm)
        assertTrue(RiskLevel.DELETE in floor.assessment.allRisks)
    }

    @Test
    fun blocker3SessionUsesAccumulatedRiskInsteadOfTemplate() = runBlocking {
        val step = WorkflowStep(type = "tap", label = "点击", target = Selector(text = "确定"))
        val accumulated = WorkflowRepairOriginalRisk(
            riskText = "删除记录",
            assessment = RiskAssessment(RiskLevel.DELETE, "删除必须确认", mustConfirm = true, matchedRisks = setOf(RiskLevel.DELETE)),
            uncertain = false,
        )
        var seen: WorkflowRepairRequest? = null
        val records = mutableListOf<TaskStepData>()
        val runner = object : WorkflowAiRepairRunner {
            override suspend fun repair(request: WorkflowRepairRequest, callbacks: WorkflowRepairCallbacks): WorkflowRepairOutcome {
                seen = request
                callbacks.onStep(rawStep(tapCall()), null, false)
                return WorkflowRepairOutcome.Repaired("ok", "ok", 1)
            }
        }
        val session = WorkflowFallbackSession(
            runner = runner,
            state = WorkflowFallbackState(),
            recordStep = { records += it.copy(seq = records.size + 1) },
            updateProgress = {},
            audit = { _, _, _, _, _ -> },
            isCancelled = { false },
            awaitConfirmation = { ConfirmationChoice.APPROVED },
            verify = { _, _, _, _, _, _ -> WorkflowRepairVerification(true, "ok") },
        )
        val resolution = session.handleFailure(
            workflow = workflow(steps = listOf(step)),
            step = step,
            path = "2",
            failureCode = "element_not_found",
            failureMessage = "缺失",
            elapsedMs = 0,
            deviceLocked = false,
            autoUnlockFlow = false,
            originalRisk = accumulated,
        )
        assertTrue(resolution is WorkflowFallbackResolution.Repaired)
        assertEquals(RiskLevel.DELETE, seen!!.originalRisk.assessment.level)
        assertTrue(seen!!.originalRisk.assessment.mustConfirm)
        val decoded = AiRepairRecordCodec.decode(records.first { it.iterationPath == "2.repair[1]" })!!
        assertEquals(RiskLevel.DELETE, decoded.originalRisk?.assessment?.level)
        assertTrue(decoded.originalRisk?.assessment?.mustConfirm == true)
    }

    // ------------------------------------------------------------------
    // 高危4 / H1 / H2 / H4 / M2: verification, targets, params
    // ------------------------------------------------------------------

    @Test
    fun high4VerificationBindsRelevantActionTargetParamsAndPageChange() = runBlocking {
        val step = WorkflowStep(
            id = "s2", type = "tap", label = "点击 WLAN", packageName = "com.android.settings",
            target = Selector(text = "WLAN"), expect = Feature(type = "visible_text", text = "WLAN"),
        )
        val baseline = snapshot("s1", pageText = "WLAN", fingerprint = "fp-old")
        val unchanged = snapshot("s2", pageText = "WLAN", fingerprint = "fp-old")
        fun ctx(actions: List<WorkflowRepairActionFact>, base: UiSnapshot = baseline) =
            WorkflowRepairVerifyContext(
                request = request(step = step),
                actionsUsed = 1,
                successfulChangingActions = 1,
                successfulDispatchedActions = 1,
                actions = actions,
                baselineSnapshot = base,
            )

        // Unrelated scroll / no-op / unauthorized / wrong-package actions cannot satisfy the step.
        val scroll = WorkflowRepairVerifyPolicy.verify(
            step, RepairableFailureKind.SELECTOR_NOT_FOUND, unchanged, null, true,
            ctx(listOf(actionFact(tool = "scroll", args = buildJsonObject { put("direction", "down") }))),
        )
        assertFalse(scroll.ok)
        assertTrue(scroll.detail.contains("匹配的修复动作"))
        assertFalse(WorkflowRepairVerifyPolicy.verify(
            step, RepairableFailureKind.SELECTOR_NOT_FOUND, unchanged, null, true,
            ctx(listOf(actionFact(noOp = true))),
        ).ok)
        assertFalse(WorkflowRepairVerifyPolicy.verify(
            step, RepairableFailureKind.SELECTOR_NOT_FOUND, unchanged, null, true,
            ctx(listOf(actionFact(targetAuthorized = false))),
        ).ok)
        assertFalse(WorkflowRepairVerifyPolicy.verify(
            step, RepairableFailureKind.SELECTOR_NOT_FOUND, unchanged, null, true,
            ctx(listOf(actionFact(packageName = "com.example.other"))),
        ).ok)

        // A real tap on an unchanged page with only the persistent baseline title is rejected.
        val persistent = WorkflowRepairVerifyPolicy.verify(
            step, RepairableFailureKind.SELECTOR_NOT_FOUND, unchanged, null, true,
            ctx(listOf(actionFact())),
        )
        assertFalse(persistent.ok)
        assertTrue(persistent.detail.contains("修复前已存在"))

        // H-02④: a persistent expectation plus unrelated change must NOT pass when the target
        // state did not change; the same final page with a newly appearing expectation passes.
        val unrelatedChange = snapshot("s2", pageText = "WLAN 广告刷新 1", fingerprint = "fp-new")
        val persistentWithNoise = WorkflowRepairVerifyPolicy.verify(
            step, RepairableFailureKind.SELECTOR_NOT_FOUND, unrelatedChange, null, true,
            ctx(listOf(actionFact())),
        )
        assertFalse(persistentWithNoise.ok)
        assertTrue(persistentWithNoise.detail.contains("修复前已存在") || persistentWithNoise.detail.contains("原目标状态未发生"))
        val changed = snapshot("s2", pageText = "WLAN 已开启", fingerprint = "fp-new")
        val changedStep = step.copy(expect = Feature(type = "visible_text", text = "WLAN 已开启"))
        assertTrue(WorkflowRepairVerifyPolicy.verify(
            changedStep, RepairableFailureKind.SELECTOR_NOT_FOUND, changed, null, true,
            ctx(listOf(actionFact())),
        ).ok)

        // No-postcondition step: arbitrary new text after an unrelated scroll never passes.
        val noExpect = step.copy(expect = null)
        val cleanBaseline = snapshot("s1", pageText = "首页", fingerprint = "fp-old")
        val arbitraryPage = snapshot("s2", pageText = "设置向导", fingerprint = "fp-new")
        val noExpectCtxBase = WorkflowRepairVerifyContext(
            request = request(step = noExpect),
            actionsUsed = 1,
            successfulChangingActions = 1,
            successfulDispatchedActions = 1,
            baselineSnapshot = cleanBaseline,
        )
        assertFalse(WorkflowRepairVerifyPolicy.verify(
            noExpect, RepairableFailureKind.SELECTOR_NOT_FOUND, arbitraryPage, "设置向导", false,
            noExpectCtxBase.copy(actions = listOf(actionFact(tool = "scroll"))),
        ).ok)
        assertFalse(WorkflowRepairVerifyPolicy.verify(
            noExpect, RepairableFailureKind.SELECTOR_NOT_FOUND, arbitraryPage, "设置向导", false,
            noExpectCtxBase.copy(actions = listOf(actionFact(noOp = true))),
        ).ok)
        // Even with a matching tap action, an arbitrary new substring unrelated to the original
        // target is rejected.
        assertFalse(WorkflowRepairVerifyPolicy.verify(
            noExpect, RepairableFailureKind.SELECTOR_NOT_FOUND, arbitraryPage, "设置向导", false,
            noExpectCtxBase.copy(actions = listOf(actionFact())),
        ).ok)
        // A real matching repair action + new target-related evidence + page change proves success.
        val relatedPage = snapshot("s2", pageText = "WLAN 已连接", fingerprint = "fp-new")
        assertTrue(WorkflowRepairVerifyPolicy.verify(
            noExpect, RepairableFailureKind.SELECTOR_NOT_FOUND, relatedPage, "WLAN 已连接", false,
            noExpectCtxBase.copy(actions = listOf(actionFact())),
        ).ok)
    }

    @Test
    fun high4ToolSwitchPromptAndInputReadbackStructuredClassification() = runBlocking {
        // set_toggle can never be replaced by tap/long_press; scroll can never be replaced by reverse swipe.
        val toggleStep = WorkflowStep(
            id = "s2", type = "set_toggle", label = "自定义开关", target = Selector(text = "WLAN"), value = true,
        )
        assertTrue(
            WorkflowRepairArgPolicy.enforce(tapCall(), request(step = toggleStep)) is WorkflowRepairCallResult.Rejected,
        )
        val scrollStep = WorkflowStep(id = "s2", type = "scroll", label = "滚动", direction = "down")
        assertTrue(
            WorkflowRepairArgPolicy.enforce(
                ModelToolCall("w1", "swipe", buildJsonObject {
                    put("snapshotId", "s1"); put("x1", 500); put("y1", 300); put("x2", 500); put("y2", 700); put("durationMs", 300)
                }),
                request(step = scrollStep),
            ) is WorkflowRepairCallResult.Rejected,
        )
        val typeStep = WorkflowStep(
            id = "s2", type = "type", label = "自定义输入", packageName = "com.example.a",
            target = Selector(text = "输入框"), text = "机密原文",
        )
        assertTrue(
            WorkflowRepairArgPolicy.enforce(
                launchCall("com.example.a"), request(step = typeStep),
            ) is WorkflowRepairCallResult.Ok,
        )
        assertTrue(
            WorkflowRepairArgPolicy.enforce(
                launchCall("com.example.b"), request(step = typeStep),
            ) is WorkflowRepairCallResult.Rejected,
        )

        // Custom titles now surface concrete value/key/direction (type text stays host-supplied).
        assertTrue(WorkflowRepairPrompt.instruction(request(step = toggleStep), 0, 6).contains("原步骤开关目标值：开启"))
        val keyStep = WorkflowStep(id = "s3", type = "press_key", label = "自定义按键", key = "back")
        assertTrue(WorkflowRepairPrompt.instruction(request(step = keyStep), 0, 6).contains("原步骤按键：back"))
        assertTrue(WorkflowRepairPrompt.instruction(request(step = scrollStep), 0, 6).contains("原步骤方向：down"))
        val typePrompt = WorkflowRepairPrompt.instruction(request(step = typeStep), 0, 6)
        assertTrue(typePrompt.contains("由宿主使用原步骤文本"))
        assertFalse("original input text should stay host-side", typePrompt.contains("机密原文"))

        // M2: structured postcheck_mismatch classifies without relying on message wording.
        assertEquals(
            RepairableFailureKind.POSTCHECK_FAILED,
            WorkflowFallbackPolicy.classifyFailure(
                WorkflowStep(type = "type", target = Selector(text = "输入框")),
                "postcheck_mismatch", "任意与关键词无关的描述",
            ),
        )
        assertEquals(
            RepairableFailureKind.POSTCHECK_FAILED,
            WorkflowFallbackPolicy.classifyFailure(
                WorkflowStep(type = "type", target = Selector(text = "输入框")),
                "action_uncertain", "文本输入已派发但回读内容不符合预期（WebView 输入框），未自动重试",
            ),
        )

        // Input verification checks the actual editable field value against the ORIGINAL text.
        val target = element(
            id = 1, text = "输入框", viewId = "et_input", className = "android.widget.EditText",
            editable = true, packageName = "com.android.settings",
        )
        val tampered = element(
            id = 1, text = "篡改后的", viewId = "et_input", className = "android.widget.EditText",
            editable = true, packageName = "com.android.settings",
        )
        val inputTargetSpec = dev.droidcue.app.accessibility.InputActionPolicy.inputIdentitySpec(
            dev.droidcue.app.accessibility.ElementTargetResolver.specOf(target),
        )
        val inputStep = WorkflowStep(
            id = "s2", type = "type", label = "输入", packageName = "com.android.settings",
            target = Selector(text = "输入框"), text = "原件文本",
            expect = Feature(type = "visible_text", text = "完成"),
        )
        val baseline = snapshot("s1", pageText = "旧页", fingerprint = "fp-old")
        val typeFact = actionFact(
            tool = "type",
            args = buildJsonObject { put("snapshotId", "s2"); put("elementId", 1); put("text", "原件文本") },
            inputTarget = inputTargetSpec,
        )
        val wrongReadback = WorkflowRepairVerifyPolicy.verify(
            inputStep, RepairableFailureKind.POSTCHECK_FAILED,
            snapshot("s2", pageText = "完成", elements = listOf(tampered), fingerprint = "fp-new"),
            null, true,
            WorkflowRepairVerifyContext(
                request = request(step = inputStep), actions = listOf(typeFact), baselineSnapshot = baseline,
            ),
        )
        assertFalse(wrongReadback.ok)
        assertTrue(wrongReadback.detail.contains("回读内容与原步骤文本不一致"))
        val modelSuppliedFact = typeFact.copy(args = buildJsonObject {
            put("snapshotId", "s2"); put("elementId", 1); put("text", "篡改后的")
        })
        assertFalse(WorkflowRepairVerifyPolicy.verify(
            inputStep, RepairableFailureKind.POSTCHECK_FAILED,
            snapshot("s2", pageText = "完成", elements = listOf(target.copy(text = "原件文本")), fingerprint = "fp-new"),
            null, true,
            WorkflowRepairVerifyContext(
                request = request(step = inputStep), actions = listOf(modelSuppliedFact), baselineSnapshot = baseline,
            ),
        ).ok)
        val correctReadback = WorkflowRepairVerifyPolicy.verify(
            inputStep, RepairableFailureKind.POSTCHECK_FAILED,
            snapshot("s2", pageText = "完成", elements = listOf(target.copy(text = "原件文本")), fingerprint = "fp-new"),
            null, true,
            WorkflowRepairVerifyContext(
                request = request(step = inputStep), actions = listOf(typeFact), baselineSnapshot = baseline,
            ),
        )
        assertTrue(correctReadback.detail, correctReadback.ok)

        // H-02①: another editable field holding the expected text can never satisfy readback for
        // the original receiver (same page, target still truncated).
        val otherField = element(
            id = 2, text = "原件文本", viewId = "et_other", className = "android.widget.EditText",
            editable = true, packageName = "com.android.settings",
        )
        val multiField = WorkflowRepairVerifyPolicy.verify(
            inputStep, RepairableFailureKind.POSTCHECK_FAILED,
            snapshot(
                "s2", pageText = "完成",
                elements = listOf(tampered.copy(text = "原件"), otherField), fingerprint = "fp-new",
            ),
            null, true,
            WorkflowRepairVerifyContext(
                request = request(step = inputStep), actions = listOf(typeFact), baselineSnapshot = baseline,
            ),
        )
        assertFalse(multiField.ok)
        assertTrue(multiField.detail.contains("回读内容与原步骤文本不一致"))
    }

    // ------------------------------------------------------------------
    // 高危7/H5: security window facts
    // ------------------------------------------------------------------

    @Test
    fun high5SecurityWindowBlocksAllCollectionAndApiFailureStaysSeparate() = runBlocking {
        assertNotNull(ScreenAccessPolicy.explicitSecurityBlock(false, false, true))
        assertEquals("secure_blocked", ScreenAccessPolicy.explicitSecurityBlock(false, false, true)!!.code)
        assertNull(ScreenAccessPolicy.explicitSecurityBlock(false, false, false))

        val secure = snapshot(secureBlocked = true, secureProbed = true)
        assertEquals("secure_blocked", WorkflowRepairScreenPolicy.captureBlock(secure, null)?.code)
        assertNotNull(WorkflowRepairScreenPolicy.preDispatchBlock(secure))
        val apiFailed = snapshot(secureBlocked = false, secureProbed = false)
        assertNull(WorkflowRepairScreenPolicy.captureBlock(apiFailed, null))
        assertNull(WorkflowRepairScreenPolicy.preDispatchBlock(apiFailed))

        // A host applying the production screen policy stops before any model request.
        val policyHost = object : WorkflowRepairHost {
            override suspend fun capture(): WorkflowRepairCapture =
                WorkflowRepairScreenPolicy.captureBlock(secure, null)
                    ?.let { WorkflowRepairCapture.Blocked(it.code, it.message) }
                    ?: WorkflowRepairCapture.Ok(secure)

            override suspend fun execute(
                call: ModelToolCall, snapshot: UiSnapshot, request: WorkflowRepairRequest, readOnlyUncertain: Boolean,
            ): WorkflowRepairActionOutcome = error("must not execute on secure screen")
        }
        val provider = FakeProvider({ error("model must not be called") })
        val blocked = WorkflowRepairLoopController.run(request(), callbacks(), policyHost, provider)
        assertEquals("secure_blocked", (blocked as WorkflowRepairOutcome.Blocked).code)
        assertEquals(0, provider.toolSets.size)

        // Explicit safety block arriving on the post-action capture keeps the dispatched action record.
        val actionSteps = mutableListOf<TaskStepData>()
        val postHost = ScriptHost(
            captures = listOf(
                WorkflowRepairCapture.Ok(snapshot("s1", pageText = "列表")),
                WorkflowRepairCapture.Blocked("secure_blocked", "当前页面禁止截屏"),
            ),
            actions = listOf(
                WorkflowRepairActionOutcome(rawStep(tapCall()), null, succeeded = true, dispatched = true),
            ),
        )
        val postOutcome = WorkflowRepairLoopController.run(
            request(),
            callbacks(steps = actionSteps),
            postHost,
            FakeProvider({ ModelDecision(null, listOf(tapCall())) }),
        )
        assertEquals("secure_blocked", (postOutcome as WorkflowRepairOutcome.Blocked).code)
        assertEquals(1, actionSteps.size)
        assertEquals(1, postHost.executeCount)
    }

    // ------------------------------------------------------------------
    // 高危8/H6/H8: absolute deadlines
    // ------------------------------------------------------------------

    @Test
    fun high6AndHigh8DeadlinesClipSettleAndLateUntilHits() = runBlocking {
        var now = 0L
        val budget = AgentTaskBudget(maxDurationMs = 100L, maxActions = 6, clock = { now }, deadlineAtMs = 100L)
        assertEquals("380ms settle must be clipped to 100ms remaining", 100L, budget.boundedSettleDelayMs(380L))
        now = 100L
        assertNull("expired budget cannot settle/capture", budget.boundedSettleDelayMs(380L))

        val deadline = 1_000L
        assertNull(
            WorkflowFallbackPolicy.lateHitDeadlineOutcome(
                nowElapsedMs = 999L, deadlineElapsedMs = deadline, budgetExpired = false,
                budgetCode = "timeout", budgetMessage = "任务超时",
                deadlineCode = "repeat_timeout", deadlineMessage = "until 超时",
            ),
        )
        val lateHit = WorkflowFallbackPolicy.lateHitDeadlineOutcome(
            nowElapsedMs = 1_001L, deadlineElapsedMs = deadline, budgetExpired = false,
            budgetCode = "timeout", budgetMessage = "任务超时",
            deadlineCode = "repeat_timeout", deadlineMessage = "until 超时",
        )
        assertEquals("repeat_timeout", lateHit?.code)
        assertEquals(
            "timeout",
            WorkflowFallbackPolicy.lateHitDeadlineOutcome(
                nowElapsedMs = 900L, deadlineElapsedMs = deadline, budgetExpired = true,
                budgetCode = "timeout", budgetMessage = "任务超时",
                deadlineCode = "repeat_timeout", deadlineMessage = "until 超时",
            )?.code,
        )
        // Until loop simulation: check started before the block deadline, Found arrives late ->
        // must stop with repeat_timeout and never execute the next step.
        var nextStepDispatches = 0
        val foundAt = 1_000L
        val blockDeadline = 1_000L
        if (WorkflowFallbackPolicy.lateHitDeadlineOutcome(
                nowElapsedMs = foundAt, deadlineElapsedMs = blockDeadline, budgetExpired = false,
                budgetCode = "timeout", budgetMessage = "任务超时",
                deadlineCode = "repeat_timeout", deadlineMessage = "until 超时",
            ) == null
        ) {
            nextStepDispatches++
        }
        assertEquals("late until Found must not resume/execute the next step", 0, nextStepDispatches)

        // H5-07/M7-01: resuming deterministic steps compares RAW absolute deadlines; the actual
        // earliest source wins (and exact ties keep outer task > repeat block > repair priority).
        assertNull(
            WorkflowFallbackPolicy.postRepairContinuationOutcome(
                nowElapsedMs = 900L,
                taskDeadlineElapsedMs = 5_000L, taskTimeoutMessage = "任务超时",
                blockDeadlineElapsedMs = 5_000L,
                blockTimeoutCode = "repeat_timeout", blockTimeoutMessage = "块超时",
                repairDeadlineElapsedMs = 1_000L,
            ),
        )
        assertEquals(
            "repair deadline (1000) earlier than block (1050) must win",
            "ai_repair_timeout",
            WorkflowFallbackPolicy.postRepairContinuationOutcome(
                nowElapsedMs = 1_100L,
                taskDeadlineElapsedMs = 5_000L, taskTimeoutMessage = "任务超时",
                blockDeadlineElapsedMs = 1_050L,
                blockTimeoutCode = "repeat_timeout", blockTimeoutMessage = "块超时",
                repairDeadlineElapsedMs = 1_000L,
            )?.code,
        )
        assertEquals(
            "block deadline (1000) earlier than repair (1050) must win",
            "repeat_timeout",
            WorkflowFallbackPolicy.postRepairContinuationOutcome(
                nowElapsedMs = 1_100L,
                taskDeadlineElapsedMs = 5_000L, taskTimeoutMessage = "任务超时",
                blockDeadlineElapsedMs = 1_000L,
                blockTimeoutCode = "repeat_timeout", blockTimeoutMessage = "块超时",
                repairDeadlineElapsedMs = 1_050L,
            )?.code,
        )
        assertEquals(
            "exact block/repair tie prefers repeat block",
            "repeat_timeout",
            WorkflowFallbackPolicy.postRepairContinuationOutcome(
                nowElapsedMs = 1_000L,
                taskDeadlineElapsedMs = 5_000L, taskTimeoutMessage = "任务超时",
                blockDeadlineElapsedMs = 1_000L,
                blockTimeoutCode = "repeat_timeout", blockTimeoutMessage = "块超时",
                repairDeadlineElapsedMs = 1_000L,
            )?.code,
        )
        assertEquals(
            "exact task/block/repair tie prefers outer task timeout",
            "timeout",
            WorkflowFallbackPolicy.postRepairContinuationOutcome(
                nowElapsedMs = 1_000L,
                taskDeadlineElapsedMs = 1_000L, taskTimeoutMessage = "任务超时",
                blockDeadlineElapsedMs = 1_000L,
                blockTimeoutCode = "repeat_timeout", blockTimeoutMessage = "块超时",
                repairDeadlineElapsedMs = 1_000L,
            )?.code,
        )

        // A repair that returns Repaired after the deadline is converted into a timeout, never applied.
        var sessionNow = 0L
        val step = WorkflowStep(type = "tap", target = Selector(text = "设置"))
        val records = mutableListOf<TaskStepData>()
        val runner = object : WorkflowAiRepairRunner {
            override suspend fun repair(request: WorkflowRepairRequest, callbacks: WorkflowRepairCallbacks): WorkflowRepairOutcome {
                sessionNow = 500L
                return WorkflowRepairOutcome.Repaired("ok", "ok", 0)
            }
        }
        val session = WorkflowFallbackSession(
            runner = runner,
            state = WorkflowFallbackState(),
            recordStep = { records += it.copy(seq = records.size + 1) },
            updateProgress = {},
            audit = { _, _, _, _, _ -> },
            isCancelled = { false },
            awaitConfirmation = { ConfirmationChoice.APPROVED },
            verify = { _, _, _, _, _, _ -> WorkflowRepairVerification(true, "ok") },
            clock = { sessionNow },
        )
        val res = session.handleFailure(
            workflow = workflow(steps = listOf(step)),
            step = step,
            path = "2",
            failureCode = "element_not_found",
            failureMessage = "缺失",
            elapsedMs = 0,
            deviceLocked = false,
            autoUnlockFlow = false,
            deadlineElapsedMs = 400L,
        )
        assertEquals("ai_repair_timeout", (res as WorkflowFallbackResolution.Failed).code)
        assertEquals("2.repair[stop]", records.last().iterationPath)
        assertFalse(records.any { it.iterationPath == "2.repair[verify]" })
    }

    // ------------------------------------------------------------------
    // 高危6/H14: toggle draft replay
    // ------------------------------------------------------------------

    @Test
    fun high14ToggleDraftRequiresSetToggleWithValueAndReplaysIdempotently() {
        val original = workflow(
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "set_toggle", label = "打开 WLAN",
                    packageName = "com.android.settings", target = Selector(text = "WLAN"), value = true,
                ),
            ),
        )
        val toggle = WorkflowStep(
            type = "set_toggle", label = "打开 WLAN", packageName = "com.android.settings",
            target = Selector(text = "WLAN"), value = true,
        )
        val okDraft = AiRepairDraftBuilder.build(
            original,
            listOf(persistedAction(1, "1", repairStep = toggle, tool = "set_toggle"), persistedVerify(2, "1")),
        )
        assertTrue(okDraft.error, okDraft.ok)
        val draftStep = okDraft.workflow!!.steps.single()
        assertEquals("set_toggle", draftStep.type)
        assertEquals(true, draftStep.value)
        assertEquals(
            dev.droidcue.app.workflow.ToggleReplayDecision.NOOP,
            WorkflowToggleReplayPolicy.decide(true, true, draftStep.value),
        )

        // A legacy tap used as the repair for a set_toggle step must not be saved as a flip-prone tap.
        val tapStep = WorkflowStep(type = "tap", target = Selector(text = "WLAN"), packageName = "com.android.settings")
        val rejected = AiRepairDraftBuilder.build(
            original,
            listOf(persistedAction(1, "1", repairStep = tapStep, tool = "tap"), persistedVerify(2, "1")),
        )
        assertFalse(rejected.ok)
        assertTrue(rejected.error!!.contains("开关"))
    }

    @Test
    fun noOpToggleDoesNotCountAsRepairOrLockFurtherRounds() = runBlocking {
        val host = ScriptHost(
            captures = listOf(WorkflowRepairCapture.Ok(snapshot("s1", pageText = "列表"))),
            actions = listOf(
                WorkflowRepairActionOutcome(rawStep(tapCall()), null, succeeded = true, dispatched = false, noOp = true),
                WorkflowRepairActionOutcome(rawStep(tapCall()), null, succeeded = true, dispatched = true, packageName = "com.android.settings"),
            ),
        )
        val provider = FakeProvider(
            { ModelDecision(null, listOf(tapCall())) },
            { ModelDecision(null, listOf(tapCall())) },
        )
        val outcome = WorkflowRepairLoopController.run(
            request(),
            callbacks(verify = { _, _, _, _ -> WorkflowRepairVerification(true, "ok") }),
            host,
            provider,
        )
        assertTrue(outcome is WorkflowRepairOutcome.Repaired)
        assertEquals(2, outcome.actionsUsed)
        assertEquals(listOf(false, false), host.readOnlyFlags)
    }

    // ------------------------------------------------------------------
    // 高危9/H11: post-dispatch legacy chains
    // ------------------------------------------------------------------

    @Test
    fun high9PostDispatchNonWaitLegacyTapIsRejectedWhileWaitOnlyKeepsOriginalAction() {
        val original = workflow(
            steps = listOf(
                WorkflowStep(
                    id = "s1", type = "tap", label = "打开详情", packageName = "com.android.settings",
                    target = Selector(text = "打开详情"), expect = Feature(type = "visible_text", text = "详情页"),
                    timeoutMs = 5_000L,
                ),
            ),
        )
        // Legacy postcheck_failed record: original tap already took effect; a convertible tap that
        // would replace it must be rejected (not silently re-run as a different action).
        val replacementTap = WorkflowStep(
            type = "tap", label = "点新按钮", packageName = "com.android.settings", target = Selector(text = "新按钮"),
        )
        val legacyReject = AiRepairDraftBuilder.build(
            original,
            listOf(
                persistedAction(
                    1, "1", triggerCode = RepairableFailureKind.POSTCHECK_FAILED.wire,
                    repairStep = replacementTap, tool = "tap", originalDispatched = true,
                ),
                persistedVerify(2, "1", triggerCode = RepairableFailureKind.POSTCHECK_FAILED.wire, originalDispatched = true),
            ),
        )
        assertFalse(legacyReject.ok)
        assertTrue(legacyReject.error!!.contains("非纯等待") || legacyReject.error!!.contains("等价"))

        // Pure wait-only post-dispatch repair keeps the original action and widens its used timeout.
        val waitStep = WorkflowStep(
            type = "wait_for", label = "等待详情页", expect = Feature(type = "visible_text", text = "详情页"), timeoutMs = 4_000L,
        )
        val waitOnly = AiRepairDraftBuilder.build(
            original,
            listOf(
                persistedAction(
                    1, "1", triggerCode = RepairableFailureKind.POSTCHECK_FAILED.wire,
                    repairStep = waitStep, tool = "wait_for",
                    args = buildJsonObject { put("text", "详情页"); put("timeoutMs", 4000) },
                    originalDispatched = true,
                ),
                persistedVerify(2, "1", triggerCode = RepairableFailureKind.POSTCHECK_FAILED.wire, originalDispatched = true),
            ),
        )
        assertTrue(waitOnly.error, waitOnly.ok)
        val kept = waitOnly.workflow!!.steps.single()
        assertEquals("tap", kept.type)
        assertEquals("打开详情", kept.target?.text)
        assertEquals("详情页", kept.expect?.text)
        assertTrue("adjusted timeout must be above original", kept.timeoutMs > 5_000L)
        assertTrue(WorkflowFallbackPolicy.hasExplicitPostcondition(kept))

        // Identical action chain is the only non-wait post-dispatch replacement that may be saved.
        val sameTap = WorkflowStep(
            type = "tap", label = "另一个标签", packageName = "com.android.settings", target = Selector(text = "打开详情"),
        )
        val sameDraft = AiRepairDraftBuilder.build(
            original,
            listOf(
                persistedAction(
                    1, "1", triggerCode = RepairableFailureKind.POSTCHECK_FAILED.wire,
                    repairStep = sameTap, tool = "tap", originalDispatched = true,
                ),
                persistedVerify(2, "1", triggerCode = RepairableFailureKind.POSTCHECK_FAILED.wire, originalDispatched = true),
            ),
        )
        assertTrue(sameDraft.error, sameDraft.ok)
        val sameStep = sameDraft.workflow!!.steps.single()
        assertEquals("打开详情", sameStep.target?.text)
        assertEquals("详情页", sameStep.expect?.text)
    }

    // ------------------------------------------------------------------
    // 高危5/H13: scroll & swipe consistency/binding
    // ------------------------------------------------------------------

    @Test
    fun high13ScrollGestureMatchesEvaluationAndTargetedScrollCannotDegrade() {
        val down = ScrollGesturePolicy.gesture("down")
        assertEquals(500.0, down.x1Norm, 0.0)
        assertEquals(700.0, down.y1Norm, 0.0)
        assertEquals(500.0, down.x2Norm, 0.0)
        assertEquals(300.0, down.y2Norm, 0.0)
        assertEquals(300L, down.durationMs)
        val up = ScrollGesturePolicy.gesture("up")
        assertEquals(300.0, up.y1Norm, 0.0)
        assertEquals(700.0, up.y2Norm, 0.0)
        assertEquals(300L, up.durationMs)

        assertFalse(ScrollExecutionPolicy.allowsScreenGestureFallback(targeted = true))
        assertTrue(ScrollExecutionPolicy.allowsScreenGestureFallback(targeted = false))
        assertNull(ScrollExecutionPolicy.uniqueScrollableIndex(0))
        assertNull(ScrollExecutionPolicy.uniqueScrollableIndex(2))
        assertEquals(0, ScrollExecutionPolicy.uniqueScrollableIndex(1))

        // Evaluation uses the same 70%→30% / 300ms trajectory as dispatch: a control at 73% is not
        // touched by either (the old 76%→24% fallback would have touched it).
        val at73Percent = RiskTarget(1, "风险控件", 450, 705, 550, 760, clickable = true)
        val at50Percent = RiskTarget(2, "普通列表", 450, 450, 550, 550, clickable = true)
        val hitEval = ActionRiskPolicy.resolveSwipeTargets(
            listOf(at73Percent, at50Percent),
            down.x1Norm, down.y1Norm, down.x2Norm, down.y2Norm, 1000, 1000,
        ).map { it.id }
        assertEquals(listOf(2), hitEval)
        val intent = ActionRiskPolicy.classifySwipe(
            listOf(at73Percent, at50Percent),
            down.x1Norm, down.y1Norm, down.x2Norm, down.y2Norm, down.durationMs.toInt(), 1000, 1000,
        )
        assertEquals(listOf(2), intent.targets.map { it.id })
        assertTrue(intent.riskText.contains("普通列表"))
        assertFalse(intent.riskText.contains("风险控件"))

        // Dispatch binding rejects a changed touched-control set or an unidentified path.
        val expected = SwipePathPolicy.identities(listOf(at50Percent))
        assertTrue(SwipePathPolicy.matches(expected, listOf(at50Percent)))
        assertFalse(SwipePathPolicy.matches(expected, listOf(at50Percent.copy(label = "删除"))))
        assertFalse(SwipePathPolicy.matches(emptyList(), listOf(at50Percent)))
        assertTrue(SwipePathPolicy.matches(emptyList(), emptyList()))
        assertTrue(WorkflowRepairLiveRiskPolicy.classifyScrollTouch(emptyList(), "down", snapshot()).readOnly)
    }

    // ------------------------------------------------------------------
    // 共享记录: originalDispatched / repairActionDispatched / cancelSource
    // ------------------------------------------------------------------

}
