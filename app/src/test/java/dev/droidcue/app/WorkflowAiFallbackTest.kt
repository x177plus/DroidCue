package dev.droidcue.app

import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.AgentLoopPolicy
import dev.droidcue.app.agent.WorkflowAiRepairRunner
import dev.droidcue.app.agent.WorkflowRepairActionOutcome
import dev.droidcue.app.agent.WorkflowRepairCallbacks
import dev.droidcue.app.agent.WorkflowRepairCapture
import dev.droidcue.app.agent.WorkflowRepairHost
import dev.droidcue.app.agent.WorkflowRepairLoopController
import dev.droidcue.app.agent.WorkflowRepairOutcome
import dev.droidcue.app.agent.WorkflowRepairRequest
import dev.droidcue.app.agent.WorkflowRepairTerminal
import dev.droidcue.app.agent.WorkflowRepairTools
import dev.droidcue.app.agent.WorkflowRepairVerification
import dev.droidcue.app.agent.WorkflowRepairVerifyContext
import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.Selector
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
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.workflow.AiRepairDraftBuilder
import dev.droidcue.app.workflow.AiRepairRecordCodec
import dev.droidcue.app.workflow.RepairableFailureKind
import dev.droidcue.app.workflow.WorkflowFallbackMessages
import dev.droidcue.app.workflow.WorkflowFallbackPolicy
import dev.droidcue.app.workflow.WorkflowFallbackResolution
import dev.droidcue.app.workflow.WorkflowFallbackSession
import dev.droidcue.app.workflow.WorkflowFallbackState
import dev.droidcue.app.workflow.WorkflowFallbackTrigger
import dev.droidcue.app.workflow.WorkflowRunStepRecords
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowAiFallbackTest {
    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun snapshot(
        id: String = "s1",
        pageText: String = "设置 WLAN 显示",
        packageName: String = "com.android.settings",
    ): UiSnapshot = UiSnapshot(
        id = id,
        packageName = packageName,
        windowPackages = listOf(packageName),
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = emptyList(),
        pageText = pageText,
        fingerprint = "fp-$id",
        busy = false,
        hasSensitiveField = false,
    )

    private fun rawStep(
        call: ModelToolCall,
        summary: String = "点击「设置」",
        result: String = "success",
        error: String? = null,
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
        postcheck = if (result == "success") "已下发，等待下一屏校验" else "未执行",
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

    private fun finishCall(summary: String = "已修复", evidence: String? = null): ModelToolCall = ModelToolCall(
        id = "finish_1",
        name = "finish",
        arguments = buildJsonObject {
            put("summary", summary)
            if (evidence != null) put("evidence", evidence)
        },
    )

    private class FakeProvider(
        private vararg val script: () -> ModelDecision,
    ) : ModelProvider {
        override val displayName: String = "fake"
        val decisions = mutableListOf<ModelDecision>()
        val turns = mutableListOf<ModelTurn>()
        val systemPrompts = mutableListOf<String>()
        val toolSets = mutableListOf<List<ToolSpec>>()
        private var index = 0

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            systemPrompts += systemPrompt
            turns += turn
            toolSets += tools
            val next = script.getOrNull(index) ?: script.lastOrNull()
                ?: { ModelDecision(null, emptyList()) }
            index++
            val decision = next()
            decisions += decision
            return decision
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = error("complete not used in repair")
    }

    private inner class FakeHost(
        private val captures: List<WorkflowRepairCapture> = listOf(WorkflowRepairCapture.Ok(snapshot())),
        private val actions: List<WorkflowRepairActionOutcome> = emptyList(),
        private val onExecute: (Int) -> Unit = {},
    ) : WorkflowRepairHost {
        var captureCount = 0
        var executeCount = 0
        val executed = mutableListOf<ModelToolCall>()
        var lastSnapshot: UiSnapshot = snapshot()

        override suspend fun capture(): WorkflowRepairCapture {
            val index = captureCount
            captureCount++
            val result = captures.getOrElse(index) { captures.lastOrNull() ?: WorkflowRepairCapture.Ok(lastSnapshot) }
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
            val index = executeCount
            executeCount++
            onExecute(executeCount)
            return actions.getOrElse(index) {
                WorkflowRepairActionOutcome(rawStep(call), null, true)
            }
        }
    }

    private fun repairCallbacks(
        steps: MutableList<Pair<TaskStepData, WorkflowStep?>> = mutableListOf(),
        verify: suspend (UiSnapshot, String?, Boolean, WorkflowRepairVerifyContext) -> WorkflowRepairVerification =
            { _, _, _, _ -> WorkflowRepairVerification(false, "not-verified") },
        isCancelled: () -> Boolean = { false },
    ): WorkflowRepairCallbacks = WorkflowRepairCallbacks(
        isCancelled = isCancelled,
        awaitConfirmation = { ConfirmationChoice.APPROVED },
        onStep = { step, recorded, _ -> steps += step to recorded },
        onProgress = {},
        onAudit = { _, _, _, _, _ -> },
        verify = verify,
    )

    private fun repairRequest(
        maxActions: Int = 6,
        maxDurationMs: Long = 60_000L,
        step: WorkflowStep = WorkflowStep(type = "tap", label = "点击设置", target = Selector(text = "设置")),
        failureDispatched: Boolean = false,
    ): WorkflowRepairRequest = WorkflowRepairRequest(
        workflowName = "测试流程",
        workflowGoal = "测试流程",
        stepPath = "2",
        step = step,
        failureKind = RepairableFailureKind.SELECTOR_NOT_FOUND.wire,
        failureCode = "element_not_found",
        failureMessage = "目标元素不存在或已消失，未执行动作",
        maxActions = maxActions,
        maxDurationMs = maxDurationMs,
        policy = WorkflowPolicy(aiFallback = true),
        failureDispatched = failureDispatched,
    )

    private class FakeRepairRunner(
        private val block: suspend (WorkflowRepairRequest, WorkflowRepairCallbacks) -> WorkflowRepairOutcome,
    ) : WorkflowAiRepairRunner {
        val requests = mutableListOf<WorkflowRepairRequest>()
        var calls = 0

        override suspend fun repair(
            request: WorkflowRepairRequest,
            callbacks: WorkflowRepairCallbacks,
        ): WorkflowRepairOutcome {
            calls++
            requests += request
            return block(request, callbacks)
        }
    }

    private fun session(
        runner: WorkflowAiRepairRunner?,
        state: WorkflowFallbackState = WorkflowFallbackState(),
        records: MutableList<TaskStepData> = mutableListOf(),
        verify: suspend (WorkflowStep, RepairableFailureKind, UiSnapshot, String?, Boolean, WorkflowRepairVerifyContext) -> WorkflowRepairVerification =
            { _, _, _, _, _, _ -> WorkflowRepairVerification(true, "后置校验通过：测试特征") },
        cancelled: () -> Boolean = { false },
    ): Pair<WorkflowFallbackSession, MutableList<TaskStepData>> {
        val session = WorkflowFallbackSession(
            runner = runner,
            state = state,
            recordStep = { records += it },
            updateProgress = {},
            audit = { _, _, _, _, _ -> },
            isCancelled = cancelled,
            awaitConfirmation = { ConfirmationChoice.APPROVED },
            verify = verify,
        )
        return session to records
    }

    private fun workflow(
        fallback: Boolean = true,
        maxSteps: Int = 6,
        maxDurationMs: Long = 120_000L,
        steps: List<WorkflowStep>,
    ): WorkflowDefinition = WorkflowDefinition(
        id = "wf_orig",
        name = "打开 WLAN",
        steps = steps,
        policy = WorkflowPolicy(aiFallback = fallback, aiFallbackMaxSteps = maxSteps, maxDurationMs = maxDurationMs),
    )

    // ------------------------------------------------------------------
    // 1) Policy: trigger gates, failure classes, step coercion
    // ------------------------------------------------------------------

    @Test
    fun aiFallbackDisabledNeverTriggers() {
        val policy = WorkflowPolicy(aiFallback = false)
        val step = WorkflowStep(type = "tap", target = Selector(text = "设置"))
        val decision = WorkflowFallbackPolicy.triggerDecision(
            policy = policy,
            step = step,
            failureCode = "element_not_found",
            failureMessage = "目标元素不存在",
            deviceLocked = false,
            autoUnlockFlow = false,
            repairActionsUsed = 0,
            elapsedMs = 1000,
            runnerAvailable = true,
        )
        assertEquals(WorkflowFallbackTrigger.Rejected("ai_fallback_disabled"), decision)

        val records = mutableListOf<TaskStepData>()
        val runner = FakeRepairRunner { _, _ -> error("runner must not be called") }
        val (session, _) = session(runner, records = records)
        val resolution = runBlocking {
            session.handleFailure(
                workflow = workflow(fallback = false, steps = listOf(step)),
                step = step,
                path = "1",
                failureCode = "element_not_found",
                failureMessage = "目标元素不存在",
                elapsedMs = 1000,
                deviceLocked = false,
                autoUnlockFlow = false,
            )
        }
        assertEquals(WorkflowFallbackResolution.NotTriggered, resolution)
        assertEquals(0, runner.calls)
        assertTrue(records.isEmpty())
    }

    @Test
    fun aiFallbackStepRangeIsCoercedAndLegacyPolicyDecodesDefaultSix() {
        assertEquals(6, WorkflowPolicy().aiFallbackMaxSteps)
        assertEquals(6, WorkflowFallbackPolicy.effectiveMaxSteps(WorkflowPolicy(aiFallbackMaxSteps = 6)))
        assertEquals(6, WorkflowFallbackPolicy.effectiveMaxSteps(WorkflowPolicy(aiFallbackMaxSteps = 99)))
        assertEquals(1, WorkflowFallbackPolicy.effectiveMaxSteps(WorkflowPolicy(aiFallbackMaxSteps = 0)))
        assertEquals(1, WorkflowFallbackPolicy.effectiveMaxSteps(WorkflowPolicy(aiFallbackMaxSteps = -3)))
        val legacy = AppJson.decodeFromString<WorkflowPolicy>(
            """{"allowLockedRun":false,"aiFallback":true,"maxDurationMs":120000,"sendGranted":false}""",
        )
        assertEquals(6, legacy.aiFallbackMaxSteps)
        val roundtrip = AppJson.decodeFromString<WorkflowPolicy>(
            AppJson.encodeToString(WorkflowPolicy(aiFallback = true, aiFallbackMaxSteps = 4)),
        )
        assertEquals(4, roundtrip.aiFallbackMaxSteps)
    }

    @Test
    fun failureClassificationCoversFourRepairableKindsAndExcludesOthers() {
        val tap = WorkflowStep(type = "tap", target = Selector(text = "设置"))
        assertEquals(
            RepairableFailureKind.SELECTOR_NOT_FOUND,
            WorkflowFallbackPolicy.classifyFailure(tap, "element_not_found", "目标元素不存在或已消失，未执行动作"),
        )
        assertEquals(
            RepairableFailureKind.PRECONDITION_TIMEOUT,
            WorkflowFallbackPolicy.classifyFailure(tap, "precondition_timeout", "等待特征超时（precondition_timeout）"),
        )
        val waitFor = WorkflowStep(type = "wait_for", label = "等待完成")
        assertEquals(
            RepairableFailureKind.PRECONDITION_TIMEOUT,
            WorkflowFallbackPolicy.classifyFailure(waitFor, "action_failed", "等待特征超时（wait_timeout）：等待「完成」"),
        )
        assertEquals(
            RepairableFailureKind.POSTCHECK_FAILED,
            WorkflowFallbackPolicy.classifyFailure(tap, "action_uncertain", "动作已派发但后置校验未通过（结果不确定，未重试）：等待特征超时"),
        )
        assertEquals(
            RepairableFailureKind.POSTCHECK_FAILED,
            WorkflowFallbackPolicy.classifyFailure(tap, "postcheck_failed", "点击后开关仍为关闭"),
        )
        val pkgStep = WorkflowStep(type = "tap", packageName = "com.android.settings", target = Selector(text = "WLAN"))
        assertEquals(
            RepairableFailureKind.UI_MISMATCH,
            WorkflowFallbackPolicy.classifyFailure(pkgStep, "wrong_package", "当前前台 App 不是期望的 com.android.settings"),
        )
        // Non-repairable / prohibited failures.
        assertEquals(null, WorkflowFallbackPolicy.classifyFailure(tap, "action_failed", "缺少目标选择器"))
        assertEquals(null, WorkflowFallbackPolicy.classifyFailure(tap, "protected_app", "微信硬保护"))
        assertEquals(null, WorkflowFallbackPolicy.classifyFailure(tap, "sensitive_app", "敏感 App"))
        assertEquals(null, WorkflowFallbackPolicy.classifyFailure(tap, "device_locked", "设备已锁屏"))
        assertEquals(null, WorkflowFallbackPolicy.classifyFailure(tap, "invalid_workflow", "流程无效"))
        assertEquals(null, WorkflowFallbackPolicy.classifyFailure(tap, "cancelled", "已取消"))
        assertEquals(null, WorkflowFallbackPolicy.classifyFailure(tap, "confirmation_rejected", "用户拒绝"))
        val aiGoal = WorkflowStep(type = "ai_goal", label = "AI 目标")
        assertEquals(null, WorkflowFallbackPolicy.classifyFailure(aiGoal, "element_not_found", "目标元素不存在"))
    }

    @Test
    fun fourRepairableFailuresTriggerAllowed() {
        val policy = WorkflowPolicy(aiFallback = true)
        val step = WorkflowStep(type = "tap", target = Selector(text = "设置"))
        val cases = listOf(
            Triple(step, "element_not_found", "目标元素不存在，已消失") to RepairableFailureKind.SELECTOR_NOT_FOUND,
            Triple(step, "precondition_timeout", "前置等待超时：设置") to RepairableFailureKind.PRECONDITION_TIMEOUT,
            Triple(step, "action_uncertain", "动作已派发但后置校验未通过（结果不确定，未重试）") to RepairableFailureKind.POSTCHECK_FAILED,
            Triple(step.copy(packageName = "com.android.settings"), "wrong_package", "当前前台 App 不是期望的 com.android.settings") to RepairableFailureKind.UI_MISMATCH,
        )
        for ((input, expectedKind) in cases) {
            val (s, code, message) = input
            val decision = WorkflowFallbackPolicy.triggerDecision(
                policy = policy,
                step = s,
                failureCode = code,
                failureMessage = message,
                deviceLocked = false,
                autoUnlockFlow = false,
                repairActionsUsed = 0,
                elapsedMs = 1000,
                runnerAvailable = true,
            )
            val allowed = decision as? WorkflowFallbackTrigger.Allowed
            assertNotNull("expected allowed for $code/$message, got $decision", allowed)
            assertEquals(expectedKind, allowed!!.failure)
            assertEquals(6, allowed.maxActions)
            assertEquals(119_000L, allowed.remainingMs)
        }
    }

    @Test
    fun prohibitedScenariosAndExhaustedBudgetsNeverAllowRepair() {
        val policy = WorkflowPolicy(aiFallback = true)
        val step = WorkflowStep(type = "tap", target = Selector(text = "设置"))
        fun decide(
            s: WorkflowStep = step,
            code: String = "element_not_found",
            message: String = "目标元素不存在",
            locked: Boolean = false,
            autoUnlock: Boolean = false,
            used: Int = 0,
            elapsed: Long = 1000,
            runner: Boolean = true,
            p: WorkflowPolicy = policy,
        ) = WorkflowFallbackPolicy.triggerDecision(
            policy = p, step = s, failureCode = code, failureMessage = message,
            deviceLocked = locked, autoUnlockFlow = autoUnlock,
            repairActionsUsed = used, elapsedMs = elapsed, runnerAvailable = runner,
        )

        assertEquals(WorkflowFallbackTrigger.Rejected("ai_goal_excluded"), decide(s = WorkflowStep(type = "ai_goal")))
        assertEquals(WorkflowFallbackTrigger.Rejected("locked_or_unlock_flow"), decide(locked = true))
        assertEquals(WorkflowFallbackTrigger.Rejected("locked_or_unlock_flow"), decide(autoUnlock = true))
        assertEquals(WorkflowFallbackTrigger.Rejected("non_repairable_failure"), decide(code = "invalid_workflow"))
        assertEquals(WorkflowFallbackTrigger.Rejected("non_repairable_failure"), decide(code = "blocked"))
        val repeatBlock = WorkflowStep(type = "repeat", repeat = dev.droidcue.app.data.RepeatSpec(mode = "count", count = 2))
        assertEquals(WorkflowFallbackTrigger.Rejected("repeat_block_not_a_step"), decide(s = repeatBlock))
        assertEquals(
            "ai_repair_unavailable",
            (decide(runner = false) as WorkflowFallbackTrigger.Exhausted).code,
        )
        assertEquals(
            "ai_repair_max_steps",
            (decide(used = 6) as WorkflowFallbackTrigger.Exhausted).code,
        )
        assertEquals(
            "ai_repair_timeout",
            (decide(elapsed = 120_000L) as WorkflowFallbackTrigger.Exhausted).code,
        )
        val allowed = decide(used = 2) as WorkflowFallbackTrigger.Allowed
        assertEquals(4, allowed.maxActions)
    }

    @Test
    fun durationBudgetRespectsWorkflowPolicyAndTaskCap() {
        assertEquals(3_000L, WorkflowFallbackPolicy.remainingDurationMs(WorkflowPolicy(maxDurationMs = 5_000L), 2_000L))
        assertEquals(0L, WorkflowFallbackPolicy.remainingDurationMs(WorkflowPolicy(maxDurationMs = 5_000L), 8_000L))
        assertEquals(
            AgentLoopPolicy.TASK_MAX_DURATION_MS,
            WorkflowFallbackPolicy.effectiveMaxDurationMs(WorkflowPolicy(maxDurationMs = 99_999_999L)),
        )
        assertEquals(
            120_000L,
            WorkflowFallbackPolicy.effectiveMaxDurationMs(WorkflowPolicy(maxDurationMs = 0L)),
        )
    }

    // ------------------------------------------------------------------
    // 2) Bounded loop controller
    // ------------------------------------------------------------------

    @Test
    fun controllerStopsAtSixActionsAndNeverExecutesSeventh() = runBlocking {
        val provider = FakeProvider(*Array(10) { { ModelDecision(null, listOf(tapCall())) } })
        val steps = mutableListOf<Pair<TaskStepData, WorkflowStep?>>()
        val callbacks = repairCallbacks(steps = steps, verify = { _, _, _, _ -> WorkflowRepairVerification(false, "未满足") })
        // Pre-dispatch failed attempts (not dispatched) still consume the shared action budget.
        val host = FakeHost(
            captures = listOf(WorkflowRepairCapture.Ok(snapshot())),
            actions = List(10) {
                val call = tapCall(elementId = it + 1)
                WorkflowRepairActionOutcome(rawStep(call), null, false, dispatched = false)
            },
        )
        val outcome = WorkflowRepairLoopController.run(
            request = repairRequest(maxActions = 6),
            callbacks = callbacks,
            host = host,
            provider = provider,
        )
        assertTrue(outcome is WorkflowRepairOutcome.Failed)
        val failed = outcome as WorkflowRepairOutcome.Failed
        assertEquals("ai_repair_max_steps", failed.code)
        assertEquals(6, failed.actionsUsed)
        assertEquals(6, host.executeCount)
        // After the last action a read-only finish-only round is offered; it cannot execute a 7th action.
        assertEquals(7, provider.decisions.size)
        assertEquals(6, steps.size)
        assertTrue(provider.decisions.all { it.toolCalls.first().name == "tap" })

        // 阻断2: once a repair action is really dispatched without a verified result, the next
        // round is read-only and a different changing tool aimed at the same operation is blocked.
        val lockProvider = FakeProvider(
            { ModelDecision(null, listOf(tapCall())) },
            { ModelDecision(null, listOf(tapCallWithTool("swipe"))) },
        )
        val lockHost = FakeHost(
            captures = listOf(WorkflowRepairCapture.Ok(snapshot())),
            actions = listOf(
                WorkflowRepairActionOutcome(rawStep(tapCall()), null, true, dispatched = true),
            ),
        )
        val lockOutcome = WorkflowRepairLoopController.run(
            request = repairRequest(maxActions = 6),
            callbacks = repairCallbacks(verify = { _, _, _, _ -> WorkflowRepairVerification(false, "未满足") }),
            host = lockHost,
            provider = lockProvider,
        )
        assertEquals("needs_user", (lockOutcome as WorkflowRepairOutcome.Blocked).code)
        assertEquals(1, lockOutcome.actionsUsed)
        assertEquals(1, lockHost.executeCount)
        val secondToolNames = lockProvider.toolSets[1].map { it.name }.toSet()
        assertTrue(secondToolNames.all { it in WorkflowRepairTools.READ_ONLY_UNCERTAIN })
    }

    private fun tapCallWithTool(tool: String): ModelToolCall = ModelToolCall(
        id = "call_$tool",
        name = tool,
        arguments = buildJsonObject {
            put("snapshotId", "s1")
            put("x1", 500); put("y1", 700); put("x2", 500); put("y2", 300); put("durationMs", 300)
        },
    )

    @Test
    fun controllerAcceptsExplicitPostconditionAfterAction() = runBlocking {
        val step = WorkflowStep(
            type = "tap",
            label = "点击 WLAN",
            target = Selector(text = "WLAN"),
            expect = dev.droidcue.app.data.Feature(type = "visible_text", text = "WLAN 已开启"),
        )
        val provider = FakeProvider({ ModelDecision(null, listOf(tapCall())) })
        val steps = mutableListOf<Pair<TaskStepData, WorkflowStep?>>()
        val verifyCalls = mutableListOf<Pair<String?, Boolean>>()
        val callbacks = repairCallbacks(steps = steps, verify = { _, evidence, explicitOnly, _ ->
            verifyCalls += evidence to explicitOnly
            if (explicitOnly) WorkflowRepairVerification(true, "后置校验通过：WLAN 已开启")
            else WorkflowRepairVerification(false, "need finish")
        })
        val recorded = WorkflowStep(type = "tap", label = "点击 WLAN", packageName = "com.android.settings", target = Selector(text = "WLAN"))
        val host = FakeHost(
            captures = listOf(
                WorkflowRepairCapture.Ok(snapshot("s1")),
                WorkflowRepairCapture.Ok(snapshot("s2", pageText = "WLAN 已开启")),
            ),
            actions = listOf(WorkflowRepairActionOutcome(rawStep(tapCall()), recorded, true)),
        )
        val outcome = WorkflowRepairLoopController.run(
            request = repairRequest(step = step),
            callbacks = callbacks,
            host = host,
            provider = provider,
        )
        assertTrue(outcome is WorkflowRepairOutcome.Repaired)
        val repaired = outcome as WorkflowRepairOutcome.Repaired
        assertEquals(1, repaired.actionsUsed)
        assertEquals(1, provider.decisions.size)
        assertEquals(1, host.executeCount)
        assertEquals(1, steps.size)
        assertEquals(recorded, steps[0].second)
        assertEquals(listOf<Pair<String?, Boolean>>(null to true), verifyCalls)
    }

    @Test
    fun controllerRejectsPlainTextAndForgedFinish() = runBlocking {
        // Plain text (no tool call) never succeeds.
        var provider = FakeProvider({ ModelDecision("我已经修好了", emptyList()) })
        var host = FakeHost(captures = listOf(WorkflowRepairCapture.Ok(snapshot())))
        var outcome = WorkflowRepairLoopController.run(
            repairRequest(),
            repairCallbacks(),
            host,
            provider,
        )
        assertEquals("ai_repair_unverified", (outcome as WorkflowRepairOutcome.Failed).code)
        assertEquals(0, host.executeCount)

        // Forged finish evidence not present on fresh readback is rejected.
        provider = FakeProvider({ ModelDecision(null, listOf(finishCall("完成", evidence = "不存在的证据"))) })
        host = FakeHost(captures = listOf(WorkflowRepairCapture.Ok(snapshot(pageText = "真实界面"))))
        val verifyCalls = mutableListOf<Pair<String?, Boolean>>()
        val callbacks = repairCallbacks(verify = { snap, evidence, explicitOnly, _ ->
            verifyCalls += evidence to explicitOnly
            val visible = evidence != null && snap.pageText.contains(evidence)
            if (visible) WorkflowRepairVerification(true, "回读证据已确认")
            else WorkflowRepairVerification(false, "回读界面中未找到 evidence")
        })
        outcome = WorkflowRepairLoopController.run(
            repairRequest(failureDispatched = true), callbacks, host, provider,
        )
        val failed = outcome as WorkflowRepairOutcome.Failed
        assertEquals("ai_repair_verification_failed", failed.code)
        assertEquals(0, failed.actionsUsed)
        assertEquals(0, host.executeCount)
        assertEquals(listOf<Pair<String?, Boolean>>("不存在的证据" to false), verifyCalls)

        // H1: a zero-action finish on an unexecuted changing step is rejected before any readback.
        provider = FakeProvider({ ModelDecision(null, listOf(finishCall("完成", evidence = "真实界面"))) })
        host = FakeHost(captures = listOf(WorkflowRepairCapture.Ok(snapshot(pageText = "真实界面"))))
        val zeroVerify = mutableListOf<Pair<String?, Boolean>>()
        outcome = WorkflowRepairLoopController.run(
            repairRequest(),
            repairCallbacks(verify = { _, evidence, explicitOnly, _ ->
                zeroVerify += evidence to explicitOnly
                WorkflowRepairVerification(true, "不应被调用")
            }),
            host,
            provider,
        )
        val zeroFailed = outcome as WorkflowRepairOutcome.Failed
        assertEquals("ai_repair_unverified", zeroFailed.code)
        assertEquals(0, zeroFailed.actionsUsed)
        assertEquals(0, host.executeCount)
        assertTrue(zeroVerify.isEmpty())
    }

    @Test
    fun controllerHonorsTimeoutCancellationBlockedAndRejectedTools() = runBlocking {
        // Timeout: fake clock advances past deadline during one action.
        var now = 0L
        val provider = FakeProvider(*Array(5) { { ModelDecision(null, listOf(tapCall())) } })
        val host = FakeHost(
            captures = listOf(WorkflowRepairCapture.Ok(snapshot())),
            onExecute = { now += 50L },
        )
        val callbacks = repairCallbacks(verify = { _, _, _, _ -> WorkflowRepairVerification(false, "未满足") })
        var outcome = WorkflowRepairLoopController.run(
            repairRequest(maxActions = 6, maxDurationMs = 20L),
            callbacks,
            host,
            provider,
            clock = { now },
        )
        val timeout = outcome as WorkflowRepairOutcome.Failed
        assertEquals("ai_repair_timeout", timeout.code)
        assertEquals(1, timeout.actionsUsed)

        // Cancellation before capture never calls host/provider.
        val blockedHost = FakeHost(captures = listOf(WorkflowRepairCapture.Blocked("device_locked", "设备已锁屏")))
        val unusedProvider = FakeProvider({ error("provider must not be called") })
        outcome = WorkflowRepairLoopController.run(
            repairRequest(),
            repairCallbacks(isCancelled = { true }),
            blockedHost,
            unusedProvider,
        )
        assertEquals(WorkflowRepairOutcome.Cancelled("cancelled_by_user", 0), outcome)
        assertEquals(0, blockedHost.captureCount)

        // Blocked capture stops before model call.
        outcome = WorkflowRepairLoopController.run(
            repairRequest(),
            repairCallbacks(),
            blockedHost,
            unusedProvider,
        )
        assertEquals(WorkflowRepairOutcome.Blocked("device_locked", "设备已锁屏", 0), outcome)
        assertEquals(0, unusedProvider.decisions.size)

        // Unsupported tool is rejected without executing anything.
        val repeatCall = ModelToolCall("r1", "repeat", buildJsonObject { put("snapshotId", "s1") })
        val repeatProvider = FakeProvider({ ModelDecision(null, listOf(repeatCall)) })
        val cleanHost = FakeHost(captures = listOf(WorkflowRepairCapture.Ok(snapshot())))
        outcome = WorkflowRepairLoopController.run(repairRequest(), repairCallbacks(), cleanHost, repeatProvider)
        assertEquals("ai_repair_tool_rejected", (outcome as WorkflowRepairOutcome.Failed).code)
        assertEquals(0, cleanHost.executeCount)

        // Model request failure terminates with error code.
        val failingProvider = object : ModelProvider {
            override val displayName = "failing"
            override suspend fun decide(
                systemPrompt: String,
                turn: ModelTurn,
                tools: List<ToolSpec>,
                maxOutputTokens: Int?,
                onDelta: ((String) -> Unit)?,
            ): ModelDecision {
                delay(1)
                throw dev.droidcue.app.provider.ModelException("模型不可用")
            }
            override suspend fun complete(
                systemPrompt: String,
                userPrompt: String,
                screenshotBase64: String?,
                maxOutputTokens: Int?,
                onDelta: ((String) -> Unit)?,
            ): String = error("unused")
        }
        outcome = WorkflowRepairLoopController.run(
            repairRequest(),
            repairCallbacks(),
            FakeHost(captures = listOf(WorkflowRepairCapture.Ok(snapshot()))),
            failingProvider,
        )
        assertEquals("model_error", (outcome as WorkflowRepairOutcome.Failed).code)
    }

    @Test
    fun repairToolsExcludeRepeatAndRouteToolsButKeepActionSet() {
        val names = WorkflowRepairTools.specs.map { it.name }.toSet()
        assertFalse("repeat" in names)
        assertFalse("plan_routes" in names)
        assertFalse("next_route" in names)
        assertTrue("tap" in names)
        assertTrue("set_toggle" in names)
        assertTrue("type" in names)
        assertTrue("launch_app" in names)
        assertTrue("wait_for" in names)
        assertTrue("finish" in names)
        assertEquals(names, WorkflowRepairTools.allowedNames)
    }

    // ------------------------------------------------------------------
    // 3) Fallback session: records, budget, termination
    // ------------------------------------------------------------------

    @Test
    fun repairableFailureRunsFakeRunnerAndRecordsAiRepairStepsWithPersistedMetadata() = runBlocking {
        val step = WorkflowStep(type = "tap", label = "点击 WLAN", target = Selector(text = "WLAN"))
        val wf = workflow(steps = listOf(step))
        val recordedStep = WorkflowStep(
            id = "s_new",
            type = "tap",
            label = "点击 WLAN 和网络",
            packageName = "com.android.settings",
            target = Selector(text = "WLAN 和网络"),
        )
        val runner = FakeRepairRunner { _, callbacks ->
            callbacks.onStep(rawStep(tapCall(elementId = 7), summary = "点击「WLAN 和网络」"), recordedStep, true)
            WorkflowRepairOutcome.Repaired("已修复", "后置校验通过：测试特征", 1)
        }
        val (session, records) = session(runner)
        val resolution = session.handleFailure(
            workflow = wf,
            step = step,
            path = "2",
            failureCode = "element_not_found",
            failureMessage = "目标元素不存在或已消失，未执行动作",
            elapsedMs = 2000,
            deviceLocked = false,
            autoUnlockFlow = false,
        )
        assertEquals(WorkflowFallbackResolution.Repaired("已修复"), resolution)
        assertEquals(1, runner.calls)
        val request = runner.requests.single()
        assertEquals("打开 WLAN", request.workflowName)
        assertEquals("2", request.stepPath)
        assertEquals("element_not_found", request.failureCode)
        assertEquals(6, request.maxActions)
        assertEquals(118_000L, request.maxDurationMs)
        assertEquals("selector_not_found", request.failureKind)

        assertEquals(2, records.size)
        val actionStep = records[0]
        assertEquals("ai_repair", actionStep.actor)
        assertEquals("2.repair[1]", actionStep.iterationPath)
        assertEquals("success", actionStep.result)
        assertTrue(actionStep.precheck.contains("触发失败：selector_not_found"))
        assertTrue(actionStep.precheck.contains("目标元素不存在"))
        val decoded = AiRepairRecordCodec.decode(actionStep)
        assertNotNull(decoded)
        assertEquals("action", decoded!!.kind)
        assertEquals("2", decoded.failedStepPath)
        assertEquals(1, decoded.stepIndex)
        assertEquals("selector_not_found", decoded.triggerCode)
        assertEquals("tap", decoded.workflowStep?.type)
        assertEquals("WLAN 和网络", decoded.workflowStep?.target?.text)

        val verifyStep = records[1]
        assertEquals("ai_repair", verifyStep.actor)
        assertEquals("2.repair[verify]", verifyStep.iterationPath)
        assertEquals("success", verifyStep.result)
        assertTrue(verifyStep.postcheck.contains("后置校验通过"))
        assertEquals(1, session.repairActionsUsed)
    }

    @Test
    fun allFourRepairableFailuresInvokeRunnerWithMatchingFailureKind() = runBlocking {
        data class Case(
            val step: WorkflowStep,
            val code: String,
            val message: String,
            val expected: RepairableFailureKind,
        )
        val base = WorkflowStep(type = "tap", label = "点击设置", target = Selector(text = "设置"))
        val cases = listOf(
            Case(base, "element_not_found", "目标元素不存在或已消失，未执行动作", RepairableFailureKind.SELECTOR_NOT_FOUND),
            Case(base.copy(precondition = dev.droidcue.app.data.Feature(type = "visible_text", text = "设置")), "precondition_timeout", "等待特征超时（precondition_timeout）：设置", RepairableFailureKind.PRECONDITION_TIMEOUT),
            Case(base.copy(expect = dev.droidcue.app.data.Feature(type = "visible_text", text = "已开启")), "action_uncertain", "动作已派发但后置校验未通过（结果不确定，未重试）", RepairableFailureKind.POSTCHECK_FAILED),
            Case(base.copy(packageName = "com.android.settings"), "wrong_package", "当前前台 App 不是期望的 com.android.settings", RepairableFailureKind.UI_MISMATCH),
        )
        for (case in cases) {
            val runner = FakeRepairRunner { _, callbacks ->
                callbacks.onStep(rawStep(tapCall()), null, false)
                WorkflowRepairOutcome.Repaired("已修复", "校验通过", 1)
            }
            val (session, records) = session(runner)
            val wf = workflow(steps = listOf(case.step))
            val resolution = session.handleFailure(
                wf, case.step, "1", case.code, case.message, 1000, deviceLocked = false, autoUnlockFlow = false,
            )
            assertTrue("expected repaired for ${case.code}: $resolution", resolution is WorkflowFallbackResolution.Repaired)
            assertEquals(case.expected.wire, runner.requests.single().failureKind)
            assertTrue(records.any { it.actor == "ai_repair" && it.iterationPath == "1.repair[1]" })
            assertTrue(records.any { it.actor == "ai_repair" && it.iterationPath == "1.repair[verify]" })
        }
        // wait_for failure with legacy action_failed code still maps to precondition timeout.
        val waitFor = WorkflowStep(type = "wait_for", label = "等待完成", expect = dev.droidcue.app.data.Feature(type = "visible_text", text = "完成"))
        val runner = FakeRepairRunner { _, _ -> WorkflowRepairOutcome.Repaired("ok", "ok", 0) }
        val (session, _) = session(runner)
        val res = session.handleFailure(
            workflow(steps = listOf(waitFor)), waitFor, "1", "action_failed",
            "等待特征超时（wait_timeout）：等待「完成」", 1000, false, false,
        )
        assertTrue(res is WorkflowFallbackResolution.Repaired)
        assertEquals("precondition_timeout", runner.requests.single().failureKind)
    }

    @Test
    fun blockedCancelledAiGoalLockedAndNonRepairableDoNotTrigger() = runBlocking {
        val base = WorkflowStep(type = "tap", label = "点击设置", target = Selector(text = "设置"))
        val cases = listOf(
            Triple(base.copy(type = "ai_goal"), "element_not_found", false to false),
            Triple(base, "element_not_found", true to false),
            Triple(base, "element_not_found", false to true),
            Triple(base.copy(type = "repeat"), "element_not_found", false to false),
            Triple(base, "protected_app", false to false),
            Triple(base, "sensitive_app", false to false),
            Triple(base, "device_locked", false to false),
            Triple(base, "invalid_workflow", false to false),
            Triple(base, "cancelled", false to false),
            Triple(base, "confirmation_rejected", false to false),
            Triple(base, "action_failed", false to false),
        )
        for ((step, code, flags) in cases) {
            val runner = FakeRepairRunner { _, _ -> error("runner must not be called for $code") }
            val (session, records) = session(runner)
            val resolution = session.handleFailure(
                workflow = workflow(steps = listOf(step)),
                step = step,
                path = "1",
                failureCode = code,
                failureMessage = "失败信息",
                elapsedMs = 1000,
                deviceLocked = flags.first,
                autoUnlockFlow = flags.second,
            )
            assertEquals("unexpected trigger for $step/$code/$flags", WorkflowFallbackResolution.NotTriggered, resolution)
            assertEquals(0, runner.calls)
            assertTrue("no AI steps expected for $code", records.isEmpty())
        }
    }

    @Test
    fun repairedStepRecordsActionAndVerificationWithoutMutatingOriginalWorkflow() = runBlocking {
        val steps = listOf(
            WorkflowStep(id = "s1", type = "launch_app", label = "打开设置", packageName = "com.android.settings"),
            WorkflowStep(id = "s2", type = "tap", label = "点击 WLAN", target = Selector(text = "WLAN")),
            WorkflowStep(id = "s3", type = "press_key", label = "返回", key = "back"),
        )
        val wf = workflow(fallback = true, steps = steps)
        val recordedStep = WorkflowStep(
            id = "s_repair",
            type = "tap",
            label = "点击 WLAN 和网络",
            packageName = "com.android.settings",
            target = Selector(text = "WLAN 和网络"),
        )
        val runner = FakeRepairRunner { _, callbacks ->
            callbacks.onStep(rawStep(tapCall(elementId = 2), summary = "点击「WLAN 和网络」"), recordedStep, true)
            WorkflowRepairOutcome.Repaired("点击了 WLAN 和网络", "后置校验通过：WLAN", 1)
        }
        val state = WorkflowFallbackState()
        val (session, records) = session(runner, state = state)
        // The caller (WorkflowRunner) records the original deterministic failure before repair.
        records += WorkflowRunStepRecords.workflowFailure(
            steps[1], "2", "element_not_found", "目标元素不存在或已消失，未执行动作",
        )
        val resolution = session.handleFailure(
            wf, steps[1], "2",
            "element_not_found", "目标元素不存在或已消失，未执行动作",
            elapsedMs = 2000, deviceLocked = false, autoUnlockFlow = false,
        )
        assertTrue(resolution is WorkflowFallbackResolution.Repaired)
        assertEquals(1, runner.calls)
        val originalFailure = records.first { it.actor == "workflow" && it.result == "failed" }
        assertEquals("2", originalFailure.iterationPath)
        assertTrue(originalFailure.error!!.contains("目标元素不存在"))
        val aiSteps = records.filter { it.actor == "ai_repair" }
        assertEquals(2, aiSteps.size)
        assertEquals("2.repair[1]", aiSteps[0].iterationPath)
        assertEquals("点击「WLAN 和网络」", aiSteps[0].actionSummary)
        assertEquals("2.repair[verify]", aiSteps[1].iterationPath)
        assertTrue(aiSteps[0].actionJson?.contains("\"tool\":\"tap\"") == true)
        // Original workflow definition was never mutated.
        assertEquals("wf_orig", wf.id)
        assertEquals(3, wf.steps.size)
        assertEquals("点击 WLAN", wf.steps[1].label)
        assertEquals("s2", wf.steps[1].id)
        assertEquals(1, state.actionsUsed)
    }

    @Test
    fun sharedBudgetStopsAfterSixActionsAndTerminatesRun() = runBlocking {
        val step = WorkflowStep(type = "tap", label = "点击设置", target = Selector(text = "设置"))
        val wf = workflow(steps = listOf(step))
        val state = WorkflowFallbackState()
        val records = mutableListOf<TaskStepData>()

        // First failed step consumes 4 of 6 actions and is repaired.
        // Use a runner that only performs 4 actions on the first call.
        var first = true
        val multiRunner = FakeRepairRunner { request, callbacks ->
            if (first) {
                first = false
                repeat(4) { idx ->
                    callbacks.onStep(rawStep(tapCall(elementId = idx + 1), summary = "步骤 ${idx + 1}"), null, false)
                }
                WorkflowRepairOutcome.Repaired("第一次修复完成", "后置校验通过", 4)
            } else {
                repeat(request.maxActions) { idx ->
                    callbacks.onStep(rawStep(tapCall(elementId = idx + 10), summary = "后续 ${idx + 1}"), null, false)
                }
                WorkflowRepairOutcome.Failed("ai_repair_max_steps", "达到 6 步上限", request.maxActions)
            }
        }
        val (sharedSession, sharedRecords) = session(multiRunner, state = state)
        val firstResolution = sharedSession.handleFailure(wf, step, "1", "element_not_found", "目标缺失", 1000, false, false)
        assertTrue(firstResolution is WorkflowFallbackResolution.Repaired)
        assertEquals(4, state.actionsUsed)

        val secondResolution = sharedSession.handleFailure(wf, step, "1", "element_not_found", "目标缺失", 2000, false, false)
        val secondFailed = secondResolution as WorkflowFallbackResolution.Failed
        assertEquals("ai_repair_max_steps", secondFailed.code)
        assertEquals(2, multiRunner.requests[1].maxActions)
        assertEquals(6, state.actionsUsed)
        val terminal = sharedRecords.last()
        assertEquals("ai_repair", terminal.actor)
        assertEquals("1.repair[stop]", terminal.iterationPath)
        assertEquals("failed", terminal.result)
        assertTrue(terminal.error!!.contains("ai_repair_max_steps"))

        // Third failure: remaining action budget is zero -> no further runner call, terminal failure.
        val thirdResolution = sharedSession.handleFailure(wf, step, "1", "element_not_found", "目标缺失", 3000, false, false)
        assertEquals("ai_repair_max_steps", (thirdResolution as WorkflowFallbackResolution.Failed).code)
        assertEquals(2, multiRunner.requests.size)
        assertEquals(2, multiRunner.calls)
        assertTrue(records.isEmpty())
    }

    @Test
    fun modelUnavailableAndBlockedAndDeniedOutcomesRecordReasonsAndTerminate() = runBlocking {
        val step = WorkflowStep(type = "tap", label = "点击设置", target = Selector(text = "设置"))
        val wf = workflow(steps = listOf(step))
        val cases = listOf(
            Triple(WorkflowRepairOutcome.Failed("no_api_key", "未配置模型 API Key。请到「设置 → 模型」填写后再试。", 0), "failed", "无 API Key"),
            Triple(WorkflowRepairOutcome.Blocked("password_field", "当前页面包含密码或验证码输入框", 1), "failed", "密码页"),
            Triple(WorkflowRepairOutcome.Blocked("protected_app", "微信硬保护", 1), "failed", "硬保护"),
            Triple(WorkflowRepairOutcome.Cancelled("confirmation_rejected", 1), "denied", "拒绝确认"),
            Triple(WorkflowRepairOutcome.Failed("ai_repair_verification_failed", "模型宣布完成但回读校验未通过", 2), "failed", "校验未通过"),
        )
        for ((outcome, expectedResult, label) in cases) {
            val runner = FakeRepairRunner { _, _ -> outcome }
            val (session, records) = session(runner)
            val resolution = session.handleFailure(wf, step, "1", "element_not_found", "目标元素缺失", 1000, false, false)
            when (outcome) {
                is WorkflowRepairOutcome.Failed -> {
                    assertEquals(outcome.code, (resolution as WorkflowFallbackResolution.Failed).code)
                    assertEquals(
                        outcome.code,
                        records.last().error!!.substringAfter("AI 修复终止（").substringBefore("）"),
                    )
                }
                is WorkflowRepairOutcome.Blocked ->
                    assertEquals(outcome.code, (resolution as WorkflowFallbackResolution.Blocked).code)
                is WorkflowRepairOutcome.Cancelled ->
                    assertEquals(outcome.reason, (resolution as WorkflowFallbackResolution.Cancelled).reason)
                else -> error("unexpected")
            }
            val terminal = records.last()
            assertEquals("ai_repair", terminal.actor)
            assertEquals("1.repair[stop]", terminal.iterationPath)
            assertEquals(expectedResult, terminal.result)
            assertTrue("$label: terminal precheck must mention trigger reason", terminal.precheck.contains("触发失败：selector_not_found"))
            assertTrue("$label: terminal error must mention AI termination reason", terminal.error!!.contains("AI 修复终止"))
            // Combined run-level message includes both original failure and repair termination.
            val combined = when (val res = resolution) {
                is WorkflowFallbackResolution.Failed ->
                    WorkflowFallbackMessages.failed("1", step.displayTitle, "element_not_found", "目标元素缺失", res.code, res.message)
                is WorkflowFallbackResolution.Blocked ->
                    WorkflowFallbackMessages.blocked("1", step.displayTitle, "element_not_found", "目标元素缺失", res.code, res.message)
                else -> ""
            }
            if (combined.isNotEmpty()) {
                assertTrue(combined.contains("目标元素缺失"))
                assertTrue(combined.contains(outcome.let { when (it) {
                    is WorkflowRepairOutcome.Failed -> it.code
                    is WorkflowRepairOutcome.Blocked -> it.code
                    else -> ""
                } }))
            }
        }
    }

    @Test
    fun runnerExceptionAndSessionBudgetExceededFailClosed() = runBlocking {
        val step = WorkflowStep(type = "tap", label = "点击设置", target = Selector(text = "设置"))
        val wf = workflow(steps = listOf(step))
        val throwingRunner = object : WorkflowAiRepairRunner {
            override suspend fun repair(request: WorkflowRepairRequest, callbacks: WorkflowRepairCallbacks): WorkflowRepairOutcome =
                throw IllegalStateException("boom")
        }
        val (session, records) = session(throwingRunner)
        val res = session.handleFailure(wf, step, "1", "element_not_found", "目标缺失", 1000, false, false)
        assertEquals("ai_repair_error", (res as WorkflowFallbackResolution.Failed).code)
        assertEquals("1.repair[stop]", records.last().iterationPath)

        // A runner exceeding the passed action budget is failed closed and rejected.
        val overRunner = FakeRepairRunner { _, callbacks ->
            repeat(7) { idx ->
                callbacks.onStep(rawStep(tapCall(elementId = idx + 1)), null, false)
            }
            WorkflowRepairOutcome.Repaired("bad", "bad", 7)
        }
        val (overSession, overRecords) = session(overRunner)
        val overRes = overSession.handleFailure(wf, step, "1", "element_not_found", "目标缺失", 1000, false, false)
        assertEquals("ai_repair_max_steps", (overRes as WorkflowFallbackResolution.Failed).code)
        assertEquals("failed", overRecords.last().result)
        assertEquals("1.repair[stop]", overRecords.last().iterationPath)
    }

    // ------------------------------------------------------------------
    // 4) Draft builder (FR-W16 "将修复另存为草稿")
    // ------------------------------------------------------------------

    private fun sampleOriginal(): WorkflowDefinition = WorkflowDefinition(
        id = "wf_orig",
        name = "打开 WLAN",
        version = 3,
        source = "manual",
        enabled = false,
        draft = false,
        trigger = Trigger(type = "schedule", kind = "daily", time = "08:00"),
        policy = WorkflowPolicy(
            allowLockedRun = true,
            sendGranted = true,
            deleteGranted = true,
            moneyGranted = true,
            securityGranted = true,
            changeGranted = true,
            aiFallback = true,
            maxDurationMs = 90_000L,
        ),
        steps = listOf(
            WorkflowStep(id = "s1", type = "launch_app", label = "打开设置", packageName = "com.android.settings"),
            WorkflowStep(
                id = "s2",
                type = "tap",
                label = "点击 WLAN",
                packageName = "com.android.settings",
                target = Selector(text = "WLAN"),
            ),
            WorkflowStep(id = "s3", type = "press_key", label = "返回", key = "back"),
        ),
    )

    private fun persistedAiActionStep(
        seq: Int,
        path: String,
        triggerCode: String,
        repairWorkflowStep: WorkflowStep?,
        tool: String = (repairWorkflowStep?.type ?: "wait"),
        args: JsonObject = buildJsonObject { put("text", "完成后") },
        result: String = "success",
        summary: String = "AI 修复动作",
        stepIndex: Int = seq,
        repairActionDispatched: Boolean? = if (result == "success" && tool !in setOf("wait_for", "wait")) true else null,
    ): TaskStepData = TaskStepData(
        seq = seq,
        actor = "ai_repair",
        iterationPath = "$path.repair[$seq]",
        actionJson = AiRepairRecordCodec.encodeAction(
            rawActionJson = buildJsonObject {
                put("tool", tool)
                put("args", args)
            }.toString(),
            recordedStep = repairWorkflowStep,
            failedStepPath = path,
            triggerCode = triggerCode,
            triggerMessage = "触发失败原因",
            stepIndex = stepIndex,
            toolFallback = tool,
            argsFallback = args,
            repairActionDispatched = repairActionDispatched,
        ),
        actionSummary = summary,
        targetSummary = "com.android.settings",
        precheck = "触发失败：$triggerCode",
        postcheck = "已下发",
        result = result,
        error = if (result == "success") null else "失败",
        elapsedMs = 120,
    )

    @Test
    fun buildsDraftReplacingFailedStepKeepingOthersAndLeavesOriginalUnchanged() {
        val original = sampleOriginal()
        val originalSnapshot = AppJson.encodeToString(original)
        val repairTap = WorkflowStep(
            id = "tmp1",
            type = "tap",
            label = "点击「WLAN 和网络」",
            packageName = "com.android.settings",
            target = Selector(text = "WLAN 和网络", bounds = "10,20,30,40"),
        )
        val repairWait = WorkflowStep(
            id = "tmp2",
            type = "wait_for",
            label = "等待「WLAN」出现",
            expect = dev.droidcue.app.data.Feature(type = "visible_text", text = "WLAN"),
            timeoutMs = 3000,
        )
        val steps = listOf(
            WorkflowRunStepRecords.workflowFailure(
                original.steps[1], "2", "element_not_found", "目标元素不存在或已消失，未执行动作",
            ).copy(seq = 1),
            persistedAiActionStep(2, "2", "selector_not_found", repairTap, tool = "tap", stepIndex = 1),
            // A failed intermediate attempt must not become a replayable step.
            persistedAiActionStep(3, "2", "selector_not_found", null, tool = "tap", result = "failed", summary = "失败尝试", stepIndex = 2),
            persistedAiActionStep(4, "2", "selector_not_found", repairWait, tool = "wait_for", stepIndex = 3),
            TaskStepData(
                seq = 5,
                actor = "ai_repair",
                iterationPath = "2.repair[verify]",
                actionJson = AiRepairRecordCodec.encodeVerification("2", "selector_not_found", "触发失败", "回读证据已确认"),
                actionSummary = "AI 修复完成校验",
                result = "success",
                postcheck = "回读证据已确认",
            ),
        )
        // Simulate lossless SQLite storage roundtrip of action_json strings.
        val persistedSteps = steps.map { step ->
            step.copy(actionJson = AppJson.parseToJsonElement(step.actionJson).toString())
        }
        var counter = 0
        val result = AiRepairDraftBuilder.build(
            original = original,
            steps = persistedSteps,
            now = 42L,
            idFactory = { "wf_ai_repair_test" },
            stepIdFactory = { "s_fresh_${++counter}" },
        )
        assertTrue(result.error, result.ok)
        val draft = result.workflow!!
        assertNotEquals(original.id, draft.id)
        assertEquals("wf_ai_repair_test", draft.id)
        assertEquals("打开 WLAN · AI 修复草稿", draft.name)
        assertEquals(1, draft.version)
        assertEquals("ai_repair", draft.source)
        assertTrue(draft.draft)
        assertFalse(draft.enabled)
        assertEquals("none", draft.trigger.type)
        assertEquals("once", draft.trigger.kind)
        assertEquals(42L, draft.createdAt)
        assertEquals(42L, draft.updatedAt)
        // Safe default policy for a generated draft.
        assertFalse(draft.policy.allowLockedRun)
        assertTrue(draft.policy.restoreLockState)
        assertFalse(draft.policy.aiFallback)
        assertEquals(6, draft.policy.aiFallbackMaxSteps)
        assertFalse(draft.policy.sendGranted)
        assertFalse(draft.policy.deleteGranted)
        assertFalse(draft.policy.moneyGranted)
        assertFalse(draft.policy.securityGranted)
        assertFalse(draft.policy.changeGranted)

        // Failed step replaced by repair actions; prefix/suffix original steps preserved in order.
        assertEquals(4, draft.steps.size)
        assertEquals(listOf("launch_app", "tap", "wait_for", "press_key"), draft.steps.map { it.type })
        assertEquals("s1", draft.steps[0].id)
        assertEquals("WLAN 和网络", draft.steps[1].target?.text)
        assertEquals("s_fresh_1", draft.steps[1].id)
        assertEquals("等待「WLAN」出现", draft.steps[2].label)
        assertEquals("s_fresh_2", draft.steps[2].id)
        assertEquals("s3", draft.steps[3].id)
        assertEquals("back", draft.steps[3].key)
        // Original workflow/database template untouched.
        assertEquals(originalSnapshot, AppJson.encodeToString(original))
        assertEquals(3, original.steps.size)
        assertEquals("点击 WLAN", original.steps[1].label)
        assertEquals("s2", original.steps[1].id)

        // Codec decodes actionJson after serialization; wait_for is converted to a deterministic step.
        val decodedWait = AiRepairRecordCodec.decode(persistedSteps[3])
        assertEquals("wait_for", decodedWait?.workflowStep?.type)
        assertEquals("WLAN", decodedWait?.workflowStep?.expect?.text)
    }

    @Test
    fun draftReplacesRepeatChildStepAndKeepsSiblingsAndRepeatBlock() {
        val childTap = WorkflowStep(id = "c1", type = "tap", label = "点旧按钮", target = Selector(text = "旧按钮"))
        val childKeep = WorkflowStep(id = "c2", type = "press_key", label = "返回", key = "back")
        val repeat = WorkflowStep(
            id = "r1",
            type = "repeat",
            label = "重复查找",
            repeat = dev.droidcue.app.data.RepeatSpec(mode = "count", count = 2),
            steps = listOf(childTap, childKeep),
        )
        val tail = WorkflowStep(id = "t1", type = "wait_for", label = "等待完成", expect = dev.droidcue.app.data.Feature(type = "visible_text", text = "完成"))
        val original = WorkflowDefinition(id = "wf_repeat", name = "重复流程", steps = listOf(repeat, tail))
        val repair = WorkflowStep(
            id = "tmp",
            type = "tap",
            label = "点新按钮",
            packageName = "com.example.app",
            target = Selector(text = "新按钮"),
        )
        val steps = listOf(
            persistedAiActionStep(1, "1.repeat[2].1", "selector_not_found", repair, tool = "tap"),
            TaskStepData(
                seq = 2,
                actor = "ai_repair",
                iterationPath = "1.repeat[2].1.repair[verify]",
                actionJson = AiRepairRecordCodec.encodeVerification("1.repeat[2].1", "selector_not_found", "缺失", "通过"),
                actionSummary = "AI 修复完成校验",
                result = "success",
            ),
        )
        val result = AiRepairDraftBuilder.build(original, steps, now = 7L, idFactory = { "wf_new" }, stepIdFactory = { "s_new" })
        assertTrue(result.error, result.ok)
        val draft = result.workflow!!
        assertEquals(2, draft.steps.size)
        val newRepeat = draft.steps[0]
        assertTrue(newRepeat.isRepeat)
        assertEquals("r1", newRepeat.id)
        assertEquals(2, newRepeat.repeat?.count)
        assertEquals(listOf("tap", "press_key"), newRepeat.steps.map { it.type })
        assertEquals("s_new", newRepeat.steps[0].id)
        assertEquals("新按钮", newRepeat.steps[0].target?.text)
        assertEquals("c2", newRepeat.steps[1].id)
        assertEquals("t1", draft.steps[1].id)
    }

    @Test
    fun draftBuilderFailsExplicitlyWhenRepairStepsCannotBeReconstructed() {
        val original = sampleOriginal()
        // No repair steps at all.
        val noRepair = AiRepairDraftBuilder.build(
            original,
            listOf(WorkflowRunStepRecords.workflowFailure(original.steps[1], "2", "element_not_found", "缺失")),
        )
        assertFalse(noRepair.ok)
        assertTrue(noRepair.error!!.contains("没有 AI 修复步骤"))
        assertFalse(WorkflowFallbackPolicy.shouldOfferRepairDraft(listOf(TaskStepData(seq = 1, actor = "workflow", result = "failed"))))
        assertFalse(WorkflowFallbackPolicy.shouldOfferRepairDraft(listOf(TaskStepData(seq = 1, actor = "ai_repair"))))

        // Successful AI action with a tool that cannot become a WorkflowStep -> explicit error.
        val unbuildable = listOf(
            persistedAiActionStep(1, "2", "selector_not_found", null, tool = "tap"),
            TaskStepData(
                seq = 2,
                actor = "ai_repair",
                iterationPath = "2.repair[verify]",
                actionJson = AiRepairRecordCodec.encodeVerification("2", "selector_not_found", "缺失", "通过"),
                actionSummary = "AI 修复完成校验",
                result = "success",
            ),
        )
        val unbuildableRes = AiRepairDraftBuilder.build(original, unbuildable)
        assertFalse(unbuildableRes.ok)
        assertTrue(unbuildableRes.error!!.contains("无法转回流程步骤"))

        // Only failed attempts, no successful action and no verify.
        val failedOnly = listOf(
            persistedAiActionStep(1, "2", "selector_not_found", null, tool = "tap", result = "failed"),
        )
        val failedOnlyRes = AiRepairDraftBuilder.build(original, failedOnly)
        assertFalse(failedOnlyRes.ok)
        assertTrue(failedOnlyRes.error!!.contains("缺少成功完成校验"))

        // Repair for a non-existent step path (with successful verify).
        val badPath = listOf(
            TaskStepData(
                seq = 1,
                actor = "ai_repair",
                iterationPath = "99.repair[1]",
                actionJson = AiRepairRecordCodec.encodeAction(
                    rawActionJson = "{}",
                    recordedStep = WorkflowStep(type = "tap", target = Selector(text = "X")),
                    failedStepPath = "99",
                    triggerCode = "selector_not_found",
                    triggerMessage = "缺失",
                    stepIndex = 1,
                    repairActionDispatched = true,
                ),
                actionSummary = "点击 X",
                result = "success",
            ),
            TaskStepData(
                seq = 2,
                actor = "ai_repair",
                iterationPath = "99.repair[verify]",
                actionJson = AiRepairRecordCodec.encodeVerification("99", "selector_not_found", "缺失", "通过"),
                actionSummary = "AI 修复完成校验",
                result = "success",
            ),
        )
        val badPathRes = AiRepairDraftBuilder.build(original, badPath)
        assertFalse(badPathRes.ok)
        assertTrue(badPathRes.error!!.contains("不存在"))

        // Malformed actionJson cannot be silently ignored.
        val malformed = listOf(
            TaskStepData(seq = 1, actor = "ai_repair", iterationPath = "2.repair[1]", actionJson = "not-json", result = "success"),
        )
        val malformedRes = AiRepairDraftBuilder.build(original, malformed)
        assertFalse(malformedRes.ok)
        assertTrue(malformedRes.error!!.contains("无法解析"))

        // Different repair actions for the same template step across manual rounds -> explicit conflict.
        val dupTap = WorkflowStep(type = "tap", target = Selector(text = "WLAN 和网络"))
        val otherTap = WorkflowStep(type = "tap", target = Selector(text = "另一个按钮"))
        fun verify(path: String, seq: Int) = TaskStepData(
            seq = seq,
            actor = "ai_repair",
            iterationPath = "$path.repair[verify]",
            actionJson = AiRepairRecordCodec.encodeVerification(path, "selector_not_found", "缺失", "通过"),
            actionSummary = "AI 修复完成校验",
            result = "success",
        )
        val duplicate = listOf(
            persistedAiActionStep(1, "2", "selector_not_found", dupTap, tool = "tap"),
            verify("2", 2),
            persistedAiActionStep(3, "run_repeat[2].2", "selector_not_found", otherTap, tool = "tap", stepIndex = 1),
            verify("run_repeat[2].2", 4),
        )
        val dupRes = AiRepairDraftBuilder.build(original, duplicate)
        assertFalse(dupRes.ok)
        assertTrue(dupRes.error!!.contains("多次修复") || dupRes.error!!.contains("冲突"))
    }

    @Test
    fun draftBuilderAcceptsRunRecordAndPreservesSubsequentRepeatStep() {
        val original = sampleOriginal().copy(
            steps = listOf(
                WorkflowStep(id = "s1", type = "tap", label = "点击 WLAN", target = Selector(text = "WLAN")),
                WorkflowStep(
                    id = "r1",
                    type = "repeat",
                    label = "重复块",
                    repeat = dev.droidcue.app.data.RepeatSpec(mode = "count", count = 2),
                    steps = listOf(WorkflowStep(id = "c1", type = "press_key", key = "back")),
                ),
            ),
        )
        val repair = WorkflowStep(type = "tap", label = "点击 WLAN 和网络", target = Selector(text = "WLAN 和网络"))
        val run = dev.droidcue.app.data.RunRecord(
            id = "run_1",
            workflowId = original.id,
            workflowVersion = original.version,
            workflowName = original.name,
            triggerType = "manual",
            status = dev.droidcue.app.data.TaskStatus.SUCCEEDED,
            startedAt = 1L,
            finishedAt = 2L,
            steps = listOf(
                WorkflowRunStepRecords.workflowFailure(original.steps[0], "1", "element_not_found", "缺失").copy(seq = 1),
                persistedAiActionStep(2, "1", "selector_not_found", repair, tool = "tap", stepIndex = 1),
                TaskStepData(
                    seq = 3,
                    actor = "ai_repair",
                    iterationPath = "1.repair[verify]",
                    actionJson = AiRepairRecordCodec.encodeVerification("1", "selector_not_found", "缺失", "通过"),
                    actionSummary = "AI 修复完成校验",
                    result = "success",
                ),
                TaskStepData(
                    seq = 4,
                    actor = "workflow",
                    iterationPath = "2.repeat[1].1",
                    actionSummary = "按下按键 back",
                    result = "success",
                ),
            ),
        )
        val result = AiRepairDraftBuilder.build(original, run, now = 100L)
        assertTrue(result.error, result.ok)
        val draft = result.workflow!!
        assertEquals(2, draft.steps.size)
        assertEquals("tap", draft.steps[0].type)
        assertEquals("WLAN 和网络", draft.steps[0].target?.text)
        assertTrue(draft.steps[1].isRepeat)
        assertEquals(1, draft.steps[1].steps.size)
        assertEquals("c1", draft.steps[1].steps[0].id)
    }

    @Test
    fun repairSafetyChecksDoNotBroadenWorkflowGrantsOrBypassHardProtection() {
        val gate = dev.droidcue.app.safety.SafetyGate()
        val settings = dev.droidcue.app.data.AppSettings()
        val narrow = WorkflowPolicy(aiFallback = true)
        val change = gate.assess("切换开关「勿扰模式」", "勿扰模式", "com.android.settings", settings, narrow)
        assertEquals(dev.droidcue.app.safety.RiskLevel.CHANGE, change.level)
        assertTrue(change.mustConfirm)
        assertFalse(
            gate.assess(
                "切换开关「勿扰模式」", "勿扰模式", "com.android.settings", settings,
                narrow.copy(changeGranted = true),
            ).mustConfirm,
        )
        assertTrue(gate.assess("发送消息", "发送", "com.example.chat", settings, narrow).mustConfirm)
        assertFalse(
            gate.assess(
                "发送消息", "发送", "com.example.chat", settings,
                narrow.copy(sendGranted = true),
            ).mustConfirm,
        )
        assertTrue(gate.assess("确认支付", "支付", "com.example.shop", settings, narrow.copy(moneyGranted = true)).mustConfirm)
        assertTrue(gate.assess("删除这条记录", "删除", "com.example.app", settings, narrow.copy(deleteGranted = true)).mustConfirm)
        val wechat = gate.assess(
            "打开 App 微信", "微信", "com.tencent.mm", settings,
            narrow.copy(sendGranted = true, changeGranted = true, securityGranted = true),
            readOnly = true,
        )
        assertTrue(wechat.hardProtected)
        val wallet = gate.assess("打开应用", "", "com.huawei.wallet", settings, narrow, readOnly = true)
        assertEquals(dev.droidcue.app.safety.RiskLevel.SECURITY, wallet.level)
        assertTrue(wallet.reason.contains("敏感"))
        // Repair tool schema exposes only screen/navigation actions; no unlock/pattern/PIN tool exists.
        val names = WorkflowRepairTools.allowedNames
        assertTrue(
            names.none {
                it.contains("unlock", ignoreCase = true) ||
                    it.contains("pattern", ignoreCase = true) ||
                    it.contains("pin", ignoreCase = true) ||
                    it == "repeat" ||
                    it == "plan_routes" ||
                    it == "next_route"
            },
        )
    }

    @Test
    fun repairConfirmationDeniedTerminatesAndRecordsDeniedStep() = runBlocking {
        val step = WorkflowStep(type = "tap", label = "点击删除", target = Selector(text = "删除"))
        val runner = FakeRepairRunner { _, callbacks ->
            val choice = callbacks.awaitConfirmation(
                ConfirmationRequest(
                    title = "要删除这项内容吗？",
                    targetApp = "设置",
                    action = "点击删除",
                    objectText = "删除",
                    riskLabel = "删除",
                    riskNote = "删除始终需要确认",
                ),
            )
            if (choice == ConfirmationChoice.DENIED) {
                WorkflowRepairOutcome.Cancelled("confirmation_rejected", 1)
            } else {
                WorkflowRepairOutcome.Repaired("不应发生", "不应发生", 1)
            }
        }
        val records = mutableListOf<TaskStepData>()
        val session = WorkflowFallbackSession(
            runner = runner,
            state = WorkflowFallbackState(),
            recordStep = { records += it },
            updateProgress = {},
            audit = { _, _, _, _, _ -> },
            isCancelled = { false },
            awaitConfirmation = { ConfirmationChoice.DENIED },
            verify = { _, _, _, _, _, _ -> WorkflowRepairVerification(true, "不应发生") },
        )
        val resolution = session.handleFailure(
            workflow = workflow(steps = listOf(step)),
            step = step,
            path = "1",
            failureCode = "element_not_found",
            failureMessage = "目标元素不存在",
            elapsedMs = 1000,
            deviceLocked = false,
            autoUnlockFlow = false,
        )
        val cancelled = resolution as WorkflowFallbackResolution.Cancelled
        assertEquals("confirmation_rejected", cancelled.reason)
        assertTrue(cancelled.detail.contains("CANCELLED"))
        assertTrue(cancelled.detail.contains("confirmation_rejected"))
        assertTrue(cancelled.detail.contains("步骤 1"))
        assertTrue(cancelled.detail.contains("目标元素不存在"))
        assertEquals(1, runner.calls)
        val terminal = records.last()
        assertEquals("ai_repair", terminal.actor)
        assertEquals("1.repair[stop]", terminal.iterationPath)
        assertEquals("denied", terminal.result)
        assertTrue(terminal.error!!.contains("confirmation_rejected"))
        assertTrue(terminal.precheck.contains("触发失败"))
    }

    @Test
    fun cancellationDuringRepairRecordsTerminalStepAndRethrows() = runBlocking {
        val step = WorkflowStep(type = "tap", label = "点击设置", target = Selector(text = "设置"))
        val runner = FakeRepairRunner { _, _ -> throw kotlinx.coroutines.CancellationException("run cancelled") }
        val records = mutableListOf<TaskStepData>()
        val session = WorkflowFallbackSession(
            runner = runner,
            state = WorkflowFallbackState(),
            recordStep = { records += it },
            updateProgress = {},
            audit = { _, _, _, _, _ -> },
            isCancelled = { false },
            awaitConfirmation = { ConfirmationChoice.APPROVED },
            verify = { _, _, _, _, _, _ -> WorkflowRepairVerification(true, "ok") },
        )
        var thrown = false
        try {
            session.handleFailure(
                workflow = workflow(steps = listOf(step)),
                step = step,
                path = "1",
                failureCode = "element_not_found",
                failureMessage = "目标元素不存在",
                elapsedMs = 1000,
                deviceLocked = false,
                autoUnlockFlow = false,
            )
        } catch (_: kotlinx.coroutines.CancellationException) {
            thrown = true
        }
        assertTrue(thrown)
        val terminal = records.last()
        assertEquals("ai_repair", terminal.actor)
        assertEquals("1.repair[stop]", terminal.iterationPath)
        assertEquals("failed", terminal.result)
        assertTrue(terminal.error!!.contains("cancelled_by_user"))
    }

    @Test
    fun maxStepsFailureReturnsFailedResolutionWithActionAndTerminalRecords() = runBlocking {
        val steps = listOf(
            WorkflowStep(id = "s1", type = "press_key", label = "返回", key = "back"),
            WorkflowStep(id = "s2", type = "tap", label = "点击设置", target = Selector(text = "设置")),
            WorkflowStep(id = "s3", type = "press_key", label = "主页", key = "home"),
        )
        val wf = workflow(steps = steps)
        val runner = FakeRepairRunner { request, callbacks ->
            repeat(request.maxActions) { idx ->
                callbacks.onStep(rawStep(tapCall(elementId = idx + 1), summary = "修复 ${idx + 1}"), null, false)
            }
            WorkflowRepairOutcome.Failed("ai_repair_max_steps", "达到 6 步上限", request.maxActions)
        }
        val (session, records) = session(runner)
        records += WorkflowRunStepRecords.workflowFailure(steps[1], "2", "element_not_found", "目标缺失")
        val resolution = session.handleFailure(wf, steps[1], "2", "element_not_found", "目标缺失", 1000, false, false)
        val failed = resolution as WorkflowFallbackResolution.Failed
        assertEquals("ai_repair_max_steps", failed.code)
        assertTrue(failed.message.contains("6"))
        // 1 original failed workflow step + 6 ai_repair actions + 1 terminal step.
        assertEquals(1, records.count { it.actor == "workflow" && it.result == "failed" })
        assertEquals(6, records.count { it.actor == "ai_repair" && it.iterationPath?.startsWith("2.repair[") == true && it.iterationPath != "2.repair[stop]" })
        val terminal = records.last()
        assertEquals("2.repair[stop]", terminal.iterationPath)
        assertEquals("failed", terminal.result)
        assertTrue(terminal.error!!.contains("ai_repair_max_steps"))
        assertEquals(6, session.repairActionsUsed)
    }

    @Test
    fun oldWorkflowJsonWithoutAiFallbackMaxStepsLoadsAndDraftsKeepDefaults() {
        val legacyWorkflow = """
            {"id":"wf_old","name":"旧流程","version":2,"source":"manual","enabled":false,"draft":false,
             "policy":{"aiFallback":true,"allowLockedRun":false,"restoreLockState":true,"maxDurationMs":120000},
             "steps":[{"id":"s1","type":"press_key","key":"back"}]}
        """.trimIndent()
        val decoded = AppJson.decodeFromString<WorkflowDefinition>(legacyWorkflow)
        assertTrue(decoded.policy.aiFallback)
        assertEquals(6, decoded.policy.aiFallbackMaxSteps)
        assertEquals(6, WorkflowFallbackPolicy.effectiveMaxSteps(decoded.policy))
    }
}
