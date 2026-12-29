package dev.droidcue.app.realtime

import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.ExternalToolOutcome
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.safety.LiveBlock

/**
 * Executes live tool calls through [AgentEngine.executeExternalTool], which re-captures the screen,
 * verifies the snapshot is still the one the bridge assessed, re-runs SafetyGate and dispatches the
 * existing action implementation. Execution-time confirmation requires the [LiveToolContext.approval]
 * bound by [LiveToolBridge]; the executor never auto-approves. Old connections / cancelled calls
 * are rejected before dispatch, and DroidCue's own UI is filtered from every snapshot/readback.
 */
class AgentLiveActionExecutor(
    private val agentEngine: AgentEngine,
    private val settingsStore: SettingsStore,
    private val isSessionActive: () -> Boolean,
    private val isConnectionCurrent: (Long) -> Boolean = { true },
    private val isCallCancelled: (String) -> Boolean = { false },
    private val audit: (actionType: String, risk: String, decision: String, targetApp: String) -> Unit =
        { _, _, _, _ -> },
    private val selfPackage: String? = null,
    /** Called at the exact system dispatch boundary (before settle/readback) to register the receipt. */
    private val onActionDispatched: (String, LiveToolContext) -> Unit = { _, _ -> },
) : LiveActionExecutor {
    override suspend fun execute(
        call: RealtimeToolCall,
        context: LiveToolContext,
        approvedByUser: Boolean,
    ): LiveExecutionResult {
        if (!isSessionActive()) {
            return LiveExecutionResult(
                ok = false,
                status = LiveToolOutcome.STATUS_CANCELLED,
                message = "实时会话已结束或断开，未执行动作。",
            )
        }
        if (context.connectionGeneration != 0L && !isConnectionCurrent(context.connectionGeneration)) {
            return LiveExecutionResult(
                ok = false,
                status = LiveToolOutcome.STATUS_SNAPSHOT_STALE,
                message = "snapshot_stale：连接已重建，旧动作未执行。请根据最新界面摘要重新决定。",
            )
        }
        if (context.isCancelled() || isCallCancelled(call.id)) {
            return LiveExecutionResult(
                ok = false,
                status = LiveToolOutcome.STATUS_CANCELLED,
                message = "工具调用已取消，未执行动作。",
            )
        }
        val outcome = agentEngine.executeExternalTool(
            call = ModelToolCall(call.id, call.name, call.arguments),
            settings = settingsStore.state.value,
            expectedPackage = context.snapshot?.packageName,
            expectedFingerprint = context.snapshot?.fingerprint,
            expectedSnapshotId = context.snapshot?.snapshotId,
            expectedWindowVersion = context.snapshot?.windowVersion,
            expectedContentVersion = context.snapshot?.contentVersion,
            expectedWindowIdentity = context.snapshot?.windowIdentity?.takeIf { it.isNotBlank() },
            expectedSecureBlocked = context.snapshot?.secureBlocked == true,
            expectedSecureProbed = context.snapshot?.secureProbed ?: true,
            approval = context.approval,
            isCancelled = {
                context.isCancelled() ||
                    isCallCancelled(call.id) ||
                    (context.connectionGeneration != 0L && !isConnectionCurrent(context.connectionGeneration)) ||
                    !isSessionActive()
            },
            onAudit = { actionType, risk, decision, targetApp, _ ->
                audit(actionType, risk, decision, targetApp)
            },
            blockSelfPackage = selfPackage,
            onActionDispatched = { runCatching { onActionDispatched(call.id, context) } },
            deadlineElapsedMs = context.deadlineElapsedMs,
        )
        val rawFresh = outcome.nextSnapshot?.let { LiveScreenSummary.fromSnapshot(it) }
        // DroidCue's own UI is a normal observation; secret controls are filtered/refused downstream.
        return toLiveExecutionResult(outcome, rawFresh, false)
    }
}

/**
 * M-08: maps the execution outcome to a Live result while preserving the complete immutable block
 * (code+message+package actually hit); the service's ActionResult.Blocked package rides through
 * AgentOutcome/ExternalToolOutcome into this single object.
 */
internal fun toLiveExecutionResult(
    outcome: ExternalToolOutcome,
    freshSnapshot: LiveScreenSnapshot?,
    selfFresh: Boolean,
): LiveExecutionResult {
    val uncertainDispatch = outcome.actionOutcomeUnknown || outcome.status == "action_uncertain"
    val block = outcome.block ?: when {
        outcome.screenBlockCode != null -> LiveBlock(
            code = outcome.screenBlockCode,
            message = outcome.screenBlockMessage ?: outcome.message,
            packageName = outcome.blockedPackageName,
        )
        selfFresh -> LiveBlock(
            code = "self_app",
            message = "DroidCue 自身界面不会被采集",
            packageName = outcome.blockedPackageName,
        )
        outcome.blockedPackageName.isNotBlank() -> LiveBlock(
            code = outcome.status,
            message = outcome.message,
            packageName = outcome.blockedPackageName,
        )
        else -> null
    }
    return LiveExecutionResult(
        ok = outcome.ok,
        status = if (outcome.status == "action_uncertain") LiveToolOutcome.STATUS_ACTION_FAILED else outcome.status,
        message = outcome.message,
        screenSummary = if (block != null) null else freshSnapshot?.summary,
        screenSnapshot = if (block != null) null else freshSnapshot,
        screenBlockCode = block?.code ?: outcome.screenBlockCode ?: if (selfFresh) "self_app" else null,
        screenBlockMessage = block?.message ?: outcome.screenBlockMessage ?: if (selfFresh) "DroidCue 自身界面不会被采集" else null,
        blockedPackageName = block?.packageName ?: outcome.blockedPackageName,
        block = block,
        actionDispatched = outcome.actionDispatched,
        actionOutcomeUnknown = uncertainDispatch,
    )
}
