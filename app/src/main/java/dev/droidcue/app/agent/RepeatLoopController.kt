package dev.droidcue.app.agent

import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ToolArgumentValidator
import dev.droidcue.app.safety.ProtectedApps
import dev.droidcue.app.safety.ScreenAccessPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Fresh observation outcome handed to the repeat controller (capture is host-owned). */
internal sealed class RepeatCaptureOutcome {
    data class Ok(val snapshot: UiSnapshot) : RepeatCaptureOutcome()
    data class Blocked(val packageName: String, val code: String, val message: String) : RepeatCaptureOutcome()
    data class Error(val message: String) : RepeatCaptureOutcome()
}

/** Result of one synthetic repeat iteration executed through the normal tool pipeline. */
internal sealed class RepeatIterationOutcome {
    data class Terminal(
        val outcome: AgentOutcome,
        val dispatched: Boolean = false,
        val step: TaskStepData? = null,
    ) : RepeatIterationOutcome()

    data class Step(
        val step: TaskStepData,
        val screenChanged: Boolean? = null,
        val recordedStep: WorkflowStep? = null,
        val nextSnapshot: UiSnapshot? = null,
        val approvalSignature: String? = null,
        /** True when the action was dispatched but no fresh post-action observation exists (H3). */
        val readbackMissing: Boolean = false,
        /** Authoritative dispatch fact from the execution boundary (M2). */
        val dispatched: Boolean = true,
        /** H8: set_toggle found the switch already in the requested state (no click). */
        val noOp: Boolean = false,
    ) : RepeatIterationOutcome()
}

internal interface RepeatLoopHost {
    suspend fun capture(): RepeatCaptureOutcome

    suspend fun execute(
        call: ModelToolCall,
        snapshot: UiSnapshot,
        iterationPath: String,
        stepSeq: Int,
        round: Int,
    ): RepeatIterationOutcome
}

/**
 * Testable host-side counted repeat loop (FR-D11). Android capture/SafetyGate/dispatch/readback
 * live behind [RepeatLoopHost]; this controller owns the real control flow:
 * validation/stale binding, window+page anchor, contextual target selection (H2), budget trim,
 * readback-missing stop + cache clear (H3), dispatched-terminal accounting (M2), LoopGuard
 * success/failure/toggle handling (M4) and budget-trimmed progress (M3).
 */
internal object RepeatLoopController {
    suspend fun run(
        rawCall: ModelToolCall,
        baseSnapshot: UiSnapshot,
        selfPackage: String,
        budget: AgentTaskBudget,
        loopState: AgentLoopState,
        loopGuard: LoopGuard,
        approvals: ApprovalLedger,
        callbacks: AgentCallbacks,
        host: RepeatLoopHost,
        onLatestSnapshot: (UiSnapshot?) -> Unit,
        clock: () -> Long = { System.nanoTime() / 1_000_000L },
    ): AgentBatchCallResult {
        val spec = AgentTools.specs.firstOrNull { it.name == RepeatPolicy.TOOL_NAME }
            ?: run {
                loopGuard.reset()
                return AgentBatchCallResult.Step(
                    success = false,
                    actionSummary = "repeat 不可用",
                    errorText = "repeat 工具未定义",
                    actionsConsumed = 0,
                )
            }
        val normalized = ToolArgumentValidator.validateAndNormalizeSpec(
            spec,
            rawCall.arguments,
            allowMissingSnapshotId = false,
        )
        val args = when (normalized) {
            is ToolArgumentValidator.Result.Valid -> normalized.args
            is ToolArgumentValidator.Result.Invalid -> {
                val error = "工具参数无效：${normalized.error}"
                callbacks.onStep(
                    repeatStep(
                        call = rawCall,
                        snap = baseSnapshot,
                        seq = loopState.actionCount + 1,
                        iterationPath = null,
                        actionSummary = "repeat 参数无效",
                        postcheck = "未执行",
                        result = "failed",
                        error = error,
                        elapsedMs = 0,
                    )
                )
                loopGuard.reset()
                return AgentBatchCallResult.Step(false, "repeat 参数无效", error, actionsConsumed = 0)
            }
        }
        val call = rawCall.copy(arguments = args)
        val params = RepeatPolicy.parse(args)
        if (params == null) {
            val error = "工具参数无效：repeat 语义校验失败"
            callbacks.onStep(
                repeatStep(
                    call = call,
                    snap = baseSnapshot,
                    seq = loopState.actionCount + 1,
                    iterationPath = null,
                    actionSummary = "repeat 参数无效",
                    postcheck = "未执行",
                    result = "failed",
                    error = error,
                    elapsedMs = 0,
                )
            )
            loopGuard.reset()
            return AgentBatchCallResult.Step(false, "repeat 参数无效", error, actionsConsumed = 0)
        }
        val givenSnapshot = args.str("snapshotId").orEmpty()
        if (givenSnapshot != baseSnapshot.id) {
            val error = "snapshot_stale：快照已过期：请使用最新 snapshotId（当前 ${baseSnapshot.id}）"
            callbacks.onStep(
                repeatStep(
                    call = call,
                    snap = baseSnapshot,
                    seq = loopState.actionCount + 1,
                    iterationPath = null,
                    actionSummary = "repeat 快照已过期",
                    postcheck = "未执行",
                    result = "failed",
                    error = error,
                    elapsedMs = 0,
                )
            )
            loopGuard.reset()
            return AgentBatchCallResult.Step(false, "repeat 快照已过期", error, actionsConsumed = 0)
        }

        val baseCandidates = baseSnapshot.elements.map { RepeatPolicy.candidateOf(it) }
        // H1: scroll uses the page-chrome context key too; ambiguous scroll container roles stop
        // before any scroll instead of guessing which container is list content.
        val basePageContext = RepeatPolicy.pageContext(baseCandidates, params)
        if (basePageContext.ambiguous) {
            loopGuard.reset()
            val summary = RepeatPolicy.summaryScrollContextAmbiguous(params, 0)
            val error = "${RepeatPolicy.STOP_SCROLL_CONTEXT_AMBIGUOUS}（${RepeatPolicy.prefix(params)} " +
                "已完成 0/${params.count} 次，未执行任何动作，请重新观察）"
            callbacks.onAudit(
                RepeatPolicy.TOOL_NAME,
                "none",
                "repeat_page_context_ambiguous",
                baseSnapshot.packageName,
                summary,
            )
            callbacks.onStep(
                repeatStep(
                    call = call,
                    snap = baseSnapshot,
                    seq = loopState.actionCount + 1,
                    iterationPath = null,
                    actionSummary = summary,
                    postcheck = "未执行",
                    result = "failed",
                    error = error,
                    elapsedMs = 0,
                )
            )
            return AgentBatchCallResult.Step(false, summary, error, actionsConsumed = 0)
        }
        var anchor = RepeatPolicy.initialAnchor(
            baseSnapshot.packageName,
            baseSnapshot.windowIdentity,
            basePageContext.key,
        )
        val tracker = RepeatPolicy.TargetTracker(params)
        var consumed = 0
        var completed = 0
        val total = params.count
        var round = 1
        var lastToggle = false
        var anyDispatched = false
        var anyUnverified = false

        while (round <= total) {
            if (callbacks.isCancelled()) {
                loopGuard.reset()
                recordConsumedOnTerminal(budget, consumed)
                return AgentBatchCallResult.Terminal(AgentOutcome.Cancelled("cancelled_by_user"))
            }
            if (budget.expired()) {
                loopGuard.reset()
                recordConsumedOnTerminal(budget, consumed)
                return AgentBatchCallResult.Terminal(budget.timeoutOutcome())
            }
            val remainingBudget = RepeatPolicy.remainingActions(budget.maxActions, budget.actionCount + consumed)
            if (remainingBudget <= 0) {
                loopGuard.reset()
                val summary = RepeatPolicy.summaryBudgetStop(params, completed, budget.maxActions)
                callbacks.onAudit(RepeatPolicy.TOOL_NAME, "none", "repeat_budget_stop", anchor.packageName, summary)
                if (consumed == 0) {
                    callbacks.onStep(
                        repeatStep(
                            call = call,
                            snap = baseSnapshot,
                            seq = loopState.actionCount + 1,
                            iterationPath = "${loopState.decisionIndex}.repeat[$round]",
                            actionSummary = summary,
                            postcheck = "未执行",
                            result = "success",
                            error = null,
                            elapsedMs = 0,
                        )
                    )
                }
                return AgentBatchCallResult.Step(
                    success = true,
                    actionSummary = summary,
                    actionsConsumed = consumed,
                    budgetTrimmed = consumed > 0,
                    toggleAction = lastToggle,
                )
            }

            val roundStarted = clock()
            val captured = try {
                host.capture()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RepeatCaptureOutcome.Error(e.message ?: "读取界面失败")
            }
            if (callbacks.isCancelled()) {
                loopGuard.reset()
                recordConsumedOnTerminal(budget, consumed)
                return AgentBatchCallResult.Terminal(AgentOutcome.Cancelled("cancelled_by_user"))
            }
            if (budget.expired()) {
                loopGuard.reset()
                recordConsumedOnTerminal(budget, consumed)
                return AgentBatchCallResult.Terminal(budget.timeoutOutcome())
            }
            val iterationPath = "${loopState.decisionIndex}.repeat[$round]"
            val snap = when (captured) {
                is RepeatCaptureOutcome.Blocked -> {
                    loopGuard.reset()
                    callbacks.onAudit(
                        "observe",
                        "protected",
                        "blocked_${captured.code}",
                        captured.packageName,
                        captured.message,
                    )
                    recordConsumedOnTerminal(budget, consumed)
                    return AgentBatchCallResult.Terminal(blockedOutcome(captured.code, captured.message))
                }
                is RepeatCaptureOutcome.Error -> {
                    loopGuard.reset()
                    onLatestSnapshot(null)
                    val summary = RepeatPolicy.summarySnapshotError(params, round, completed)
                    val error = "无法读取界面：${captured.message}（${RepeatPolicy.prefix(params)} 已完成 $completed/$total 次）"
                    callbacks.onAudit(RepeatPolicy.TOOL_NAME, "none", "repeat_failed", anchor.packageName, summary)
                    callbacks.onStep(
                        repeatStep(
                            call = call,
                            snap = baseSnapshot,
                            seq = loopState.actionCount + consumed + 1,
                            iterationPath = iterationPath,
                            actionSummary = summary,
                            postcheck = "未执行",
                            result = "failed",
                            error = error,
                            elapsedMs = clock() - roundStarted,
                        )
                    )
                    return AgentBatchCallResult.Step(false, summary, error, actionsConsumed = consumed)
                }
                is RepeatCaptureOutcome.Ok -> captured.snapshot
            }
            snapshotBlock(snap, selfPackage)?.let { (code, message, needsType) ->
                loopGuard.reset()
                recordConsumedOnTerminal(budget, consumed)
                return AgentBatchCallResult.Terminal(
                    if (needsType == "self_app") AgentOutcome.Failed(code, message)
                    else AgentOutcome.NeedsUser(needsType, message)
                )
            }
            ScreenAccessPolicy.systemDialogPackage(snap.packageName, snap.windowPackages)?.let { pkg ->
                loopGuard.reset()
                callbacks.onAudit(RepeatPolicy.TOOL_NAME, "security", "blocked_system_dialog", pkg, "系统权限/安装弹窗")
                recordConsumedOnTerminal(budget, consumed)
                return AgentBatchCallResult.Terminal(
                    AgentOutcome.NeedsUser(
                        "system_dialog",
                        "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，请自行处理。",
                    )
                )
            }
            val candidates = snap.elements.map { RepeatPolicy.candidateOf(it) }
            // H1: scroll checks the same page-chrome anchor (not only package/window identity);
            // an unclassifiable scroll container role stops conservatively before acting.
            val pageContext = RepeatPolicy.pageContext(candidates, params)
            if (pageContext.ambiguous) {
                loopGuard.reset()
                onLatestSnapshot(snap)
                val summary = RepeatPolicy.summaryScrollContextAmbiguous(params, completed)
                val error = "${RepeatPolicy.STOP_SCROLL_CONTEXT_AMBIGUOUS}（${RepeatPolicy.prefix(params)} " +
                    "已完成 $completed/$total 次，未执行第 $round 次，请重新观察）"
                callbacks.onAudit(
                    RepeatPolicy.TOOL_NAME,
                    "none",
                    "repeat_page_context_ambiguous",
                    snap.packageName,
                    summary,
                )
                callbacks.onStep(
                    repeatStep(
                        call = call,
                        snap = snap,
                        seq = loopState.actionCount + consumed + 1,
                        iterationPath = iterationPath,
                        actionSummary = summary,
                        postcheck = "未执行",
                        result = "failed",
                        error = error,
                        elapsedMs = clock() - roundStarted,
                    )
                )
                return AgentBatchCallResult.Step(false, summary, error, actionsConsumed = consumed)
            }
            anchor = RepeatPolicy.adoptAnchor(anchor, snap.packageName, snap.windowIdentity, pageContext.key)
            if (!RepeatPolicy.anchorMatches(anchor, snap.packageName, snap.windowIdentity, pageContext.key)) {
                loopGuard.reset()
                onLatestSnapshot(snap)
                val summary = RepeatPolicy.summaryPageChangedBefore(params, round, completed)
                val error = "界面已切换（应用/窗口/页面变化）：当前 ${snap.packageName}/" +
                    "${snap.windowIdentity.ifBlank { "未知窗口" }}" +
                    "（${RepeatPolicy.prefix(params)} 已完成 $completed/$total 次，未执行第 $round 次，请重新观察）"
                callbacks.onAudit(RepeatPolicy.TOOL_NAME, "none", "repeat_window_changed", snap.packageName, summary)
                callbacks.onStep(
                    repeatStep(
                        call = call,
                        snap = snap,
                        seq = loopState.actionCount + consumed + 1,
                        iterationPath = iterationPath,
                        actionSummary = summary,
                        postcheck = "未执行",
                        result = "failed",
                        error = error,
                        elapsedMs = clock() - roundStarted,
                    )
                )
                return AgentBatchCallResult.Step(false, summary, error, actionsConsumed = consumed)
            }
            onLatestSnapshot(snap)

            val target: RepeatPolicy.Candidate? = if (params.action == RepeatPolicy.ACTION_SCROLL) {
                null
            } else {
                when (val selection = tracker.select(candidates)) {
                    is RepeatPolicy.Selection.Found -> selection.candidate
                    is RepeatPolicy.Selection.None -> {
                        val notCheckable = selection.reason == RepeatPolicy.STOP_TARGET_NOT_CHECKABLE
                        val ambiguous = selection.reason == RepeatPolicy.STOP_TARGET_AMBIGUOUS
                        val summary = when {
                            ambiguous -> RepeatPolicy.summaryTargetAmbiguous(params, completed)
                            notCheckable -> RepeatPolicy.summaryTargetNotCheckable(params, completed)
                            else -> RepeatPolicy.summaryNoMoreTarget(params, completed)
                        }
                        val error = "${selection.reason}（${RepeatPolicy.prefix(params)} 已完成 $completed/$total 次）"
                        callbacks.onAudit(
                            RepeatPolicy.TOOL_NAME,
                            "none",
                            when {
                                ambiguous -> "repeat_target_ambiguous"
                                notCheckable -> "repeat_target_not_checkable"
                                else -> "repeat_no_target"
                            },
                            snap.packageName,
                            summary,
                        )
                        callbacks.onStep(
                            repeatStep(
                                call = call,
                                snap = snap,
                                seq = loopState.actionCount + consumed + 1,
                                iterationPath = iterationPath,
                                actionSummary = summary,
                                postcheck = "未执行",
                                result = "failed",
                                error = error,
                                elapsedMs = clock() - roundStarted,
                            )
                        )
                        loopGuard.reset()
                        return AgentBatchCallResult.Step(false, summary, error, actionsConsumed = consumed)
                    }
                }
            }
            val targetKey = tracker.selectedIdentity().orEmpty()
            val loopArgs = buildLoopArgs(snap, target, params, targetKey)

            val syntheticArgs = buildJsonObject {
                put("snapshotId", snap.id)
                when (params.action) {
                    RepeatPolicy.ACTION_TAP -> put("elementId", target!!.id)
                    RepeatPolicy.ACTION_SET_TOGGLE -> {
                        put("elementId", target!!.id)
                        params.value?.let { put("value", it) }
                    }
                    else -> {
                        put("direction", params.direction ?: "down")
                        // H1 (fifth review): target the unique CONTENT scroll container from this
                        // round's fresh snapshot (not the first scrollable node, which may be a
                        // horizontal tab bar). Ambiguous/no-content contexts stopped earlier.
                        pageContext.scrollTargetElementId?.let { put("elementId", it) }
                    }
                }
            }
            val syntheticCall = ModelToolCall(
                id = "repeat_${call.id}_$round",
                name = params.action,
                arguments = syntheticArgs,
            )
            val stepSeq = loopState.actionCount + consumed + 1
            val outcome = host.execute(syntheticCall, snap, iterationPath, stepSeq, round)
            when (outcome) {
                is RepeatIterationOutcome.Terminal -> {
                    if (outcome.dispatched) {
                        consumed += 1
                        val inner = outcome.step
                        val recorded = if (inner != null) {
                            inner.copy(
                                seq = stepSeq,
                                iterationPath = iterationPath,
                                actionSummary = RepeatPolicy.stepSummary(
                                    params,
                                    round,
                                    inner.actionSummary.ifBlank { params.action },
                                ),
                                elapsedMs = clock() - roundStarted,
                            )
                        } else {
                            val outcomeText = outcomeMessage(outcome.outcome)
                            repeatStep(
                                call = call,
                                snap = snap,
                                seq = stepSeq,
                                iterationPath = iterationPath,
                                actionSummary = RepeatPolicy.stepSummary(
                                    params,
                                    round,
                                    outcomeText.ifBlank { params.action },
                                ),
                                postcheck = "动作已派发但结果未确认",
                                result = "failed",
                                error = outcomeText,
                                elapsedMs = clock() - roundStarted,
                            )
                        }
                        callbacks.onStep(recorded)
                    }
                    loopGuard.reset()
                    recordConsumedOnTerminal(budget, consumed)
                    return AgentBatchCallResult.Terminal(outcome.outcome)
                }
                is RepeatIterationOutcome.Step -> {
                    val stepElapsed = clock() - roundStarted
                    consumed += 1
                    val succeeded = outcome.step.result == "success"
                    if (outcome.dispatched && !outcome.noOp) {
                        anyDispatched = true
                        if (!succeeded) anyUnverified = true
                    }
                    if (!succeeded) {
                        // LoopGuard no-progress/signature windows reset on a failed iteration (M4).
                        loopGuard.observe(
                            tool = params.action,
                            args = loopArgs,
                            success = false,
                            screenChanged = outcome.screenChanged,
                        )
                        // The pre-action observation may have gone stale during execution (e.g.
                        // snapshot_stale/approval revoke); force a fresh capture on the next turn.
                        onLatestSnapshot(null)
                        val inner = outcome.step.actionSummary.ifBlank { params.action }
                        val summary = RepeatPolicy.summaryActionFailed(params, round, completed)
                        val errorText = buildString {
                            append(outcome.step.error ?: "动作失败")
                            append("（${RepeatPolicy.prefix(params)} 已完成 $completed/$total 次）")
                        }
                        callbacks.onStep(
                            outcome.step.copy(
                                seq = stepSeq,
                                iterationPath = iterationPath,
                                actionSummary = RepeatPolicy.stepSummary(params, round, inner),
                                elapsedMs = stepElapsed,
                            )
                        )
                        callbacks.onAudit(
                            RepeatPolicy.TOOL_NAME,
                            "none",
                            "repeat_failed",
                            outcome.step.targetSummary,
                            summary,
                        )
                        return AgentBatchCallResult.Step(
                            false, summary, errorText, actionsConsumed = consumed,
                            dispatched = anyDispatched, unverified = anyUnverified,
                        )
                    }
                    if (outcome.readbackMissing) {
                        loopGuard.observe(
                            tool = params.action,
                            args = loopArgs,
                            success = false,
                            screenChanged = outcome.screenChanged,
                        )
                        val actuallyDispatched = outcome.dispatched && !outcome.noOp
                        if (actuallyDispatched) {
                            anyDispatched = true
                            anyUnverified = true
                            // The action was dispatched: consume the exact approval grant so it
                            // can never be silently reused for a second dispatch.
                            outcome.approvalSignature?.let { approvals.markSucceeded(it) }
                                ?: approvals.markSucceeded(
                                    confirmationSignature(
                                        syntheticCall.name,
                                        outcome.step.targetSummary,
                                        outcome.step.actionSummary,
                                        syntheticCall.arguments,
                                    )
                                )
                        }
                        // H3: never let the pre-action snapshot survive as a finish/next-round cache.
                        onLatestSnapshot(null)
                        val inner = outcome.step.actionSummary.ifBlank { params.action }
                        val summary = if (actuallyDispatched) {
                            RepeatPolicy.summaryReadbackFailed(params, completed)
                        } else {
                            "repeat 回读失败（未派发动作）"
                        }
                        val errorText = if (actuallyDispatched) {
                            "snapshot_stale：动作已派发但无法回读界面，请重新观察" +
                                "（${RepeatPolicy.prefix(params)} 已完成 $completed/$total 次）"
                        } else {
                            "snapshot_stale：动作后无法回读界面（未派发动作，请重新观察）" +
                                "（${RepeatPolicy.prefix(params)} 已完成 $completed/$total 次）"
                        }
                        callbacks.onStep(
                            outcome.step.copy(
                                seq = stepSeq,
                                iterationPath = iterationPath,
                                actionSummary = RepeatPolicy.stepSummary(params, round, inner),
                                postcheck = outcome.step.postcheck.ifBlank {
                                    if (actuallyDispatched) "动作已派发，回读失败" else "回读失败，未派发动作"
                                },
                                result = "failed",
                                error = errorText,
                                elapsedMs = stepElapsed,
                            )
                        )
                        callbacks.onAudit(
                            RepeatPolicy.TOOL_NAME,
                            "none",
                            "repeat_readback_failed",
                            outcome.step.targetSummary,
                            summary,
                        )
                        return AgentBatchCallResult.Step(
                            false, summary, errorText, actionsConsumed = consumed,
                            dispatched = anyDispatched, unverified = anyUnverified,
                        )
                    }

                    completed += 1
                    val sequentialSummary = RepeatPolicy.stepSummary(params, round, outcome.step.actionSummary)
                    callbacks.onStep(
                        outcome.step.copy(
                            seq = stepSeq,
                            iterationPath = iterationPath,
                            actionSummary = sequentialSummary,
                            elapsedMs = stepElapsed,
                        )
                    )
                    outcome.approvalSignature?.let { approvals.markSucceeded(it) }
                        ?: approvals.markSucceeded(
                            confirmationSignature(
                                syntheticCall.name,
                                outcome.step.targetSummary,
                                outcome.step.actionSummary,
                                syntheticCall.arguments,
                            )
                        )
                    outcome.recordedStep?.let { recorded ->
                        callbacks.onActionRecorded(
                            AgentActionRecord(
                                tool = syntheticCall.name,
                                argsJson = syntheticCall.arguments.toString(),
                                actionSummary = sequentialSummary,
                                targetSummary = outcome.step.targetSummary,
                                workflowStep = recorded,
                            )
                        )
                    }
                    if (callbacks.isCancelled()) {
                        loopGuard.reset()
                        recordConsumedOnTerminal(budget, consumed)
                        return AgentBatchCallResult.Terminal(AgentOutcome.Cancelled("cancelled_by_user"))
                    }
                    // H8: a no-op "already in target state" is progress, not a real toggle.
                    lastToggle = !outcome.noOp && (
                        params.action == RepeatPolicy.ACTION_SET_TOGGLE ||
                            (params.action == RepeatPolicy.ACTION_TAP && target?.checkable == true)
                        )
                    target?.let { tracker.markProcessed(it) }

                    var postSnap = outcome.nextSnapshot
                    if (postSnap != null) {
                        onLatestSnapshot(postSnap)
                    } else if (outcome.screenChanged == true) {
                        // set_toggle / tap-on-checkable success returns readback only; capture the
                        // post-action view so the next round/batch continuation sees the new state.
                        when (val post = host.capture()) {
                            is RepeatCaptureOutcome.Ok -> {
                                postSnap = post.snapshot
                                onLatestSnapshot(postSnap)
                            }
                            is RepeatCaptureOutcome.Blocked -> {
                                loopGuard.reset()
                                callbacks.onAudit(
                                    "observe",
                                    "protected",
                                    "blocked_${post.code}",
                                    post.packageName,
                                    post.message,
                                )
                                recordConsumedOnTerminal(budget, consumed)
                                return AgentBatchCallResult.Terminal(blockedOutcome(post.code, post.message))
                            }
                            is RepeatCaptureOutcome.Error -> {
                                onLatestSnapshot(null)
                                loopGuard.observe(
                                    tool = params.action,
                                    args = loopArgs,
                                    success = false,
                                    screenChanged = null,
                                )
                                val actuallyDispatched = outcome.dispatched && !outcome.noOp
                                if (actuallyDispatched) {
                                    anyDispatched = true
                                    anyUnverified = true
                                }
                                val summary = if (actuallyDispatched) {
                                    RepeatPolicy.summaryReadbackFailed(params, completed)
                                } else {
                                    "repeat 回读失败（未派发动作）"
                                }
                                val errorText = if (actuallyDispatched) {
                                    "snapshot_stale：动作已派发但无法回读界面，请重新观察" +
                                        "（${RepeatPolicy.prefix(params)} 已完成 $completed/$total 次）"
                                } else {
                                    "snapshot_stale：动作后无法回读界面（未派发动作，请重新观察）" +
                                        "（${RepeatPolicy.prefix(params)} 已完成 $completed/$total 次）"
                                }
                                callbacks.onAudit(
                                    RepeatPolicy.TOOL_NAME,
                                    "none",
                                    "repeat_readback_failed",
                                    outcome.step.targetSummary,
                                    summary,
                                )
                                return AgentBatchCallResult.Step(
                                    false,
                                    summary,
                                    errorText,
                                    actionsConsumed = consumed,
                                    dispatched = anyDispatched,
                                    unverified = anyUnverified,
                                )
                            }
                        }
                    }
                    if (postSnap != null) {
                        val postCandidates = postSnap.elements.map { RepeatPolicy.candidateOf(it) }
                        val postPageContext = RepeatPolicy.pageContext(postCandidates, params)
                        if (postPageContext.ambiguous) {
                            val summary = RepeatPolicy.summaryScrollContextAmbiguous(params, completed)
                            val error = "${RepeatPolicy.STOP_SCROLL_CONTEXT_AMBIGUOUS}（${RepeatPolicy.prefix(params)} " +
                                "已完成 $completed/$total 次，动作后回读无法确认页面容器角色，请重新观察）"
                            callbacks.onAudit(
                                RepeatPolicy.TOOL_NAME,
                                "none",
                                "repeat_page_context_ambiguous",
                                postSnap.packageName,
                                summary,
                            )
                            loopGuard.reset()
                            return AgentBatchCallResult.Step(false, summary, error, actionsConsumed = consumed)
                        }
                        if (!RepeatPolicy.anchorMatches(
                                anchor,
                                postSnap.packageName,
                                postSnap.windowIdentity,
                                postPageContext.key,
                            )
                        ) {
                            val summary = RepeatPolicy.summaryPageChangedAfter(params, completed)
                            val error = "界面已切换（应用/窗口/页面变化）：当前 ${postSnap.packageName}/" +
                                "${postSnap.windowIdentity.ifBlank { "未知窗口" }}" +
                                "（${RepeatPolicy.prefix(params)} 已完成 $completed/$total 次，请重新观察）"
                            callbacks.onAudit(
                                RepeatPolicy.TOOL_NAME,
                                "none",
                                "repeat_window_changed",
                                postSnap.packageName,
                                summary,
                            )
                            loopGuard.reset()
                            return AgentBatchCallResult.Step(false, summary, error, actionsConsumed = consumed)
                        }
                    }

                    callbacks.onProgress("已执行：$sequentialSummary")
                    val verdict = if (outcome.noOp) {
                        // H8: noop ("已是目标状态") resets no-change counts without a signature.
                        loopGuard.noteNoopProgress()
                        null
                    } else {
                        loopGuard.observe(
                            tool = params.action,
                            args = loopArgs,
                            success = true,
                            screenChanged = outcome.screenChanged,
                        )
                    }
                    if (verdict != null && verdict.stop) {
                        val base = verdict.message ?: "检测到重复动作或界面无变化，已停止以避免循环。"
                        val message = formatStopMessage(base, null, outcome.step.actionSummary, outcome.step.postcheck)
                        callbacks.onAudit(params.action, "none", "loop_detected", outcome.step.targetSummary, message)
                        val summary = if (completed >= total) {
                            RepeatPolicy.summaryReached(params, completed)
                        } else {
                            "${RepeatPolicy.prefix(params)} 完成 $completed/$total 次后停止：检测到重复动作或界面无变化"
                        }
                        return AgentBatchCallResult.Step(
                            success = true,
                            actionSummary = summary,
                            loopStopMessage = message,
                            actionsConsumed = consumed,
                            toggleAction = lastToggle,
                            dispatched = anyDispatched,
                            unverified = anyUnverified,
                        )
                    }
                    if (params.action == RepeatPolicy.ACTION_SCROLL &&
                        RepeatPolicy.isScrollNoChange(outcome.screenChanged)
                    ) {
                        val summary = RepeatPolicy.summaryScrollUnchanged(params, completed)
                        callbacks.onAudit(
                            RepeatPolicy.TOOL_NAME,
                            "none",
                            "repeat_scroll_unchanged",
                            outcome.step.targetSummary,
                            summary,
                        )
                        return AgentBatchCallResult.Step(
                            success = true,
                            actionSummary = summary,
                            actionsConsumed = consumed,
                            budgetTrimmed = consumed > 0 &&
                                budget.actionCount + consumed >= budget.maxActions,
                            toggleAction = lastToggle,
                            dispatched = anyDispatched,
                            unverified = anyUnverified,
                        )
                    }
                    round += 1
                }
            }
        }
        val summary = RepeatPolicy.summaryReached(params, completed)
        callbacks.onAudit(RepeatPolicy.TOOL_NAME, "none", "repeat_completed", anchor.packageName, summary)
        return AgentBatchCallResult.Step(
            success = true,
            actionSummary = summary,
            actionsConsumed = consumed,
            budgetTrimmed = consumed > 0 && budget.actionCount + consumed >= budget.maxActions,
            toggleAction = lastToggle,
            dispatched = anyDispatched,
            unverified = anyUnverified,
        )
    }

    private fun buildLoopArgs(
        snap: UiSnapshot,
        target: RepeatPolicy.Candidate?,
        params: RepeatPolicy.Params,
        targetKey: String,
    ): JsonObject = buildJsonObject {
        put("snapshotId", snap.id)
        if (target != null) {
            put("elementId", target.id)
            put("text", target.text)
            put("description", target.description)
            put("labelHint", target.labelHint)
            put("viewId", target.viewId)
            put("bounds", target.boundsText)
            put("targetKey", targetKey)
            if (params.action == RepeatPolicy.ACTION_SET_TOGGLE) {
                put("value", params.value?.toString() ?: "toggle")
            }
        } else {
            put("direction", params.direction ?: "down")
        }
    }

    private fun recordConsumedOnTerminal(budget: AgentTaskBudget, consumed: Int) {
        if (consumed > 0) budget.recordActions(consumed)
    }

    private fun outcomeMessage(outcome: AgentOutcome): String = when (outcome) {
        is AgentOutcome.Success -> outcome.summary
        is AgentOutcome.NeedsUser -> outcome.message
        is AgentOutcome.Failed -> outcome.message
        is AgentOutcome.Cancelled -> outcome.reason
    }

    private fun snapshotBlock(snap: UiSnapshot, selfPackage: String): Triple<String, String, String>? = when {
        // Only the synthetic SELF fallback snapshot is blocked; DroidCue's real UI is operable
        // (secret controls are filtered and refused by SelfAppSafetyPolicy).
        snap.id == "SELF" ->
            Triple(ScreenAccessPolicy.CODE_SELF_APP, "DroidCue 自身界面不会被采集或操作；请返回目标应用后继续", "self_app")
        snap.hasSensitiveField ->
            Triple("sensitive_field_page", "当前页面包含密码或验证码输入框。DroidCue 不读取、不输入、不发送，请你自己完成这一步。", "password")
        snap.sensitiveScanIncomplete ->
            Triple("sensitive_scan_incomplete", ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE, "screen_scan_incomplete")
        else -> null
    }

    private fun blockedOutcome(code: String, message: String): AgentOutcome = when (code) {
        "password", "password_field", "sensitive_field_page" -> AgentOutcome.NeedsUser(
            "password",
            "当前页面包含密码或验证码输入框。DroidCue 不读取、不输入、不发送，请你自己完成这一步。",
        )
        "sensitive_scan_incomplete" -> AgentOutcome.NeedsUser(
            "screen_scan_incomplete",
            ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE,
        )
        else -> AgentOutcome.Failed(code, message)
    }

    private fun repeatStep(
        call: ModelToolCall,
        snap: UiSnapshot,
        seq: Int,
        iterationPath: String?,
        actionSummary: String,
        postcheck: String,
        result: String,
        error: String?,
        elapsedMs: Long,
    ): TaskStepData = TaskStepData(
        seq = seq,
        actor = "ai",
        iterationPath = iterationPath,
        actionJson = AppJson.encodeToString(
            JsonObject.serializer(),
            JsonObject(mapOf("tool" to JsonPrimitive(call.name), "args" to call.arguments)),
        ),
        actionSummary = actionSummary,
        targetSummary = snap.packageName,
        precheck = "snapshot ${snap.id} · ${snap.fingerprint}",
        postcheck = postcheck,
        result = result,
        error = error,
        elapsedMs = elapsedMs,
    )

    private fun JsonObject.str(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull
}
