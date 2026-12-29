package dev.droidcue.app.task

import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.VoiceLine

sealed class LiveRouteResult {
    data class Appended(val taskId: String, val reason: String) : LiveRouteResult()
    data class Started(val taskId: String, val reason: String) : LiveRouteResult()
    data class Replaced(val newTaskId: String, val oldTaskId: String, val reason: String) : LiveRouteResult()
    data class Busy(val message: String) : LiveRouteResult()
    data class Error(val message: String) : LiveRouteResult()
    data object Cancelled : LiveRouteResult()
}

/**
 * Shared live-instruction routing for phone voice and web live sessions.
 * While a task is active, decides whether the new utterance continues/corrects it (append) or is
 * an independent new task (cancel the old task and start the new one).
 */
class LiveInstructionRouter(
    private val taskEngine: TaskEngine,
    private val classifier: LiveInstructionClassifier? = null,
) {
    suspend fun routeActive(
        active: ActiveTaskState,
        text: String,
        source: TaskSource,
        voiceLine: VoiceLine? = null,
        sessionId: String? = null,
        shouldContinue: () -> Boolean = { true },
    ): LiveRouteResult {
        // H16-04: freeze the data generation when this live instruction enters routing; it is
        // carried through replaceWithNew/submitNew/submitInternal and re-checked at final commit.
        val routeEpoch = active.dataEpoch
        val trimmed = text.trim()
        if (trimmed.isBlank()) return LiveRouteResult.Error("指令内容不能为空")
        fun revoked(): LiveRouteResult? = when {
            !shouldContinue() -> LiveRouteResult.Cancelled
            routeEpoch != taskEngine.currentDataEpoch() ->
                LiveRouteResult.Error("数据已清除，指令未执行")
            else -> null
        }
        revoked()?.let { return it }
        val decision = classifier?.classify(active, trimmed)
            ?: LiveIntentDecision(LiveInstructionIntent.CONTINUE_CURRENT, "no_classifier")
        revoked()?.let { return it }
        return when (decision.intent) {
            LiveInstructionIntent.CONTINUE_CURRENT -> {
                // H17-07: append carries the entry generation/session guard down to the queue
                // commit; an old-generation append can never borrow the advanced clear epoch.
                if (taskEngine.appendInstruction(
                        active.id,
                        trimmed,
                        frozenEpoch = routeEpoch,
                        startGuard = { if (shouldContinue()) null else "live_session_revoked" },
                    )
                ) {
                    val reason = if (active.workflowId != null) "queued_workflow" else decision.reason
                    LiveRouteResult.Appended(active.id, reason)
                } else {
                    revoked()?.let { return it }
                    // The previous task finished while we were classifying; run this as a fresh task.
                    submitNew(
                        trimmed, source, voiceLine, decision.reason, sessionId,
                        frozenEpoch = routeEpoch,
                        shouldContinue = shouldContinue,
                    )
                }
            }
            LiveInstructionIntent.NEW_TASK -> {
                revoked()?.let { return it }
                when (val result = taskEngine.replaceWithNew(
                    active.id, trimmed, source, voiceLine, sessionId,
                    frozenEpoch = routeEpoch,
                    shouldContinue = shouldContinue,
                )) {
                    is SubmitResult.Started -> LiveRouteResult.Replaced(result.taskId, active.id, decision.reason)
                    is SubmitResult.Busy -> LiveRouteResult.Busy("手机正在执行其他任务，暂时无法开始新任务")
                    is SubmitResult.Cancelled -> LiveRouteResult.Error(result.message)
                    is SubmitResult.PersistenceUnavailable -> LiveRouteResult.Error(result.message)
                    is SubmitResult.Error -> LiveRouteResult.Error(result.message)
                }
            }
        }
    }

    suspend fun submitNew(
        text: String,
        source: TaskSource,
        voiceLine: VoiceLine? = null,
        reason: String = "new_task",
        sessionId: String? = null,
        /** H16-04: data generation frozen by routeActive (or current at entry). */
        frozenEpoch: Long? = null,
        shouldContinue: () -> Boolean = { true },
    ): LiveRouteResult {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return LiveRouteResult.Error("指令内容不能为空")
        val routeEpoch = frozenEpoch ?: taskEngine.currentDataEpoch()
        fun guardReason(): String? = when {
            routeEpoch != taskEngine.currentDataEpoch() -> "data_cleared"
            !shouldContinue() -> "live_session_revoked"
            else -> null
        }
        fun rejected(reasonCode: String): LiveRouteResult =
            if (reasonCode == "data_cleared") {
                LiveRouteResult.Error("数据已清除，任务未启动")
            } else {
                LiveRouteResult.Error("实时指令已结束，未执行")
            }
        guardReason()?.let { return rejected(it) }
        return when (val submitted = taskEngine.submit(
            trimmed,
            source,
            voiceLine = voiceLine,
            sessionId = sessionId,
            frozenEpoch = routeEpoch,
            startGuard = { guardReason() },
            liveCommitGuard = { guardReason() },
        )) {
            is SubmitResult.Started -> LiveRouteResult.Started(submitted.taskId, reason)
            is SubmitResult.Busy -> LiveRouteResult.Busy("手机正在执行其他任务，暂时无法开始新任务")
            is SubmitResult.Cancelled -> LiveRouteResult.Error(submitted.message)
            is SubmitResult.PersistenceUnavailable -> LiveRouteResult.Error(submitted.message)
            is SubmitResult.Error -> LiveRouteResult.Error(submitted.message)
        }
    }
}
