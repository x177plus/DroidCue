package dev.droidcue.app.web

import dev.droidcue.app.context.ContextIdleResult
import dev.droidcue.app.context.ContextInstructionResolver
import dev.droidcue.app.context.ContextRouteDecision
import dev.droidcue.app.context.ContextRouteKind
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.data.newId
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.task.ConfirmationChannel
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationPhraseAction
import dev.droidcue.app.task.ConfirmationPhraseRouter
import dev.droidcue.app.task.LiveEntryPolicy
import dev.droidcue.app.task.LiveInstructionClassifier
import dev.droidcue.app.task.LiveSessionAdmission
import dev.droidcue.app.task.LiveSessionReservation
import dev.droidcue.app.task.LiveInstructionRouter
import dev.droidcue.app.task.LiveRouteResult
import dev.droidcue.app.task.LiveSessionTracker
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.task.TaskCancelReceipt
import dev.droidcue.app.task.TaskCancelStatus
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.voice.VoiceCommandRouter
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WebLiveSnapshot(
    val active: Boolean = false,
    val partial: String = "",
    val lines: List<VoiceLine> = emptyList(),
)

/**
 * H18-06: immutable connection/request identity frozen when a web-live request or audio connection
 * enters. Later lock acquisition only re-validates this exact identity; it never adopts a newer
 * session's generation/lease/sessionId.
 */
/** H18-06/H19-06: synchronous connection permit revoked on WebSocket close/manager close. */
class WebLiveConnectionPermit {
    private val open = java.util.concurrent.atomic.AtomicBoolean(true)
    fun revoke() { open.set(false) }
    fun isOpen(): Boolean = open.get()
}

/**
 * H18-06/H19-06: immutable connection/request identity frozen when a web-live request or audio
 * connection enters. Includes the data epoch and an optional connection permit; later lock
 * acquisition only re-validates this exact identity.
 */
data class WebLiveConnectionBinding(
    val generation: Int,
    val sessionId: String?,
    val lease: LiveSessionReservation.Lease?,
    val dataEpoch: Long = 0L,
    val connectionPermit: WebLiveConnectionPermit? = null,
)

/** H19-06: web-live state snapshot paired with the exact frozen request binding. */
data class WebLiveRequestSnapshot(
    val state: WebLiveSnapshot?,
    val binding: WebLiveConnectionBinding?,
)

/**
 * Web-side live instruction session (live text + streaming voice finals).
 * Every submitted line executes immediately: if a task is active, [LiveInstructionRouter] decides
 * whether the line supplements/corrects it (append) or is a new task (replace); idle starts a new task.
 * Stop phrases cancel the active task but keep the session alive.
 */
class WebLiveSession(
    private val taskEngine: TaskEngine,
    private val recordingController: RecordingController,
    private val confirmationManager: ConfirmationManager? = null,
    classifier: LiveInstructionClassifier? = null,
    private val liveSessionTracker: LiveSessionTracker? = null,
    private val realtimeActive: () -> Boolean = { false },
    private val liveReservation: LiveSessionReservation = LiveSessionReservation(),
    private val contextResolver: ContextInstructionResolver? = null,
) {
    private val liveAdmission = LiveSessionAdmission(liveReservation)
    private val liveRouter = LiveInstructionRouter(taskEngine, classifier, contextResolver)
    private val lock = Any()
    private val submitLock = Any()
    @Volatile
    private var sessionGeneration = 0
    @Volatile
    private var liveLease: LiveSessionReservation.Lease? = null
    /** H18-06: session identity frozen at start; never re-read from a tracker after lock waits. */
    @Volatile
    private var sessionId: String? = null
    /** H18-06 test hooks: entry-to-submitLock window and post-ownership-release stop window. */
    @Volatile internal var beforeSubmitLockHook: ((String) -> Unit)? = null
    @Volatile internal var afterStopOwnershipReleaseHook: (() -> Unit)? = null
    /** Confirmation instance captured when the current web voice utterance began. */
    private var utteranceConfirmInstanceId: String? = null
    /** True once the utterance start boundary (VAD speech onset / beginUtterance) captured its binding. */
    private var utteranceCaptured = false
    /**
     * N-01: immutable active session identity published under [lock]. Lock-free guards inside
     * TaskEngine's dataWriteLock (startGuard/liveCommitGuard/shouldContinue) validate against this
     * single volatile snapshot instead of acquiring the Web session lock, removing the reverse
     * lock order against LiveSessionTracker.begin -> dataWriteLock.
     */
    private data class SessionIdentity(
        val generation: Int,
        val sessionId: String,
        val lease: LiveSessionReservation.Lease,
    )
    @Volatile private var activeIdentity: SessionIdentity? = null
    /** N-02: permit of the most recent audio connection that bound real callbacks to this session. */
    @Volatile private var lastConnectionPermit: WebLiveConnectionPermit? = null
    private val _state = MutableStateFlow(WebLiveSnapshot())
    val state: StateFlow<WebLiveSnapshot> = _state.asStateFlow()

    fun active(): Boolean = _state.value.active

    fun start(): LiveStartResult = synchronized(lock) {
        if (_state.value.active) return LiveStartResult(ok = true, message = "实时指令已在运行")
        // H1: atomic admission shared with Gemini Live and phone live instructions.
        val admission = liveAdmission.tryAcquire(LiveSessionReservation.Kind.WEB_LIVE) {
            LiveEntryPolicy.conflictForWebLive(realtimeActive(), false)
        }
        if (admission is LiveSessionAdmission.Result.Rejected) {
            return LiveStartResult(ok = false, code = "realtime_active", message = admission.message)
        }
        val lease = (admission as LiveSessionAdmission.Result.Acquired).lease
        val sessionId = try {
            liveSessionTracker?.begin(LiveSessionTracker.SOURCE_WEB)
        } catch (error: Exception) {
            // Never strand the shared reservation when the session row cannot be created.
            liveReservation.release(lease)
            return LiveStartResult(
                ok = false,
                code = "internal_error",
                message = error.message?.takeIf { it.isNotBlank() } ?: "无法开启实时指令",
            )
        }
        if (liveSessionTracker != null && sessionId == null) {
            liveReservation.release(lease)
            return LiveStartResult(ok = false, code = "live_session_busy", message = "已有实时会话正在运行")
        }
        liveLease = lease
        // H18-06: every web-live session owns a stable session id (tracker id when present) used
        // to bind its tasks and to reject late requests/audio callbacks from older sessions.
        val resolvedSessionId = sessionId ?: newId("web")
        this.sessionId = resolvedSessionId
        utteranceConfirmInstanceId = null
        utteranceCaptured = false
        lastConnectionPermit = null
        sessionGeneration++
        activeIdentity = SessionIdentity(sessionGeneration, resolvedSessionId, lease)
        _state.value = WebLiveSnapshot(active = true, lines = emptyList())
        LiveStartResult(ok = true, message = "已开启实时指令")
    }

    /** H18-06: immutable binding for an audio connection created against this active session. */
    fun currentConnectionBinding(): WebLiveConnectionBinding? = synchronized(lock) {
        if (!_state.value.active) return@synchronized null
        captureBindingLocked()
    }

    /** H19-06: atomically freeze state + identity + data epoch at the first valid entry point. */
    fun freezeRequestBinding(): WebLiveRequestSnapshot = synchronized(lock) {
        if (!_state.value.active) {
            WebLiveRequestSnapshot(null, null)
        } else {
            WebLiveRequestSnapshot(_state.value, captureBindingLocked())
        }
    }

    private fun captureBindingLocked(): WebLiveConnectionBinding {
        val identity = activeIdentity
        return if (identity != null) {
            WebLiveConnectionBinding(
                identity.generation,
                identity.sessionId,
                identity.lease,
                dataEpoch = taskEngine.currentDataEpoch(),
            )
        } else {
            WebLiveConnectionBinding(
                sessionGeneration,
                sessionId,
                liveLease,
                dataEpoch = taskEngine.currentDataEpoch(),
            )
        }
    }

    private fun bindingIdentityMatchesLocked(binding: WebLiveConnectionBinding): Boolean {
        val identity = activeIdentity ?: return false
        return identity.generation == binding.generation &&
            identity.sessionId == binding.sessionId &&
            identity.lease == binding.lease
    }

    private fun bindingMatchesLocked(binding: WebLiveConnectionBinding): Boolean =
        bindingIdentityMatchesLocked(binding) && binding.connectionPermit?.isOpen() != false

    private fun bindingIdentityMatchesLockFree(binding: WebLiveConnectionBinding): Boolean {
        val identity = activeIdentity ?: return false
        return identity.generation == binding.generation &&
            identity.sessionId == binding.sessionId &&
            identity.lease == binding.lease
    }

    private fun bindingMatchesLockFree(binding: WebLiveConnectionBinding): Boolean =
        bindingIdentityMatchesLockFree(binding) && binding.connectionPermit?.isOpen() != false

    private fun bindingContentCurrentLocked(binding: WebLiveConnectionBinding): Boolean =
        bindingMatchesLocked(binding) && binding.dataEpoch == taskEngine.currentDataEpoch()

    /** H17-06/N-01: lock-free validation; safe inside TaskEngine's dataWriteLock/instance locks. */
    private fun bindingCurrent(binding: WebLiveConnectionBinding): Boolean =
        bindingMatchesLockFree(binding) && binding.dataEpoch == taskEngine.currentDataEpoch()

    /** True only when the paused active task is owned by this web-live session. */
    private fun webPausedTask(binding: WebLiveConnectionBinding): Boolean {
        if (!taskEngine.isTaskPaused()) return false
        val active = taskEngine.current.value ?: return false
        return active.isActive && active.source == TaskSource.WEB &&
            binding.sessionId != null && active.sessionId == binding.sessionId
    }

    fun stop(): LiveStopResult {
        val leaseToRelease: LiveSessionReservation.Lease?
        val stoppedSessionId: String?
        synchronized(lock) {
            if (!_state.value.active) {
                return LiveStopResult(ok = false, code = "live_not_active", message = "当前没有开启实时指令")
            }
            // H17-06: the session lock only freezes/revokes session ownership. Task cancellation,
            // recording stop and live-session persistence run AFTER releasing it (no reverse lock
            // order against TaskEngine's dataWriteLock).
            sessionGeneration++
            stoppedSessionId = sessionId
            activeIdentity = null
            lastConnectionPermit = null
            sessionId = null
            utteranceConfirmInstanceId = null
            utteranceCaptured = false
            _state.value = WebLiveSnapshot(active = false, lines = emptyList())
            leaseToRelease = liveLease
            liveLease = null
        }
        leaseToRelease?.let { liveReservation.release(it) }
        afterStopOwnershipReleaseHook?.let { runCatching { it() } }
        val activeTask = taskEngine.current.value
        var cancelReceipt: TaskCancelReceipt? = null
        if (activeTask != null && activeTask.isActive && activeTask.source == TaskSource.WEB &&
            stoppedSessionId != null && activeTask.sessionId == stoppedSessionId
        ) {
            // M16-06/M17-05/M18-03: bind to the exact frozen instance id and the session that
            // owned it; a non-live web task or a successor session task is never cancelled.
            cancelReceipt = taskEngine.cancelLocalTaskByIdWithReceipt(activeTask.id, "web_live_exit")
        }
        val cancelledTerminal = cancelReceipt?.status == TaskCancelStatus.CANCELLED
        val cancelRequested = cancelReceipt?.status == TaskCancelStatus.REQUESTED
        val cancelFailed = cancelReceipt?.persistenceFailed == true
        // H14-02/M14-01: release recording and finish the live session even when one of them
        // throws; the caller sees the failure (clear-all-data preflight aborts) but no recording
        // or live session ownership is left half-closed.
        var failure: Throwable? = null
        val segment = try {
            if (recordingController.state.value.active) recordingController.stop() else null
        } catch (t: Throwable) {
            failure = t
            runCatching { recordingController.cancel() }
            null
        }
        try {
            liveSessionTracker?.finish(
                cancelReason = if (cancelledTerminal || cancelRequested || cancelFailed) {
                    "web_live_exit"
                } else {
                    null
                },
                cancelled = cancelledTerminal || cancelFailed,
            )
        } catch (t: Throwable) {
            if (failure == null) failure = t
        }
        if (failure != null) throw failure
        val message = buildString {
            when {
                cancelFailed -> {
                    append("已停止网页实时指令，但终止当前任务未持久化：")
                    append(cancelReceipt?.message?.takeIf { it.isNotBlank() } ?: "可重试")
                }
                cancelledTerminal -> append("已停止网页实时指令并终止当前任务")
                cancelRequested -> append("已停止网页实时指令，已请求终止当前任务，正在取消")
                else -> append("已停止网页实时指令")
            }
            if (segment != null) append("；已保存片段「${segment.title}」（${segment.actions.size} 步）")
        }
        if (cancelFailed) {
            return LiveStopResult(
                ok = false,
                code = "persistence_unavailable",
                message = message,
                segment = segment,
                cancelledTask = false,
                cancelReason = cancelReceipt?.cancelReason ?: "web_live_exit",
                errorCode = "persistence_unavailable",
                retryable = true,
                cancelState = "persistence_pending",
            )
        }
        return LiveStopResult(
            ok = true,
            message = message,
            segment = segment,
            // M17-05: REQUESTED is not completed cancellation; never claim cancelled_task early.
            cancelledTask = cancelledTerminal,
            cancelReason = when {
                cancelledTerminal || cancelRequested ->
                    cancelReceipt?.cancelReason ?: "web_live_exit"
                else -> null
            },
            cancelState = when (cancelReceipt?.status) {
                TaskCancelStatus.REQUESTED -> "requested"
                TaskCancelStatus.CANCELLED -> "cancelled"
                else -> null
            },
        )
    }

    /** Updates the live partial transcript (from the web audio session) without touching lines. */
    fun updatePartial(text: String, binding: WebLiveConnectionBinding? = null): Unit = synchronized(lock) {
        if (!_state.value.active) return
        if (binding != null) {
            val contentCurrent = bindingContentCurrentLocked(binding)
            if (!contentCurrent) {
                // N-02: a revoked connection may only clear its own partial on close; a newer
                // connection's live state is never touched by an old connection's cleanup.
                val permit = binding.connectionPermit
                val closedCleanup = text.isEmpty() &&
                    bindingIdentityMatchesLocked(binding) &&
                    permit?.isOpen() == false &&
                    (lastConnectionPermit == null || lastConnectionPermit === permit)
                if (!closedCleanup) return
            } else {
                binding.connectionPermit?.let { lastConnectionPermit = it }
            }
        }
        if (_state.value.partial == text) return
        if (!utteranceCaptured && _state.value.partial.isEmpty() && text.isNotEmpty()) {
            // Fallback when the engine emits no explicit speech-start event: first non-empty
            // partial binds. With a real VAD SpeechStarted event, beginUtterance already captured.
            beginUtteranceLocked()
        }
        _state.value = _state.value.copy(partial = text)
    }

    /** Captures the pending confirmation instance (if any) for the utterance that starts now. */
    fun beginUtterance(binding: WebLiveConnectionBinding? = null) {
        synchronized(lock) {
            if (binding != null) {
                if (!bindingContentCurrentLocked(binding)) return
                binding.connectionPermit?.let { lastConnectionPermit = it }
            }
            if (!utteranceCaptured) beginUtteranceLocked()
        }
    }

    /** Abandons the current utterance binding (recognizer restart / empty final / close). */
    fun abandonUtterance(binding: WebLiveConnectionBinding? = null) {
        synchronized(lock) {
            if (binding != null) {
                val contentCurrent = bindingContentCurrentLocked(binding)
                if (!contentCurrent) {
                    val permit = binding.connectionPermit
                    val closedCleanup = bindingIdentityMatchesLocked(binding) &&
                        permit?.isOpen() == false &&
                        (lastConnectionPermit == null || lastConnectionPermit === permit)
                    if (!closedCleanup) return
                }
            }
            utteranceCaptured = false
            utteranceConfirmInstanceId = null
        }
    }

    /**
     * N-02: dedicated cleanup for a closed audio connection. Unlike normal partial/utterance
     * callbacks it does NOT require the connection permit to remain open: closing the socket
     * revokes the permit, yet any partial/utterance captured by that connection must be cleared
     * so /api/state has no stale partial and a reconnected stream can capture the next utterance.
     */
    fun onAudioConnectionClosed(binding: WebLiveConnectionBinding) {
        synchronized(lock) {
            if (!_state.value.active) return
            if (!bindingIdentityMatchesLocked(binding)) return
            val permit = binding.connectionPermit
            if (lastConnectionPermit != null && permit != null && lastConnectionPermit !== permit) {
                // A newer connection already bound callbacks; never clear its live state.
                return
            }
            if (_state.value.partial.isNotEmpty()) {
                _state.value = _state.value.copy(partial = "")
            }
            utteranceCaptured = false
            utteranceConfirmInstanceId = null
            if (permit != null && lastConnectionPermit === permit) lastConnectionPermit = null
        }
    }

    private fun beginUtteranceLocked() {
        if (utteranceCaptured) return
        utteranceCaptured = true
        utteranceConfirmInstanceId = confirmationManager?.pending?.value?.instanceId
    }

    /** Voice final text shares the exact same semantics as typed live text (lines/actions identical). */
    fun submitFinal(text: String, binding: WebLiveConnectionBinding? = null): LiveSubmitResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return LiveSubmitResult("rejected", "请输入指令内容")
        // H18-06: validations/utterance consumption happen under the session lock and verify the
        // exact connection binding before touching any state (old audio finals are rejected).
        val requestBinding: WebLiveConnectionBinding
        val captured: String?
        val pending: Boolean
        synchronized(lock) {
            if (!_state.value.active) return LiveSubmitResult("rejected", "请先开启实时指令")
            if (binding != null) {
                if (!bindingContentCurrentLocked(binding)) return LiveSubmitResult("rejected", "实时指令已结束")
                requestBinding = binding
            } else {
                requestBinding = captureBindingLocked()
            }
            if (_state.value.partial.isNotEmpty()) {
                _state.value = _state.value.copy(partial = "")
            }
            // Consume the utterance binding; never fall back to the current pending confirmation.
            captured = utteranceConfirmInstanceId
            utteranceConfirmInstanceId = null
            utteranceCaptured = false
            pending = confirmationManager?.hasPending() == true
        }
        // Stop/pause phrases are independent of confirmation binding and take precedence even
        // when no instance was captured (H20/M14).
        if (VoiceCommandRouter.matchCancel(trimmed, isFinal = true) ||
            VoiceCommandRouter.matchPause(trimmed, isFinal = true)
        ) {
            return submitText(trimmed, confirmInstanceId = null, binding = requestBinding)
        }
        if (pending && captured == null) {
            // A paused web-live task may be resumed while its confirmation dialog is pending;
            // resume is task control, not a confirmation answer, so it needs no instance id.
            if (webPausedTask(requestBinding) && VoiceCommandRouter.matchResume(trimmed, isFinal = true)) {
                return submitText(trimmed, confirmInstanceId = null, binding = requestBinding)
            }
            return LiveSubmitResult("rejected", "确认已变化，请刷新后重试")
        }
        return submitText(trimmed, confirmInstanceId = captured, binding = requestBinding)
    }

    fun submitText(
        text: String,
        confirmInstanceId: String? = null,
        binding: WebLiveConnectionBinding? = null,
    ): LiveSubmitResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return LiveSubmitResult("rejected", "请输入指令内容")
        // H18-06: freeze the immutable session identity at request entry (generation, sessionId,
        // and connection lease). Never read current fields again after waiting on submitLock.
        val requestBinding: WebLiveConnectionBinding = binding ?: synchronized(lock) {
            if (!_state.value.active) return LiveSubmitResult("rejected", "请先开启实时指令")
            captureBindingLocked()
        }
        if (!bindingCurrent(requestBinding)) return LiveSubmitResult("rejected", "实时指令已结束")
        val cm = confirmationManager
        val webPaused = webPausedTask(requestBinding)
        when (val pre = WebLiveTextPolicy.preRoute(trimmed, cm?.hasPending() == true, confirmInstanceId, webPaused)) {
            WebLiveTextPreRoute.StopCommand -> {
                // M18-03: stop phrases freeze the session identity/sessionId at entry and only
                // target the exact task owned by this live session (never a non-live/newer task).
                val targetTask = synchronized(lock) {
                    if (!bindingMatchesLocked(requestBinding)) {
                        return LiveSubmitResult("rejected", "实时指令已结束")
                    }
                    taskEngine.current.value?.takeIf {
                        it.isActive && it.source == TaskSource.WEB &&
                            requestBinding.sessionId != null &&
                            it.sessionId == requestBinding.sessionId
                    }
                }
                if (targetTask != null) {
                    taskEngine.recordVoiceStopLine(trimmed, expectedTaskId = targetTask.id)
                }
                val receipt = if (targetTask != null) {
                    taskEngine.cancelLocalTaskByIdWithReceipt(targetTask.id, "web_stop")
                } else {
                    null
                }
                if (!appendLineBound(requestBinding, WebLiveLinePolicy.stopLine(trimmed))) {
                    return LiveSubmitResult("rejected", "实时指令已结束")
                }
                return if (receipt?.persistenceFailed == true) {
                    // M16-06: never report action=stopped / HTTP success when persistence failed.
                    LiveSubmitResult(
                        action = "rejected",
                        message = "取消尚未持久化，可重试：${receipt.message?.takeIf { it.isNotBlank() } ?: "持久化不可用"}",
                        cancelReason = receipt.cancelReason ?: "web_stop",
                        errorCode = "persistence_unavailable",
                        retryable = true,
                        cancelState = "persistence_pending",
                    )
                } else {
                    val message = when {
                        receipt == null -> "当前没有正在执行的任务，实时指令仍开启"
                        receipt.status == TaskCancelStatus.REQUESTED -> "已请求终止当前任务，正在取消；实时指令仍开启"
                        else -> "已终止当前任务，实时指令仍开启"
                    }
                    LiveSubmitResult(
                        action = "stopped",
                        message = message,
                        cancelReason = if (receipt != null) receipt.cancelReason ?: "web_stop" else null,
                        cancelState = when (receipt?.status) {
                            TaskCancelStatus.REQUESTED -> "requested"
                            TaskCancelStatus.CANCELLED -> "cancelled"
                            else -> null
                        },
                    )
                }
            }
            WebLiveTextPreRoute.PauseCommand -> {
                val targetTask = synchronized(lock) {
                    if (!bindingMatchesLocked(requestBinding)) {
                        return LiveSubmitResult("rejected", "实时指令已结束")
                    }
                    taskEngine.current.value?.takeIf {
                        it.isActive && it.source == TaskSource.WEB &&
                            requestBinding.sessionId != null &&
                            it.sessionId == requestBinding.sessionId
                    }
                }
                if (targetTask == null) {
                    return LiveSubmitResult("rejected", "当前没有正在执行的任务，无法暂停")
                }
                if (!taskEngine.pauseActiveTask(targetTask.id, "web_pause")) {
                    return if (taskEngine.current.value?.let { it.id == targetTask.id && it.workflowId != null } == true) {
                        LiveSubmitResult("rejected", "自动化运行中，暂不支持暂停；可说「终止操作」取消")
                    } else {
                        LiveSubmitResult("rejected", "当前任务已结束，无法暂停")
                    }
                }
                if (!appendLineBound(requestBinding, WebLiveLinePolicy.pauseLine(trimmed))) {
                    return LiveSubmitResult("rejected", "实时指令已结束")
                }
                return LiveSubmitResult("paused", "已暂停 · 可说继续/取消任务", targetTask.id)
            }
            WebLiveTextPreRoute.ResumeCommand -> {
                val targetTask = synchronized(lock) {
                    if (!bindingMatchesLocked(requestBinding)) {
                        return LiveSubmitResult("rejected", "实时指令已结束")
                    }
                    taskEngine.current.value?.takeIf {
                        it.isActive && it.source == TaskSource.WEB &&
                            requestBinding.sessionId != null &&
                            it.sessionId == requestBinding.sessionId
                    }
                }
                if (targetTask == null || !taskEngine.isTaskPaused(targetTask.id)) {
                    return LiveSubmitResult("rejected", "当前没有已暂停的任务")
                }
                if (!taskEngine.resumePausedTask(targetTask.id, "web_resume")) {
                    return LiveSubmitResult("rejected", "当前没有已暂停的任务")
                }
                if (!appendLineBound(requestBinding, WebLiveLinePolicy.resumeLine(trimmed))) {
                    return LiveSubmitResult("rejected", "实时指令已结束")
                }
                return LiveSubmitResult("resumed", "已继续执行", targetTask.id)
            }
            WebLiveTextPreRoute.WaitingForConfirmation ->
                return LiveSubmitResult("rejected", "正在等待确认：请说或输入「允许」或「拒绝」")
            WebLiveTextPreRoute.InstanceMissing ->
                return LiveSubmitResult("rejected", "确认已变化，请刷新后重试")
            is WebLiveTextPreRoute.Confirmation -> {
                return synchronized(submitLock) {
                    if (!bindingCurrent(requestBinding)) {
                        return@synchronized LiveSubmitResult("rejected", "实时指令已结束")
                    }
                    when (pre.action) {
                        ConfirmationPhraseAction.APPROVE -> {
                            if (cm == null || !cm.approve(ConfirmationChannel.WEB_API, pre.instanceId, null, null)) {
                                LiveSubmitResult("rejected", "确认已变化，请刷新后重试")
                            } else if (!appendLineBound(requestBinding, WebLiveLinePolicy.confirmLine(trimmed))) {
                                LiveSubmitResult("rejected", "实时指令已结束")
                            } else {
                                LiveSubmitResult("confirmed", "已确认：允许，任务继续执行")
                            }
                        }
                        ConfirmationPhraseAction.DENY -> {
                            if (cm == null || !cm.deny(ConfirmationChannel.WEB_API, pre.instanceId, null, null)) {
                                LiveSubmitResult("rejected", "确认已变化，请刷新后重试")
                            } else if (!appendLineBound(requestBinding, WebLiveLinePolicy.confirmLine(trimmed))) {
                                LiveSubmitResult("rejected", "实时指令已结束")
                            } else {
                                LiveSubmitResult("confirmed", "已确认：拒绝，任务不再执行该动作")
                            }
                        }
                    }
                }
            }
            WebLiveTextPreRoute.Instruction -> Unit
        }
        beforeSubmitLockHook?.let { runCatching { it(trimmed) } }
        synchronized(submitLock) {
            // H18-06/H19-06: only re-validate the frozen identity (session + connection permit +
            // data epoch captured at entry) after waiting on submitLock.
            if (!bindingCurrent(requestBinding)) return LiveSubmitResult("rejected", "实时指令已结束")
            val entryEpoch = requestBinding.dataEpoch
            val sessionId = requestBinding.sessionId
            // H17-06/N-01: lock-free immutable identity/permit check; NEVER acquires the Web
            // session lock inside TaskEngine's dataWriteLock/instance locks.
            fun liveGuardReason(): String? = when {
                !bindingMatchesLockFree(requestBinding) -> "live_session_revoked"
                entryEpoch != taskEngine.currentDataEpoch() -> "data_cleared"
                requestBinding.connectionPermit?.isOpen() == false -> "live_session_revoked"
                else -> null
            }
            val activeTask = taskEngine.current.value
            if (activeTask != null && activeTask.isActive) {
                val result = runCatching {
                    runBlocking {
                        liveRouter.routeActive(
                            active = activeTask,
                            text = trimmed,
                            source = TaskSource.WEB,
                            voiceLine = VoiceLine(trimmed, "instruction"),
                            sessionId = sessionId,
                            shouldContinue = { liveGuardReason() == null },
                            canControl = { task ->
                                task.source == TaskSource.WEB &&
                                    requestBinding.sessionId != null &&
                                    task.sessionId == requestBinding.sessionId
                            },
                        )
                    }
                }.getOrElse { error ->
                    LiveRouteResult.Error(error.message?.takeIf { it.isNotBlank() } ?: "实时指令执行失败")
                }
                return when (result) {
                    is LiveRouteResult.Appended -> {
                        if (!appendLineBound(
                                requestBinding,
                                WebLiveLinePolicy.routeLine(trimmed, result)!!,
                            )
                        ) {
                            return LiveSubmitResult("rejected", "实时指令已结束")
                        }
                        val appendLabel = dev.droidcue.app.context.ContextIntentLabels.fromReason(result.reason)
                        val message = when {
                            result.reason == "queued_workflow" -> "已排队，当前自动化结束后执行"
                            appendLabel != null && appendLabel != "继续当前任务" -> "已继续当前任务 · $appendLabel"
                            else -> "已继续当前任务（追加指令）"
                        }
                        LiveSubmitResult("appended", message)
                    }
                    is LiveRouteResult.Replaced -> {
                        if (!appendLineBound(
                                requestBinding,
                                WebLiveLinePolicy.routeLine(trimmed, result)!!,
                            )
                        ) {
                            return LiveSubmitResult("rejected", "实时指令已结束")
                        }
                        LiveSubmitResult("replaced", "已判断为新任务，已切换并开始执行", result.newTaskId)
                    }
                    is LiveRouteResult.Started -> {
                        if (!appendLineBound(
                                requestBinding,
                                WebLiveLinePolicy.routeLine(trimmed, result)!!,
                            )
                        ) {
                            return LiveSubmitResult("rejected", "实时指令已结束")
                        }
                        val startedLabel = dev.droidcue.app.context.ContextIntentLabels.fromReason(result.reason)
                        LiveSubmitResult(
                            "submitted",
                            if (startedLabel != null) "已开始执行 · $startedLabel" else "已开始执行",
                            result.taskId,
                        )
                    }
                    is LiveRouteResult.Paused -> {
                        if (!appendLineBound(requestBinding, WebLiveLinePolicy.pauseLine(trimmed))) {
                            return LiveSubmitResult("rejected", "实时指令已结束")
                        }
                        LiveSubmitResult("paused", "已暂停 · 可说继续/取消任务", result.taskId)
                    }
                    is LiveRouteResult.Resumed -> {
                        if (!appendLineBound(requestBinding, WebLiveLinePolicy.resumeLine(trimmed))) {
                            return LiveSubmitResult("rejected", "实时指令已结束")
                        }
                        LiveSubmitResult("resumed", "已继续执行", result.taskId)
                    }
                    is LiveRouteResult.Stopped -> {
                        if (!appendLineBound(requestBinding, WebLiveLinePolicy.stopLine(trimmed))) {
                            return LiveSubmitResult("rejected", "实时指令已结束")
                        }
                        LiveSubmitResult(
                            "stopped",
                            "已终止当前任务，实时指令仍开启",
                            result.taskId,
                            cancelReason = result.cancelReason,
                        )
                    }
                    is LiveRouteResult.Busy -> LiveSubmitResult("rejected", result.message)
                    is LiveRouteResult.Error -> LiveSubmitResult("rejected", result.message)
                    LiveRouteResult.Cancelled -> LiveSubmitResult("rejected", "实时指令已结束")
                }
            }
            val resolved: ContextRouteDecision? = contextResolver?.let { resolver ->
                when (val sync = resolver.resolveIdleSync(trimmed, sessionId = sessionId)) {
                    is ContextIdleResult.Decided -> sync.decision
                    is ContextIdleResult.NeedsClassifier -> runBlocking {
                        resolver.resolveIdle(
                            trimmed,
                            sessionId = sessionId,
                            shouldContinue = { liveGuardReason() == null },
                        )
                    }
                }
            }
            if (!bindingCurrent(requestBinding) || liveGuardReason() != null) {
                return LiveSubmitResult("rejected", "实时指令已结束")
            }
            if (resolved?.kind == ContextRouteKind.REJECTED) {
                return LiveSubmitResult("rejected", resolved.errorMessage ?: "指令无法执行")
            }
            val continuation = resolved?.kind == ContextRouteKind.CONTINUATION
            return when (val submitted = taskEngine.submit(
                trimmed,
                TaskSource.WEB,
                voiceLine = VoiceLine(trimmed, "instruction"),
                sessionId = sessionId,
                frozenEpoch = entryEpoch,
                startGuard = { liveGuardReason() },
                liveCommitGuard = { liveGuardReason() },
                continuedFromTaskId = resolved?.continuedFromTaskId?.takeIf { continuation },
                contextBlock = resolved?.contextBlock?.takeIf { continuation },
                contextIntent = resolved?.intent?.name?.takeIf { continuation },
                resolvedPreviousPackage = resolved?.previousPackage?.takeIf {
                    resolved.kind == ContextRouteKind.PREVIOUS_APP
                },
            )) {
                is SubmitResult.Started -> {
                    if (!appendLineBound(
                            requestBinding,
                            WebLiveLinePolicy.instructionLine(trimmed, submitted.taskId),
                        )
                    ) {
                        return LiveSubmitResult("rejected", "实时指令已结束")
                    }
                    val label = resolved?.intentLabel?.takeIf { it.isNotBlank() }
                    val message = if (label != null) "已开始执行 · $label" else "已开始执行"
                    LiveSubmitResult("submitted", message, submitted.taskId)
                }
                is SubmitResult.Busy -> LiveSubmitResult("rejected", "手机正在执行其他任务，暂时无法开始新任务")
                is SubmitResult.Cancelled -> LiveSubmitResult("rejected", submitted.message)
                is SubmitResult.PersistenceUnavailable -> LiveSubmitResult("rejected", submitted.message)
                is SubmitResult.Error -> LiveSubmitResult("rejected", submitted.message)
            }
        }
    }

    private fun appendLine(line: VoiceLine) {
        synchronized(lock) { appendLineLocked(line) }
    }

    /** H19-06: state check + display/record append under ONE session-lock acquisition. */
    private fun appendLineBound(binding: WebLiveConnectionBinding, line: VoiceLine): Boolean =
        synchronized(lock) {
            if (!bindingContentCurrentLocked(binding)) return false
            appendLineLocked(line)
            true
        }

    private fun appendLineLocked(line: VoiceLine) {
        val next = (_state.value.lines + line).takeLast(MAX_LINES)
        _state.value = _state.value.copy(lines = next)
    }

    private companion object {
        const val MAX_LINES = 50
    }
}

/** Pre-routing decision for web live text/voice finals (stop phrases independent of confirmation). */
sealed interface WebLiveTextPreRoute {
    data object StopCommand : WebLiveTextPreRoute
    data object PauseCommand : WebLiveTextPreRoute
    data object ResumeCommand : WebLiveTextPreRoute
    data object WaitingForConfirmation : WebLiveTextPreRoute
    data object InstanceMissing : WebLiveTextPreRoute
    data class Confirmation(val action: ConfirmationPhraseAction, val instanceId: String) : WebLiveTextPreRoute
    data object Instruction : WebLiveTextPreRoute
}

object WebLiveTextPolicy {
    /**
     * H12 routing: a request that carries a confirmation instance may ONLY enter that instance's
     * confirmation handling. If nothing is pending it is rejected (never treated as a new ordinary
     * instruction); with a pending confirmation only an exact approve/deny phrase routes to
     * [WebLiveTextPreRoute.Confirmation] using the echoed instance id. Requests without an instance
     * keep the previous stop/instruction/confirmation behavior.
     */
    fun preRoute(
        text: String,
        hasPending: Boolean,
        confirmInstanceId: String?,
        taskPaused: Boolean = false,
    ): WebLiveTextPreRoute {
        val trimmed = text.trim()
        val instance = confirmInstanceId?.trim().orEmpty()
        if (instance.isEmpty()) {
            // Cancel/pause are task-control commands independent of any pending confirmation dialog.
            if (VoiceCommandRouter.matchCancel(trimmed, isFinal = true)) return WebLiveTextPreRoute.StopCommand
            if (VoiceCommandRouter.matchPause(trimmed, isFinal = true)) return WebLiveTextPreRoute.PauseCommand
            // A paused task's pure resume word must resume it instead of auto-approving a dialog.
            if (taskPaused && VoiceCommandRouter.matchResume(trimmed, isFinal = true)) {
                return WebLiveTextPreRoute.ResumeCommand
            }
            if (!hasPending) return WebLiveTextPreRoute.Instruction
            val action = ConfirmationPhraseRouter.match(trimmed)
                ?: return WebLiveTextPreRoute.WaitingForConfirmation
            // Pending confirmation but no instance captured: never adopt the current pending id.
            return WebLiveTextPreRoute.InstanceMissing
        }
        // A paused task's pure resume word must resume it, never auto-answer a pending confirmation
        // with the overlapping "继续" approval phrase.
        if (taskPaused && VoiceCommandRouter.matchResume(trimmed, isFinal = true)) {
            return WebLiveTextPreRoute.ResumeCommand
        }
        // Instance-carrying request: confirmation-only route (H12).
        if (!hasPending) return WebLiveTextPreRoute.InstanceMissing
        val action = ConfirmationPhraseRouter.match(trimmed)
            ?: return WebLiveTextPreRoute.WaitingForConfirmation
        return WebLiveTextPreRoute.Confirmation(action, instance)
    }
}
