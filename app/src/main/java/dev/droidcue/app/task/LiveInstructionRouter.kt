package dev.droidcue.app.task

import dev.droidcue.app.context.ContextActivePreempt
import dev.droidcue.app.context.ContextInstructionResolver
import dev.droidcue.app.context.ContextIntentHeuristics
import dev.droidcue.app.context.ContextLexicon
import dev.droidcue.app.context.ContextRouteDecision
import dev.droidcue.app.context.ContextRouteKind
import dev.droidcue.app.context.ContextScreenBridge
import dev.droidcue.app.context.PreviousAppPolicy
import dev.droidcue.app.context.StandaloneCommandPolicy
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.voice.VoiceCommandRouter
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed class LiveRouteResult {
    data class Appended(val taskId: String, val reason: String) : LiveRouteResult()
    data class Started(val taskId: String, val reason: String) : LiveRouteResult()
    data class Replaced(val newTaskId: String, val oldTaskId: String, val reason: String) : LiveRouteResult()
    data class Busy(val message: String) : LiveRouteResult()
    data class Error(val message: String) : LiveRouteResult()
    data class Paused(val taskId: String) : LiveRouteResult()
    data class Resumed(val taskId: String) : LiveRouteResult()
    data class Stopped(val taskId: String, val cancelReason: String? = null) : LiveRouteResult()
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
    private val contextResolver: ContextInstructionResolver? = null,
) {
    /** Self-sufficient fallback so T0/T1/T2/append-failure work even without injected dependencies. */
    private val fallbackContextResolver: ContextInstructionResolver by lazy {
        ContextInstructionResolver(
            stateProvider = { taskEngine.contextState.current() },
            epochProvider = { taskEngine.currentDataEpoch() },
            screenProvider = { ContextScreenBridge.current() },
        )
    }

    private fun resolver(): ContextInstructionResolver = contextResolver ?: fallbackContextResolver

    private companion object {
        /**
         * Process-wide single-flight lock shared by every router instance (AppContainer,
         * VoiceManager, WebLiveSession, overlay): concurrent app/overlay/voice/web utterances
         * never interleave on the same task engine. Callbacks invoked under the lock must stay
         * lock-free and must never call routeActive re-entrantly.
         */
        val routeMutex = Mutex()
    }

    suspend fun routeActive(
        active: ActiveTaskState,
        text: String,
        source: TaskSource,
        voiceLine: VoiceLine? = null,
        sessionId: String? = null,
        shouldContinue: () -> Boolean = { true },
        canControl: (ActiveTaskState) -> Boolean = { true },
    ): LiveRouteResult = routeMutex.withLock {
        routeActiveLocked(active, text, source, voiceLine, sessionId, shouldContinue, canControl)
    }

    private suspend fun routeActiveLocked(
        active: ActiveTaskState,
        text: String,
        source: TaskSource,
        voiceLine: VoiceLine?,
        sessionId: String?,
        shouldContinue: () -> Boolean,
        canControl: (ActiveTaskState) -> Boolean,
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
        // Task-control phrases outrank context T0-T3 and the active append classifier:
        // cancel ends the task, pause suspends it at the next safe boundary, resume (only while
        // paused) releases the same task; any other instruction on a paused task terminates the
        // paused task first and then routes normally (context anchors stay usable).
        when (VoiceCommandRouter.classify(trimmed, isFinal = true)) {
            VoiceCommandRouter.ControlCommand.CANCEL -> {
                if (!canControl(active)) return LiveRouteResult.Error("当前任务不属于本会话，无法终止")
                val cancelSource = cancelSourceFor(source)
                val receipt = taskEngine.cancelLocalTaskByIdWithReceipt(active.id, cancelSource)
                return when (receipt.status) {
                    TaskCancelStatus.PERSISTENCE_PENDING ->
                        LiveRouteResult.Error(receipt.message?.takeIf { it.isNotBlank() } ?: "取消尚未持久化，可重试")
                    TaskCancelStatus.NOT_FOUND -> LiveRouteResult.Error("当前没有正在执行的任务")
                    else -> LiveRouteResult.Stopped(active.id, receipt.cancelReason ?: cancelSource)
                }
            }
            VoiceCommandRouter.ControlCommand.PAUSE -> {
                if (!canControl(active)) return LiveRouteResult.Error("当前任务不属于本会话，无法暂停")
                if (taskEngine.isTaskPaused(active.id)) return LiveRouteResult.Paused(active.id)
                if (taskEngine.pauseActiveTask(active.id, pauseSourceFor(source))) {
                    return LiveRouteResult.Paused(active.id)
                }
                revoked()?.let { return it }
                val current = taskEngine.current.value
                return if ((current ?: active).workflowId != null) {
                    LiveRouteResult.Error("自动化运行中，暂不支持暂停；可说「终止操作」取消")
                } else {
                    LiveRouteResult.Error("当前任务已结束，无法暂停")
                }
            }
            VoiceCommandRouter.ControlCommand.RESUME -> {
                if (taskEngine.isTaskPaused(active.id)) {
                    if (!canControl(active)) return LiveRouteResult.Error("当前没有已暂停的任务")
                    if (taskEngine.resumePausedTask(active.id, resumeSourceFor(source))) {
                        return LiveRouteResult.Resumed(active.id)
                    }
                    revoked()?.let { return it }
                    if (taskEngine.isTaskPaused(active.id)) {
                        return LiveRouteResult.Error("恢复失败，任务仍处于暂停状态")
                    }
                }
            }
            VoiceCommandRouter.ControlCommand.NONE -> Unit
        }
        if (taskEngine.isTaskPaused(active.id)) {
            // An unrecognized short utterance while paused must not silently terminate the paused
            // task; acknowledge the pause state and keep waiting for continue/cancel/new command.
            if (!isPausedSupersedeInstruction(trimmed)) {
                return LiveRouteResult.Error("任务已暂停，可说「继续」恢复或「终止操作」取消")
            }
            return supersedePausedAndRoute(
                active = active,
                text = trimmed,
                source = source,
                voiceLine = voiceLine,
                sessionId = sessionId,
                routeEpoch = routeEpoch,
                shouldContinue = shouldContinue,
            )
        }
        // T0/T1: standalone commands and "返回上一个软件" preempt the active classifier/model.
        val preempt = resolver().activePreempt(trimmed)
        when (preempt) {
            is ContextActivePreempt.Reject -> return LiveRouteResult.Error(preempt.message)
            is ContextActivePreempt.Replace -> {
                revoked()?.let { return it }
                return replaceActive(
                    active = active,
                    text = trimmed,
                    source = source,
                    voiceLine = voiceLine,
                    sessionId = sessionId,
                    routeEpoch = routeEpoch,
                    shouldContinue = shouldContinue,
                    reason = preempt.reason,
                    previousPackage = preempt.previousPackage,
                )
            }
            null -> Unit
        }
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
                    // The previous task finished while we were classifying: run idle contextual
                    // resolution against the just-finished task's fused ContextState instead of
                    // dropping the context with a plain submitNew.
                    val activeResolver = resolver()
                    val idleDecision = runCatching {
                        activeResolver.resolveIdle(
                            trimmed,
                            sessionId = sessionId,
                            shouldContinue = { revoked() == null },
                        )
                    }.getOrNull()
                    revoked()?.let { return it }
                    if (idleDecision != null) {
                        return submitDecision(
                            decision = idleDecision,
                            source = source,
                            voiceLine = voiceLine,
                            sessionId = sessionId,
                            routeEpoch = routeEpoch,
                            shouldContinue = shouldContinue,
                        )
                    }
                    submitNew(
                        trimmed, source, voiceLine, decision.reason, sessionId,
                        frozenEpoch = routeEpoch,
                        shouldContinue = shouldContinue,
                    )
                }
            }
            LiveInstructionIntent.NEW_TASK -> {
                revoked()?.let { return it }
                replaceActive(
                    active = active,
                    text = trimmed,
                    source = source,
                    voiceLine = voiceLine,
                    sessionId = sessionId,
                    routeEpoch = routeEpoch,
                    shouldContinue = shouldContinue,
                    reason = decision.reason,
                )
            }
        }
    }

    private fun cancelSourceFor(source: TaskSource): String = when (source) {
        TaskSource.VOICE -> "voice_stop"
        TaskSource.WEB -> "web_stop"
        else -> "overlay_stop"
    }

    private fun pauseSourceFor(source: TaskSource): String = when (source) {
        TaskSource.VOICE -> "voice_pause"
        TaskSource.WEB -> "web_pause"
        else -> "overlay_pause"
    }

    private fun resumeSourceFor(source: TaskSource): String = when (source) {
        TaskSource.VOICE -> "voice_resume"
        TaskSource.WEB -> "web_resume"
        else -> "overlay_resume"
    }

    /**
     * Pause -> new instruction: terminate the paused task with a distinguishable CANCELLED reason
     * (its fused ContextState stays alive for the follow-up), wait for it to release the execution
     * lock, then route the new instruction through normal idle context resolution (T0-T3).
     */
    private suspend fun supersedePausedAndRoute(
        active: ActiveTaskState,
        text: String,
        source: TaskSource,
        voiceLine: VoiceLine?,
        sessionId: String?,
        routeEpoch: Long,
        shouldContinue: () -> Boolean,
    ): LiveRouteResult {
        fun revoked(): LiveRouteResult? = when {
            !shouldContinue() -> LiveRouteResult.Cancelled
            routeEpoch != taskEngine.currentDataEpoch() ->
                LiveRouteResult.Error("数据已清除，指令未执行")
            else -> null
        }
        val cancelled = taskEngine.cancelPausedTaskForNewInstruction(
            active.id,
            waitMs = taskEngine.pausedSupersedeWaitMs,
        )
        revoked()?.let { return it }
        if (!cancelled) return LiveRouteResult.Error("正在结束暂停的任务，请稍后再试")
        val idleDecision = runCatching {
            resolver().resolveIdle(
                text,
                sessionId = sessionId,
                shouldContinue = { revoked() == null },
            )
        }.getOrNull()
        revoked()?.let { return it }
        if (idleDecision != null) {
            return submitDecision(
                decision = idleDecision,
                source = source,
                voiceLine = voiceLine,
                sessionId = sessionId,
                routeEpoch = routeEpoch,
                shouldContinue = shouldContinue,
            )
        }
        return submitNew(
            text, source, voiceLine, "paused_superseded", sessionId,
            frozenEpoch = routeEpoch,
            shouldContinue = shouldContinue,
        )
    }

    private suspend fun replaceActive(
        active: ActiveTaskState,
        text: String,
        source: TaskSource,
        voiceLine: VoiceLine?,
        sessionId: String?,
        routeEpoch: Long,
        shouldContinue: () -> Boolean,
        reason: String,
        previousPackage: String? = null,
    ): LiveRouteResult = when (val result = taskEngine.replaceWithNew(
        active.id, text, source, voiceLine, sessionId,
        frozenEpoch = routeEpoch,
        shouldContinue = shouldContinue,
        resolvedPreviousPackage = previousPackage,
    )) {
        is SubmitResult.Started -> LiveRouteResult.Replaced(result.taskId, active.id, reason)
        is SubmitResult.Busy -> LiveRouteResult.Busy("手机正在执行其他任务，暂时无法开始新任务")
        is SubmitResult.Cancelled -> LiveRouteResult.Error(result.message)
        is SubmitResult.PersistenceUnavailable -> LiveRouteResult.Error(result.message)
        is SubmitResult.Error -> LiveRouteResult.Error(result.message)
    }

    private fun submitDecision(
        decision: ContextRouteDecision,
        source: TaskSource,
        voiceLine: VoiceLine?,
        sessionId: String?,
        routeEpoch: Long,
        shouldContinue: () -> Boolean,
    ): LiveRouteResult {
        if (decision.kind == ContextRouteKind.REJECTED) {
            return LiveRouteResult.Error(decision.errorMessage ?: "指令无法执行")
        }
        val continuation = decision.kind == ContextRouteKind.CONTINUATION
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
        val reason = when {
            continuation -> decision.intentLabel
            else -> decision.reason.ifBlank { "new_task" }
        }
        return when (val submitted = taskEngine.submit(
            decision.instruction.trim(),
            source,
            voiceLine = voiceLine,
            sessionId = sessionId,
            frozenEpoch = routeEpoch,
            startGuard = { guardReason() },
            liveCommitGuard = { guardReason() },
            continuedFromTaskId = decision.continuedFromTaskId.takeIf { continuation },
            contextBlock = decision.contextBlock.takeIf { continuation },
            contextIntent = decision.intent?.name.takeIf { continuation },
            resolvedPreviousPackage = decision.previousPackage.takeIf {
                decision.kind == ContextRouteKind.PREVIOUS_APP
            },
        )) {
            is SubmitResult.Started -> LiveRouteResult.Started(submitted.taskId, reason)
            is SubmitResult.Busy -> LiveRouteResult.Busy("手机正在执行其他任务，暂时无法开始新任务")
            is SubmitResult.Cancelled -> LiveRouteResult.Error(submitted.message)
            is SubmitResult.PersistenceUnavailable -> LiveRouteResult.Error(submitted.message)
            is SubmitResult.Error -> LiveRouteResult.Error(submitted.message)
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

/**
 * While a task is paused, only a recognizable new instruction (standalone/previous-app/context
 * follow-up/compound new command or a substantive sentence) may terminate it and start routing.
 * Bare interjections ("嗯/好的/那个") keep the paused task alive instead of superseding it.
 */
private fun isPausedSupersedeInstruction(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    if (PreviousAppPolicy.matches(trimmed)) return true
    if (ContextIntentHeuristics.decide(trimmed) != null) return true
    if (StandaloneCommandPolicy.isActivePreemptable(trimmed)) return true
    val norm = ContextLexicon.normalizeCommand(trimmed)
    if (ContextLexicon.NEW_TASK_PREFIXES.any { norm.startsWith(it) }) return true
    return norm.length >= 4
}
