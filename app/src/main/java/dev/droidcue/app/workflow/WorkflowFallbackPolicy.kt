package dev.droidcue.app.workflow

import dev.droidcue.app.agent.WORKFLOW_AI_REPAIR_DEFAULT_MAX_STEPS
import dev.droidcue.app.agent.WORKFLOW_AI_REPAIR_MAX_STEPS
import dev.droidcue.app.agent.AgentLoopPolicy
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.safety.RiskTextPolicy
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.WorkflowRepairOriginalRisk
import dev.droidcue.app.safety.WorkflowRepairRiskPolicy

/** Failure classes eligible for bounded AI repair (FR-W16). */
enum class RepairableFailureKind(val wire: String) {
    SELECTOR_NOT_FOUND("selector_not_found"),
    PRECONDITION_TIMEOUT("precondition_timeout"),
    POSTCHECK_FAILED("postcheck_failed"),
    UI_MISMATCH("ui_mismatch"),
}

/** H-02: terminal code/message selected from the earliest absolute deadline source. */
data class WorkflowDeadlineOutcome(val code: String, val message: String)

data class WorkflowConfirmationPlan(val timeoutMs: Long, val deadlineElapsedMs: Long?)

/** H-02: earliest of the local feature-wait deadline and the outer absolute task/block deadline. */
object WorkflowWaitDeadlinePolicy {
    fun effectiveDeadline(
        nowElapsedMs: Long,
        timeoutMs: Long,
        outerDeadlineElapsedMs: Long?,
    ): Long = minOf(
        nowElapsedMs + timeoutMs.coerceAtLeast(0L),
        outerDeadlineElapsedMs ?: Long.MAX_VALUE,
    )

    /** Accepting Found is only valid while neither the local wait nor the outer deadline expired. */
    fun foundAllowed(
        nowElapsedMs: Long,
        localDeadlineElapsedMs: Long,
        outerExpired: Boolean,
    ): Boolean = !outerExpired && nowElapsedMs < localDeadlineElapsedMs
}

sealed interface WorkflowFallbackTrigger {
    data class Allowed(
        val failure: RepairableFailureKind,
        val maxActions: Int,
        val remainingMs: Long,
    ) : WorkflowFallbackTrigger

    data class Rejected(val reason: String) : WorkflowFallbackTrigger

    data class Exhausted(
        val failure: RepairableFailureKind,
        val code: String,
        val message: String,
    ) : WorkflowFallbackTrigger
}

enum class RepairVerificationMode {
    /** Original step has an explicit `expect` feature, or is a `wait_for` step. */
    EXPLICIT_FEATURE,
    /** set_toggle with desired value: verify the switch reached the target state. */
    TOGGLE_STATE,
    /** set_toggle with BOTH the target switch state and an explicit expect feature (H3). */
    TOGGLE_AND_FEATURE,
    /** No explicit postcondition: a model finish must provide visible evidence read back from the screen. */
    EVIDENCE_READBACK,
}

/**
 * Pure failure/trigger/budget policy for FR-W16 bounded AI fallback.
 *
 * Only a failed deterministic step can trigger a repair; successful steps, `on_fail=continue`
 * skips, blocked/cancelled outcomes, `ai_goal`, locked/unlock flows and non-repairable errors
 * never call the model.
 */
object WorkflowFallbackPolicy {
    const val MIN_AI_FALLBACK_STEPS = 1
    const val MAX_AI_FALLBACK_STEPS = WORKFLOW_AI_REPAIR_MAX_STEPS
    const val DEFAULT_AI_FALLBACK_STEPS = WORKFLOW_AI_REPAIR_DEFAULT_MAX_STEPS
    const val DEFAULT_MAX_DURATION_MS = 120_000L

    fun effectiveMaxSteps(policy: WorkflowPolicy): Int =
        policy.aiFallbackMaxSteps.coerceIn(MIN_AI_FALLBACK_STEPS, MAX_AI_FALLBACK_STEPS)

    /** Remaining workflow duration budget; never wider than the single-task total duration cap. */
    fun effectiveMaxDurationMs(policy: WorkflowPolicy): Long {
        val configured = policy.maxDurationMs
        val workflowBudget = if (configured > 0L) configured else DEFAULT_MAX_DURATION_MS
        return workflowBudget.coerceAtMost(AgentLoopPolicy.TASK_MAX_DURATION_MS)
    }

    fun remainingDurationMs(policy: WorkflowPolicy, elapsedMs: Long): Long =
        (effectiveMaxDurationMs(policy) - elapsedMs.coerceAtLeast(0L)).coerceAtLeast(0L)

    fun remainingActions(policy: WorkflowPolicy, repairActionsUsed: Int): Int =
        (effectiveMaxSteps(policy) - repairActionsUsed.coerceAtLeast(0)).coerceAtLeast(0)

    fun classifyFailure(step: WorkflowStep, code: String, message: String): RepairableFailureKind? {
        if (step.isAiGoal() || step.isRepeat) return null
        val normalizedCode = code.trim().lowercase()
        val text = message.trim()
        return when {
            normalizedCode == "element_not_found" -> RepairableFailureKind.SELECTOR_NOT_FOUND
            normalizedCode == "precondition_timeout" -> RepairableFailureKind.PRECONDITION_TIMEOUT
            normalizedCode == "wrong_package" || normalizedCode == "ui_mismatch" -> RepairableFailureKind.UI_MISMATCH
            // M2: explicit readback mismatch is a structured failure code; classification never
            // depends on wording alone (legacy text fallback remains for old records).
            normalizedCode == "postcheck_failed" || normalizedCode == "postcheck_mismatch" ->
                RepairableFailureKind.POSTCHECK_FAILED
            normalizedCode == "action_uncertain" && isUncertainPostcheckMismatch(text) ->
                RepairableFailureKind.POSTCHECK_FAILED
            step.type == "wait_for" && normalizedCode in setOf("action_failed", "wait_timeout", "timeout") &&
                (text.contains("wait_timeout") || text.contains("等待特征超时") ||
                    (text.contains("等待") && text.contains("超时"))) ->
                RepairableFailureKind.PRECONDITION_TIMEOUT
            text.contains("界面与预期不符") -> RepairableFailureKind.UI_MISMATCH
            else -> null
        }
    }

    private fun isUncertainPostcheckMismatch(text: String): Boolean {
        // M2: explicit input/readback content mismatch enters bounded verification, while unknown
        // dispatch / unreadable readback / unknown outcome stay non-repairable (never auto-replayed).
        if (text.contains("无法回读") || text.contains("回读失败") || text.contains("结果未知") ||
            text.contains("派发状态未知") || text.contains("无法确认") ||
            text.contains("回读内容无法获取") || text.contains("未确认")
        ) {
            return false
        }
        return text.contains("后置校验") || text.contains("postcheck") ||
            text.contains("开关状态未变") || text.contains("校验未通过") ||
            text.contains("回读内容不符合预期") || text.contains("粘贴后内容不符合预期") ||
            text.contains("内容不符合预期") || text.contains("回读内容与预期不符") ||
            text.contains("回读内容明确不符") || text.contains("回读内容未清空")
    }

    fun triggerDecision(
        policy: WorkflowPolicy,
        step: WorkflowStep,
        failureCode: String,
        failureMessage: String,
        deviceLocked: Boolean,
        autoUnlockFlow: Boolean,
        repairActionsUsed: Int,
        elapsedMs: Long,
        runnerAvailable: Boolean,
        maxRemainingMs: Long? = null,
    ): WorkflowFallbackTrigger {
        if (!policy.aiFallback) return WorkflowFallbackTrigger.Rejected("ai_fallback_disabled")
        if (step.isAiGoal()) return WorkflowFallbackTrigger.Rejected("ai_goal_excluded")
        if (step.isRepeat) return WorkflowFallbackTrigger.Rejected("repeat_block_not_a_step")
        if (deviceLocked || autoUnlockFlow) return WorkflowFallbackTrigger.Rejected("locked_or_unlock_flow")
        val failure = classifyFailure(step, failureCode, failureMessage)
            ?: return WorkflowFallbackTrigger.Rejected("non_repairable_failure")
        if (!runnerAvailable) {
            return WorkflowFallbackTrigger.Exhausted(
                failure,
                "ai_repair_unavailable",
                "AI 修复组件不可用，未执行修复",
            )
        }
        val maxActions = remainingActions(policy, repairActionsUsed)
        if (maxActions <= 0) {
            return WorkflowFallbackTrigger.Exhausted(
                failure,
                "ai_repair_max_steps",
                "本次运行 AI 修复动作预算已用尽（上限 ${effectiveMaxSteps(policy)} 步）",
            )
        }
        val remaining = remainingDurationMs(policy, elapsedMs)
        val effectiveRemaining = maxRemainingMs?.let { minOf(remaining, it.coerceAtLeast(0L)) } ?: remaining
        if (effectiveRemaining <= 0L) {
            return WorkflowFallbackTrigger.Exhausted(
                failure,
                "ai_repair_timeout",
                "剩余流程时长不足，AI 修复无法开始",
            )
        }
        return WorkflowFallbackTrigger.Allowed(failure, maxActions, effectiveRemaining)
    }

    fun verificationMode(step: WorkflowStep, failureKind: RepairableFailureKind): RepairVerificationMode = when {
        step.type == "set_toggle" && step.value != null && step.target != null && step.expect != null ->
            RepairVerificationMode.TOGGLE_AND_FEATURE
        step.expect != null -> RepairVerificationMode.EXPLICIT_FEATURE
        step.type == "wait_for" && (step.expect ?: step.precondition) != null ->
            RepairVerificationMode.EXPLICIT_FEATURE
        step.type == "set_toggle" && step.value != null && step.target != null ->
            RepairVerificationMode.TOGGLE_STATE
        else -> RepairVerificationMode.EVIDENCE_READBACK
    }

    /**
     * B2: structured known risk of the original failed step computed from label/target/type BEFORE
     * target resolution. Never downgraded by the replacement control's harmless label.
     */
    fun originalStepRisk(
        step: WorkflowStep,
        targetPackage: String,
        policy: WorkflowPolicy,
        settings: AppSettings = AppSettings(),
        safetyGate: SafetyGate = SafetyGate(),
    ): WorkflowRepairOriginalRisk {
        val readOnly = step.type in setOf("launch_app", "wait_for", "scroll", "press_key")
        val typeHint = if (step.type == "set_toggle") "开关" else null
        val riskText = RiskTextPolicy.join(
            step.displayTitle,
            step.label,
            step.target?.text,
            step.target?.contentDescription,
            step.target?.resourceId,
            step.target?.bounds,
            typeHint,
        )
        val assessment = safetyGate.assess(
            actionSummary = step.displayTitle,
            targetText = riskText,
            targetPackage = targetPackage.trim().takeIf { it.isNotEmpty() },
            settings = settings,
            policy = policy,
            readOnly = readOnly,
        )
        // B2/阻断3: bounds-only selects a position, not a semantic object identity.
        val hasExplicitSemantics = !step.label.isBlank() ||
            !step.target?.text.isNullOrBlank() ||
            !step.target?.contentDescription.isNullOrBlank() ||
            !step.target?.resourceId.isNullOrBlank()
        val uncertain = !readOnly && !hasExplicitSemantics
        val baseRisk = WorkflowRepairOriginalRisk(
            riskText = riskText,
            assessment = assessment,
            uncertain = uncertain,
        )
        // B-01: a persisted risk floor (draft replay / re-repair after editing title) must survive
        // even when the edited label/target no longer carries the risk words, and is re-evaluated
        // under the CURRENT workflow policy/settings (never trusting an old mustConfirm=false).
        val floor = WorkflowRepairOriginalRisk.floorOf(step) ?: return baseRisk
        val reevaluated = WorkflowRepairRiskPolicy.reevaluate(floor, policy, settings, safetyGate)
        return WorkflowRepairRiskPolicy.accumulate(
            base = baseRisk,
            liveRiskText = reevaluated.riskText,
            liveAssessment = reevaluated.assessment,
            uncertain = reevaluated.uncertain,
        )
    }

    /** H6/H7: one absolute repair deadline from the same run start + earliest budget. */
    fun repairDeadlineElapsedMs(
        runStartedElapsedMs: Long,
        policy: WorkflowPolicy,
        taskMaxDurationMs: Long? = null,
    ): Long {
        val policyBudget = effectiveMaxDurationMs(policy)
        val taskBudget = taskMaxDurationMs?.let { minOf(it.coerceAtLeast(0L), AgentLoopPolicy.TASK_MAX_DURATION_MS) }
            ?: AgentLoopPolicy.TASK_MAX_DURATION_MS
        return runStartedElapsedMs + minOf(policyBudget, taskBudget).coerceAtLeast(0L)
    }

    /** H-02: earliest absolute deadline across task budget / repeat block / AI repair policy. */
    fun effectiveDeadlineElapsedMs(
        taskDeadlineElapsedMs: Long?,
        blockDeadlineElapsedMs: Long?,
        repairDeadlineElapsedMs: Long?,
    ): Long? = listOfNotNull(taskDeadlineElapsedMs, blockDeadlineElapsedMs, repairDeadlineElapsedMs).minOrNull()

    /**
     * H-02: picks the terminal code/message from the source whose absolute deadline expires first.
     * Ties prefer the outer task budget (`timeout`) over repeat block and AI repair deadlines so an
     * MCP total budget exhaustion is never reported as `ai_repair_timeout`. Returns null while no
     * source has expired yet.
     */
    fun resolveDeadlineOutcome(
        nowElapsedMs: Long,
        taskDeadlineElapsedMs: Long?,
        taskTimeoutMessage: String,
        blockDeadlineElapsedMs: Long?,
        blockTimeoutCode: String,
        blockTimeoutMessage: String,
        repairDeadlineElapsedMs: Long?,
        repairTimeoutMessage: String,
        /** M8-01: the step-local wait deadline with its own failure code/message. */
        localDeadlineElapsedMs: Long? = null,
        localTimeoutCode: String = "local_timeout",
        localTimeoutMessage: String = "等待超时",
    ): WorkflowDeadlineOutcome? {
        data class Source(val deadlineAtMs: Long, val priority: Int, val code: String, val message: String)
        val sources = buildList {
            if (taskDeadlineElapsedMs != null) {
                add(Source(taskDeadlineElapsedMs, 0, "timeout", taskTimeoutMessage))
            }
            if (blockDeadlineElapsedMs != null) {
                add(Source(blockDeadlineElapsedMs, 1, blockTimeoutCode, blockTimeoutMessage))
            }
            if (repairDeadlineElapsedMs != null) {
                add(Source(repairDeadlineElapsedMs, 2, "ai_repair_timeout", repairTimeoutMessage))
            }
            if (localDeadlineElapsedMs != null) {
                // Ties prefer the outer task/block/repair sources; the local wait only wins when
                // its absolute deadline is strictly earlier than every outer source.
                add(Source(localDeadlineElapsedMs, 3, localTimeoutCode, localTimeoutMessage))
            }
        }
        if (sources.isEmpty()) return null
        val earliest = sources.minOf { it.deadlineAtMs }
        if (nowElapsedMs < earliest) return null
        val winner = sources.filter { it.deadlineAtMs == earliest }.minBy { it.priority }
        return WorkflowDeadlineOutcome(winner.code, winner.message)
    }

    /**
     * M-01: confirmation wait for a workflow step is bounded by the SAME effective absolute
     * deadline as execution (task + repeat block + post-AI-repair policy deadline).
     */
    fun confirmationPlan(
        nowElapsedMs: Long,
        requestedTimeoutMs: Long,
        taskDeadlineElapsedMs: Long?,
        blockDeadlineElapsedMs: Long?,
        postRepairDeadlineElapsedMs: Long?,
    ): WorkflowConfirmationPlan {
        val effective = effectiveDeadlineElapsedMs(
            taskDeadlineElapsedMs = taskDeadlineElapsedMs,
            blockDeadlineElapsedMs = blockDeadlineElapsedMs,
            repairDeadlineElapsedMs = postRepairDeadlineElapsedMs,
        )
        val requestedDeadline = nowElapsedMs + requestedTimeoutMs.coerceAtLeast(0L)
        val absolute = listOfNotNull(effective, requestedDeadline).minOrNull()
        val timeout = minOf(
            requestedTimeoutMs.coerceAtLeast(0L),
            ((absolute ?: requestedDeadline) - nowElapsedMs).coerceAtLeast(0L),
        )
        return WorkflowConfirmationPlan(timeout, absolute)
    }

    fun hasExplicitPostcondition(step: WorkflowStep): Boolean =
        step.expect != null ||
            (step.type == "wait_for" && (step.expect ?: step.precondition) != null) ||
            (step.type == "set_toggle" && step.value != null && step.target != null)

    /**
     * H6/M7-01: after a repair succeeds, resuming deterministic steps compares the RAW absolute
     * deadlines (task budget / repeat block / repair policy) so the true earliest source wins —
     * never a boolean pre-clipped/co-erased decision that could pick repeat_timeout when the
     * repair budget actually expired earlier.
     */
    fun postRepairContinuationOutcome(
        nowElapsedMs: Long,
        taskDeadlineElapsedMs: Long? = null,
        taskTimeoutMessage: String = "",
        blockDeadlineElapsedMs: Long? = null,
        blockTimeoutCode: String = "repeat_timeout",
        blockTimeoutMessage: String = "块超时",
        repairDeadlineElapsedMs: Long? = null,
        repairTimeoutMessage: String = "AI 修复后超过剩余流程时长上限，已停止",
    ): WorkflowDeadlineOutcome? = resolveDeadlineOutcome(
        nowElapsedMs = nowElapsedMs,
        taskDeadlineElapsedMs = taskDeadlineElapsedMs,
        taskTimeoutMessage = taskTimeoutMessage,
        blockDeadlineElapsedMs = blockDeadlineElapsedMs,
        blockTimeoutCode = blockTimeoutCode,
        blockTimeoutMessage = blockTimeoutMessage,
        repairDeadlineElapsedMs = repairDeadlineElapsedMs,
        repairTimeoutMessage = repairTimeoutMessage,
    )

    /** H6/高危8: deadline check after a late feature/until hit; null = still in time. */
    fun lateHitDeadlineOutcome(
        nowElapsedMs: Long,
        deadlineElapsedMs: Long?,
        budgetExpired: Boolean,
        budgetCode: String,
        budgetMessage: String,
        deadlineCode: String,
        deadlineMessage: String,
    ): WorkflowDeadlineOutcome? {
        if (budgetExpired) return WorkflowDeadlineOutcome(budgetCode, budgetMessage)
        if (deadlineElapsedMs != null && nowElapsedMs >= deadlineElapsedMs) {
            return WorkflowDeadlineOutcome(deadlineCode, deadlineMessage)
        }
        return null
    }

    fun shouldOfferRepairDraft(steps: List<dev.droidcue.app.data.TaskStepData>): Boolean =
        AiRepairDraftBuilder.hasCompletedVerifiedRepair(steps)
}

private fun WorkflowStep.isAiGoal(): Boolean = type == "ai_goal"

/** Deterministic run-step factories shared by WorkflowRunner and tests. */
object WorkflowRunStepRecords {
    /** M8: every failure exit carries the error code, attempt number and dispatch fact. */
    fun failurePostcheck(code: String, attempt: Int = 0, dispatched: Boolean = false): String = buildString {
        append("失败 (").append(code)
        if (attempt > 0) append(" · 第 ").append(attempt).append(" 次")
        if (dispatched) append(" · 已派发")
        append(")")
    }

    /** M8: dedup compares the exact attempt/error code/message, never only actor+path+failed. */
    fun isDuplicateFailure(
        last: TaskStepData?,
        path: String,
        code: String,
        message: String,
        attempt: Int = 0,
        dispatched: Boolean = false,
    ): Boolean = last != null &&
        last.actor == "workflow" &&
        last.iterationPath == path &&
        last.result == "failed" &&
        last.error == message &&
        last.postcheck == failurePostcheck(code, attempt, dispatched)

    fun workflowFailure(
        step: WorkflowStep,
        path: String,
        code: String,
        message: String,
        attempt: Int = 0,
        dispatched: Boolean = false,
    ): TaskStepData = TaskStepData(
        seq = 0,
        actor = "workflow",
        iterationPath = path,
        actionSummary = step.displayTitle,
        targetSummary = step.target?.display ?: step.packageName.orEmpty(),
        precheck = "",
        postcheck = failurePostcheck(code, attempt, dispatched),
        result = "failed",
        error = message,
        elapsedMs = 0,
    )
}

/** Combined terminal wording that always includes both the original failure and AI repair end reason. */
object WorkflowFallbackMessages {
    fun failed(
        path: String,
        stepTitle: String,
        originalCode: String,
        originalMessage: String,
        repairCode: String,
        repairMessage: String,
    ): String = "步骤 $path「$stepTitle」失败（$originalCode）：$originalMessage；" +
        "AI 修复终止（$repairCode）：$repairMessage"

    fun blocked(
        path: String,
        stepTitle: String,
        originalCode: String,
        originalMessage: String,
        repairCode: String,
        repairMessage: String,
    ): String = "步骤 $path「$stepTitle」失败（$originalCode）：$originalMessage；" +
        "AI 修复被安全拦截（$repairCode）：$repairMessage"

    fun cancelled(
        path: String,
        stepTitle: String,
        originalCode: String,
        originalMessage: String,
        cancelSource: String,
        repairCode: String,
        repairMessage: String,
    ): String = "CANCELLED（来源：$cancelSource）步骤 $path「$stepTitle」失败（$originalCode）：$originalMessage；" +
        "本次停止原因（$repairCode）：$repairMessage"
}
