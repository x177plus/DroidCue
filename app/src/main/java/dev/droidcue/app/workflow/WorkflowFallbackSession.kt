package dev.droidcue.app.workflow

import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.WorkflowAiRepairRunner
import dev.droidcue.app.agent.WorkflowRepairCallbacks
import dev.droidcue.app.agent.WorkflowRepairOutcome
import dev.droidcue.app.agent.WorkflowRepairRequest
import dev.droidcue.app.agent.WorkflowRepairVerification
import dev.droidcue.app.agent.WorkflowRepairVerifyContext
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.safety.WorkflowRepairOriginalRisk
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationRequest
import kotlinx.coroutines.CancellationException

/** Per-run shared repair action budget (max 6 actions across the whole run). */
class WorkflowFallbackState {
    var actionsUsed: Int = 0
        private set

    /**
     * H-07: an accepted side effect remains unverified across cancel/exception boundaries. It is
     * scoped to the owning step path: a verified step clears it, and a later step never inherits
     * a previous step's pending fact.
     */
    var pendingSideEffect: Boolean = false
        private set
    private var pendingStepPath: String? = null

    fun reset() {
        actionsUsed = 0
        pendingSideEffect = false
        pendingStepPath = null
    }

    internal fun beginStep(path: String) {
        if (pendingStepPath != path) {
            pendingStepPath = path
            pendingSideEffect = false
        }
    }

    internal fun markPendingSideEffect(path: String) {
        pendingStepPath = path
        pendingSideEffect = true
    }

    internal fun clearPendingSideEffect(path: String) {
        if (pendingStepPath == path) pendingSideEffect = false
    }

    internal fun recordActions(count: Int) {
        if (count > 0) actionsUsed += count
    }
}

sealed interface WorkflowFallbackResolution {
    data object NotTriggered : WorkflowFallbackResolution
    data class Repaired(val summary: String) : WorkflowFallbackResolution
    data class Failed(
        val code: String,
        val message: String,
        /** H-07: a real side effect remains unverified; task/MCP must pause for human confirmation. */
        val pendingSideEffect: Boolean = false,
    ) : WorkflowFallbackResolution
    data class Blocked(
        val code: String,
        val message: String,
        val pendingSideEffect: Boolean = false,
        /** M5-07: actual hit package carried through the fallback block. */
        val packageName: String = "",
    ) : WorkflowFallbackResolution
    /** [detail] preserves CANCELLED + original cancel source + original failure path/reason + stop reason (L1). */
    data class Cancelled(
        val reason: String,
        val detail: String = "",
        val pendingSideEffect: Boolean = false,
    ) : WorkflowFallbackResolution
}

/**
 * Pure orchestration of one bounded repair episode for a failed deterministic step. Handles
 * policy/budget gating, actor=ai_repair step recording (including persisted actionJson metadata),
 * terminal/verify steps and mapping the runner outcome to the WorkflowRunner control flow.
 */
class WorkflowFallbackSession(
    private val runner: WorkflowAiRepairRunner?,
    private val state: WorkflowFallbackState = WorkflowFallbackState(),
    private val recordStep: (TaskStepData) -> Unit,
    private val updateProgress: (String) -> Unit,
    private val audit: (actionType: String, risk: String, decision: String, targetApp: String, summary: String) -> Unit,
    private val isCancelled: () -> Boolean,
    private val awaitConfirmation: suspend (ConfirmationRequest) -> ConfirmationChoice,
    private val verify: suspend (
        step: WorkflowStep,
        failure: RepairableFailureKind,
        snapshot: UiSnapshot,
        evidence: String?,
        explicitOnly: Boolean,
        context: WorkflowRepairVerifyContext,
    ) -> WorkflowRepairVerification,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Actual cancel source recorded separately from the generic cancelled_by_user stop code. */
    private val cancelSource: () -> String? = { null },
) {
    val repairActionsUsed: Int get() = state.actionsUsed

    fun reset() = state.reset()

    suspend fun handleFailure(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        path: String,
        failureCode: String,
        failureMessage: String,
        elapsedMs: Long,
        deviceLocked: Boolean,
        autoUnlockFlow: Boolean,
        remainingBudgetMs: Long? = null,
        budgetTimeoutMessage: String? = null,
        /** One absolute repair deadline in the session clock domain (H6/H7/H8). */
        deadlineElapsedMs: Long? = null,
        /** Failure code/message when the deadline expires (repeat_timeout for repeat blocks, H8). */
        deadlineCode: String = "ai_repair_timeout",
        deadlineMessage: String? = null,
        /**
         * H-02: resolves the terminal code/message from the earliest absolute deadline source at
         * the moment of expiry (task `timeout` wins ties over `ai_repair_timeout`). Null keeps the
         * legacy single-deadline [deadlineCode] contract used by direct session callers.
         */
        deadlineResolver: ((nowElapsedMs: Long) -> WorkflowDeadlineOutcome?)? = null,
        /** Structured failure facts from WorkflowRunner (B4/H10/H11). */
        failureDispatched: Boolean = false,
        failureStage: String = "pre_dispatch",
        targetPackage: String = "",
        /** B2/阻断3: risk accumulated by the deterministic phase (intent + live scene). */
        originalRisk: WorkflowRepairOriginalRisk? = null,
        /** B-02: actual failure-scene execution constraints. */
        failureScenePackage: String = "",
        failureWindowIdentity: String = "",
        failureInputTarget: ElementTargetSpec? = null,
        observedFailurePackage: String = "",
        observedFailureWindowIdentity: String = "",
    ): WorkflowFallbackResolution {
        state.beginStep(path)
        if (failureDispatched) state.markPendingSideEffect(path)
        fun deadlineOutcomeNow(): WorkflowDeadlineOutcome? {
            val now = clock()
            if (deadlineResolver != null) return deadlineResolver.invoke(now)
            val deadline = deadlineElapsedMs ?: return null
            return if (now >= deadline) {
                WorkflowDeadlineOutcome(deadlineCode, deadlineMessage ?: "AI 修复超过剩余时长上限，已停止")
            } else {
                null
            }
        }
        val remainingByDeadline = deadlineElapsedMs?.let { (it - clock()).coerceAtLeast(0L) }
        val effectiveTriggerRemaining = minOf(
            WorkflowFallbackPolicy.remainingDurationMs(workflow.policy, elapsedMs),
            remainingByDeadline ?: Long.MAX_VALUE,
            remainingBudgetMs?.coerceAtLeast(0L) ?: Long.MAX_VALUE,
        )
        // B2/阻断3: prefer the structured risk accumulated by the deterministic runner (intent +
        // every live scene observation); only direct session callers fall back to template text.
        val effectiveOriginalRisk = originalRisk?.takeIf { it.riskText.isNotBlank() || it.hasRisk }
            ?: WorkflowFallbackPolicy.originalStepRisk(
                step = step,
                targetPackage = targetPackage.ifBlank { step.packageName.orEmpty() },
                policy = workflow.policy,
            )
        var riskSoFar = effectiveOriginalRisk
        var explicitApprovedNow = false
        var repairActionDispatchedSeen = false
        // H-07: pending facts are scoped to THIS step only; an earlier verified step's shared
        // flag must never leak into a later non-dispatched failure.
        fun pendingNow(): Boolean = failureDispatched || repairActionDispatchedSeen
        fun withPendingHint(message: String, pending: Boolean): String =
            if (pending && !message.contains("人工核实")) "$message；已派发的动作可能已生效，请人工核实" else message
        val trigger = WorkflowFallbackPolicy.triggerDecision(
            policy = workflow.policy,
            step = step,
            failureCode = failureCode,
            failureMessage = failureMessage,
            deviceLocked = deviceLocked,
            autoUnlockFlow = autoUnlockFlow,
            repairActionsUsed = state.actionsUsed,
            elapsedMs = elapsedMs,
            runnerAvailable = runner != null,
            maxRemainingMs = effectiveTriggerRemaining.takeIf { it != Long.MAX_VALUE },
        )
        val failure = when (trigger) {
            is WorkflowFallbackTrigger.Rejected -> return WorkflowFallbackResolution.NotTriggered
            is WorkflowFallbackTrigger.Exhausted -> {
                val deadlineOutcome = if (trigger.code == "ai_repair_timeout") deadlineOutcomeNow() else null
                val code = deadlineOutcome?.code ?: trigger.code
                val message = deadlineOutcome?.message ?: trigger.message
                 val pending = pendingNow()
                val pendingMessage = withPendingHint(message, pending)
                recordTerminalStep(
                    step = step,
                    path = path,
                    failure = trigger.failure,
                    failureMessage = failureMessage,
                    code = code,
                    message = pendingMessage,
                    elapsedMs = 0,
                    originalDispatched = failureDispatched,
                    failureStage = failureStage,
                    originalRisk = riskSoFar,
                    pendingSideEffect = pending.takeIf { it },
                )
                return WorkflowFallbackResolution.Failed(code, pendingMessage, pending)
            }
            is WorkflowFallbackTrigger.Allowed -> trigger.failure
        }
        val repairRunner = runner
        if (repairRunner == null) {
            val pending = pendingNow()
            val message = withPendingHint("AI 修复组件不可用", pending)
            recordTerminalStep(
                step, path, failure, failureMessage, "ai_repair_unavailable", message, 0,
                originalDispatched = failureDispatched, failureStage = failureStage,
                originalRisk = riskSoFar,
                pendingSideEffect = pending.takeIf { it },
            )
            return WorkflowFallbackResolution.Failed("ai_repair_unavailable", message, pending)
        }
        val allowed = trigger as WorkflowFallbackTrigger.Allowed
        val maxActions = allowed.maxActions
        val effectiveBudgetMs = if (deadlineElapsedMs != null) {
            (deadlineElapsedMs - clock()).coerceAtLeast(0L)
        } else if (remainingBudgetMs != null) {
            minOf(allowed.remainingMs, remainingBudgetMs.coerceAtLeast(0L))
        } else {
            allowed.remainingMs
        }
        if (effectiveBudgetMs <= 0L) {
            val outcome = deadlineOutcomeNow()
            val code = outcome?.code ?: deadlineCode
            val baseMessage = outcome?.message ?: deadlineMessage ?: budgetTimeoutMessage ?: "剩余流程时长不足，AI 修复无法开始"
            val pending = pendingNow()
            val message = withPendingHint(baseMessage, pending)
            recordTerminalStep(
                step, path, failure, failureMessage, code, message, 0,
                originalDispatched = failureDispatched, failureStage = failureStage,
                originalRisk = riskSoFar,
                pendingSideEffect = pending.takeIf { it },
            )
            return WorkflowFallbackResolution.Failed(code, message, pending)
        }
        var observed = 0
        val started = clock()
        val targetSummary = step.target?.display ?: step.packageName.orEmpty()
        val callbacks = WorkflowRepairCallbacks(
            isCancelled = isCancelled,
            awaitConfirmation = awaitConfirmation,
            onStep = { raw, recordedStep, actionDispatched ->
                observed++
                if (actionDispatched) {
                    repairActionDispatchedSeen = true
                    state.markPendingSideEffect(path)
                }
                if (observed <= maxActions) {
                    val keyTool = toolOf(raw.actionJson, recordedStep)
                    val actionJson = AiRepairRecordCodec.encodeAction(
                        rawActionJson = raw.actionJson,
                        recordedStep = recordedStep,
                        failedStepPath = path,
                        triggerCode = failure.wire,
                        triggerMessage = failureMessage,
                        stepIndex = observed,
                        toolFallback = keyTool,
                        dispatched = failureDispatched,
                        failureStage = failureStage,
                        repairActionDispatched = actionDispatched,
                        cancelSource = cancelSource(),
                        originalRisk = riskSoFar,
                        explicitlyApproved = explicitApprovedNow,
                    )
                    val aiStep = raw.copy(
                        seq = 0,
                        actor = "ai_repair",
                        iterationPath = "$path.repair[$observed]",
                        actionJson = actionJson,
                        targetSummary = raw.targetSummary.ifBlank { targetSummary },
                        precheck = listOf(
                            "步骤 $path 触发失败：${failure.wire} · ${failureMessage.replace('\n', ' ').take(140)}",
                            raw.precheck,
                        ).filter { it.isNotBlank() }.joinToString(" · "),
                    )
                    state.recordActions(1)
                    recordStep(aiStep)
                    updateProgress("AI 修复 $path 第 $observed/$maxActions 步：${raw.actionSummary.take(40)}")
                } else {
                    // Defensive: a buggy/fake runner exceeding the shared budget is recorded and rejected.
                    val aiStep = raw.copy(
                        seq = 0,
                        actor = "ai_repair",
                        iterationPath = "$path.repair[$observed]",
                        actionJson = AiRepairRecordCodec.encodeAction(
                            raw.actionJson, recordedStep, path, failure.wire, failureMessage, observed,
                            dispatched = failureDispatched, failureStage = failureStage,
                            repairActionDispatched = actionDispatched,
                            cancelSource = cancelSource(),
                            originalRisk = riskSoFar,
                            explicitlyApproved = explicitApprovedNow,
                        ),
                        targetSummary = raw.targetSummary.ifBlank { targetSummary },
                        precheck = "步骤 $path 触发失败：${failure.wire} · 超过最多 $maxActions 步",
                        postcheck = "超预算",
                        result = "failed",
                        error = "AI 修复超过最多 $maxActions 步，未执行",
                    )
                    recordStep(aiStep)
                }
            },
            onProgress = { updateProgress("AI 修复 $path：$it") },
            onAudit = { actionType, risk, decision, targetApp, summary ->
                audit(actionType, risk, decision, targetApp, "[AI 修复] $summary")
            },
            onRiskAccumulated = { risk -> riskSoFar = risk },
            onExplicitApproval = { approved -> explicitApprovedNow = approved },
            verify = { snapshot, evidence, explicitOnly, context ->
                verify(step, failure, snapshot, evidence, explicitOnly, context)
            },
        )
        val request = WorkflowRepairRequest(
            workflowName = workflow.name,
            workflowGoal = workflow.name.ifBlank { "自动化流程" },
            stepPath = path,
            step = step,
            failureKind = failure.wire,
            failureCode = failureCode,
            failureMessage = failureMessage,
            maxActions = maxActions,
            maxDurationMs = effectiveBudgetMs,
            policy = workflow.policy,
            deadlineElapsedMs = deadlineElapsedMs ?: 0L,
            failureDispatched = failureDispatched,
            failureStage = failureStage,
            originalRisk = effectiveOriginalRisk,
            scenePackage = failureScenePackage.ifBlank { targetPackage },
            sceneWindowIdentity = failureWindowIdentity,
            sceneInputTarget = failureInputTarget,
            observedFailurePackage = observedFailurePackage,
            observedFailureWindowIdentity = observedFailureWindowIdentity,
        )
        val outcome = try {
            repairRunner.repair(request, callbacks)
        } catch (e: CancellationException) {
            val pending = pendingNow()
            val message = withPendingHint("运行已终止，AI 修复停止", pending)
            if (pending) state.markPendingSideEffect(path) else state.clearPendingSideEffect(path)
            recordTerminalStep(
                step, path, failure, failureMessage, "cancelled_by_user", message, clock() - started,
                originalDispatched = failureDispatched, failureStage = failureStage,
                cancelSource = cancelSource() ?: "cancelled_by_user",
                originalRisk = riskSoFar,
                pendingSideEffect = pending.takeIf { it },
                explicitlyApproved = explicitApprovedNow,
            )
            throw e
        } catch (e: Throwable) {
            val pending = pendingNow()
            val baseMessage = e.message ?: "AI 修复执行异常"
            val message = withPendingHint(baseMessage, pending)
            if (pending) state.markPendingSideEffect(path) else state.clearPendingSideEffect(path)
            recordTerminalStep(
                step, path, failure, failureMessage, "ai_repair_error", message, clock() - started,
                originalDispatched = failureDispatched, failureStage = failureStage,
                originalRisk = riskSoFar,
                pendingSideEffect = pending.takeIf { it },
                explicitlyApproved = explicitApprovedNow,
            )
            return WorkflowFallbackResolution.Failed("ai_repair_error", message, pending)
        }
        if (outcome.actionsUsed > observed) {
            state.recordActions(outcome.actionsUsed - observed)
        }
        val verifiedOutcome = outcome is WorkflowRepairOutcome.Repaired
        val outcomePending = when (outcome) {
            is WorkflowRepairOutcome.Repaired -> false
            is WorkflowRepairOutcome.Failed -> outcome.pendingSideEffect
            is WorkflowRepairOutcome.Blocked -> outcome.pendingSideEffect
            is WorkflowRepairOutcome.Cancelled -> outcome.pendingSideEffect
        }
        if (verifiedOutcome) {
            state.clearPendingSideEffect(path)
        } else if (pendingNow() || outcomePending) {
            state.markPendingSideEffect(path)
        } else {
            state.clearPendingSideEffect(path)
        }
        val overBudget = observed > maxActions || outcome.actionsUsed > maxActions
        val elapsed = clock() - started
        if (overBudget) {
            val pending = if (verifiedOutcome) false else pendingNow() || outcomePending
            val message = withPendingHint("AI 修复动作超过最多 $maxActions 步上限，已停止", pending)
            recordTerminalStep(
                step, path, failure, failureMessage, "ai_repair_max_steps", message, elapsed,
                originalDispatched = failureDispatched, failureStage = failureStage,
                originalRisk = riskSoFar,
                pendingSideEffect = pending.takeIf { it },
                explicitlyApproved = explicitApprovedNow,
            )
            return WorkflowFallbackResolution.Failed("ai_repair_max_steps", message, pending)
        }
        val deadlineAtEnd = deadlineOutcomeNow()
        val repairSelfTimedOut = outcome is WorkflowRepairOutcome.Failed && outcome.code == "ai_repair_timeout"
        val expiredAtEnd = when {
            deadlineResolver != null -> deadlineAtEnd != null
            deadlineElapsedMs != null && clock() >= deadlineElapsedMs -> true
            else -> false
        }
        // H-07: deadline rewriting applies to Failed/Repaired outcomes only; a security Blocked
        // (e.g. secure_blocked observed after dispatch) keeps its original code and carries the
        // pending side-effect fact instead of being overwritten by a timeout code.
        if ((outcome is WorkflowRepairOutcome.Failed || outcome is WorkflowRepairOutcome.Repaired) &&
            ((expiredAtEnd && deadlineAtEnd != null) || (repairSelfTimedOut && deadlineAtEnd != null))
        ) {
            val code = deadlineAtEnd?.code ?: deadlineCode
            val pending = if (verifiedOutcome) false else pendingNow() || outcomePending
            val baseMessage = deadlineAtEnd?.message ?: deadlineMessage ?: "AI 修复超过剩余时长上限，已停止"
            val message = withPendingHint(baseMessage, pending)
            recordTerminalStep(
                step, path, failure, failureMessage, code, message, elapsed,
                originalDispatched = failureDispatched, failureStage = failureStage,
                originalRisk = riskSoFar,
                pendingSideEffect = pending.takeIf { it },
                explicitlyApproved = explicitApprovedNow,
            )
            return WorkflowFallbackResolution.Failed(code, message, pending)
        }
        return when (outcome) {
            is WorkflowRepairOutcome.Repaired -> {
                state.clearPendingSideEffect(path)
                recordStep(
                    TaskStepData(
                        seq = 0,
                        actor = "ai_repair",
                        iterationPath = "$path.repair[verify]",
                        actionJson = AiRepairRecordCodec.encodeVerification(
                            failedStepPath = path,
                            triggerCode = failure.wire,
                            triggerMessage = failureMessage,
                            verification = outcome.verification,
                            dispatched = failureDispatched,
                            failureStage = failureStage,
                            originalDispatched = failureDispatched,
                            originalRisk = riskSoFar,
                        ),
                        actionSummary = "AI 修复完成校验",
                        targetSummary = targetSummary,
                        precheck = "步骤 $path 触发失败：${failure.wire} · ${failureMessage.replace('\n', ' ').take(140)}",
                        postcheck = outcome.verification,
                        result = "success",
                        error = null,
                        elapsedMs = elapsed,
                    ),
                )
                // M7-01: the record/callback above may cross the earliest absolute deadline; the
                // returned terminal fact must come from the one raw deadline resolver, not from a
                // stale pre-record sample.
                deadlineOutcomeNow()?.let { late ->
                    return WorkflowFallbackResolution.Failed(
                        late.code,
                        withPendingHint(late.message, pendingNow()),
                        pendingNow(),
                    )
                }
                WorkflowFallbackResolution.Repaired(outcome.summary)
            }
            is WorkflowRepairOutcome.Failed -> {
                val pending = pendingNow() || outcome.pendingSideEffect
                val message = withPendingHint(outcome.message, pending)
                recordTerminalStep(
                    step, path, failure, failureMessage, outcome.code, message, elapsed,
                    originalDispatched = failureDispatched, failureStage = failureStage,
                    originalRisk = riskSoFar,
                    pendingSideEffect = pending.takeIf { it },
                    explicitlyApproved = explicitApprovedNow,
                )
                deadlineOutcomeNow()?.let { late ->
                    return WorkflowFallbackResolution.Failed(
                        late.code,
                        withPendingHint(late.message, pending),
                        pending,
                    )
                }
                WorkflowFallbackResolution.Failed(outcome.code, message, pending)
            }
            is WorkflowRepairOutcome.Blocked -> {
                val pending = pendingNow() || outcome.pendingSideEffect
                val message = withPendingHint(outcome.message, pending)
                recordTerminalStep(
                    step, path, failure, failureMessage, outcome.code, message, elapsed,
                    originalDispatched = failureDispatched, failureStage = failureStage,
                    originalRisk = riskSoFar,
                    pendingSideEffect = pending.takeIf { it },
                    explicitlyApproved = explicitApprovedNow,
                )
                WorkflowFallbackResolution.Blocked(
                    outcome.code,
                    message,
                    pending,
                    outcome.packageName.ifBlank { step.packageName.orEmpty() },
                )
            }
            is WorkflowRepairOutcome.Cancelled -> {
                val pending = pendingNow() || outcome.pendingSideEffect
                val stopMessage = withPendingHint(cancelMessage(outcome.reason), pending)
                val detail = WorkflowFallbackMessages.cancelled(
                    path = path,
                    stepTitle = step.displayTitle,
                    originalCode = failureCode,
                    originalMessage = failureMessage,
                    cancelSource = outcome.reason,
                    repairCode = outcome.reason,
                    repairMessage = stopMessage,
                )
                recordTerminalStep(
                    step, path, failure, failureMessage, outcome.reason, stopMessage, elapsed,
                    originalDispatched = failureDispatched, failureStage = failureStage,
                    cancelSource = cancelSource() ?: outcome.reason,
                    originalRisk = riskSoFar,
                    pendingSideEffect = pending.takeIf { it },
                    explicitlyApproved = explicitApprovedNow,
                )
                WorkflowFallbackResolution.Cancelled(outcome.reason, detail, pending)
            }
        }
    }

    private fun recordTerminalStep(
        step: WorkflowStep,
        path: String,
        failure: RepairableFailureKind,
        failureMessage: String,
        code: String,
        message: String,
        elapsedMs: Long,
        originalDispatched: Boolean = false,
        failureStage: String = "pre_dispatch",
        cancelSource: String? = null,
        originalRisk: WorkflowRepairOriginalRisk? = null,
        pendingSideEffect: Boolean? = null,
        explicitlyApproved: Boolean? = null,
    ) {
        val denied = code == "confirmation_rejected" || code == "confirmation_timeout" || code == "take_over"
        recordStep(
            TaskStepData(
                seq = 0,
                actor = "ai_repair",
                iterationPath = "$path.repair[stop]",
                actionJson = AiRepairRecordCodec.encodeTerminal(
                    failedStepPath = path,
                    triggerCode = failure.wire,
                    triggerMessage = failureMessage,
                    code = code,
                    message = message,
                    dispatched = originalDispatched,
                    failureStage = failureStage,
                    originalDispatched = originalDispatched,
                    cancelSource = cancelSource,
                    originalRisk = originalRisk,
                    pendingSideEffect = pendingSideEffect,
                    explicitlyApproved = explicitlyApproved,
                ),
                actionSummary = "AI 修复终止",
                targetSummary = step.target?.display ?: step.packageName.orEmpty(),
                precheck = "步骤 $path「${step.displayTitle}」触发失败：${failure.wire} · ${failureMessage.replace('\n', ' ').take(140)}",
                postcheck = "终止 ($code)",
                result = if (denied) "denied" else "failed",
                error = "AI 修复终止（$code）：${message.replace('\n', ' ').take(200)}",
                elapsedMs = elapsedMs.coerceAtLeast(0),
            ),
        )
    }

    private fun cancelMessage(reason: String): String = when (reason) {
        "confirmation_rejected" -> "用户拒绝确认，AI 修复终止"
        "confirmation_timeout" -> "确认超时，AI 修复终止"
        "take_over" -> "用户接管操作，AI 修复终止"
        "cancelled_by_user" -> "用户取消了本次运行"
        else -> "AI 修复已取消（$reason）"
    }

    private fun toolOf(actionJson: String, recordedStep: WorkflowStep?): String? {
        val tool = runCatching {
            val obj = dev.droidcue.app.data.AppJson.parseToJsonElement(actionJson)
                as? kotlinx.serialization.json.JsonObject
            (obj?.get("tool") as? kotlinx.serialization.json.JsonPrimitive)?.content
        }.getOrNull()
        return tool ?: recordedStep?.type
    }
}
