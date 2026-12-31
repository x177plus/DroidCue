package dev.droidcue.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.ContextCompat
import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.service.VoiceForegroundService
import dev.droidcue.app.task.ConfirmationChannel
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationPhraseAction
import dev.droidcue.app.context.ContextIdleResult
import dev.droidcue.app.context.ContextInstructionResolver
import dev.droidcue.app.context.ContextRouteDecision
import dev.droidcue.app.context.ContextRouteKind
import dev.droidcue.app.task.ConfirmationPhraseRouter
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.LiveInstructionClassifier
import dev.droidcue.app.task.LiveEntryPolicy
import dev.droidcue.app.task.LiveInstructionRouter
import dev.droidcue.app.task.LiveRouteResult
import dev.droidcue.app.task.LiveSessionAdmission
import dev.droidcue.app.task.LiveSessionReservation
import dev.droidcue.app.task.LiveSessionTracker
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.task.TaskCancelReceipt
import dev.droidcue.app.task.TaskCancelStatus
import dev.droidcue.app.task.TaskEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class VoiceMode { IDLE, DICTATION, LIVE, CONFIRM }

data class VoiceUiState(
    val mode: VoiceMode = VoiceMode.IDLE,
    val listening: Boolean = false,
    val statusLabel: String = "",
    val partial: String = "",
    val lines: List<VoiceLine> = emptyList(),
    val error: String? = null,
    val ended: Boolean = false,
    val dictationText: String? = null,
    val confirmationListening: Boolean = false,
    val confirmationPartial: String = "",
    val confirmationMessage: String? = null,
    /** M16-06: structured cancellation progress for UI (requested/persistence_pending/cancelled). */
    val cancelState: String? = null,
    val cancelMessage: String? = null,
    val lastCancelReceipt: TaskCancelReceipt? = null,
    /** True while the overlay inline input has temporarily paused live microphone recognition. */
    val typingPaused: Boolean = false,
)

/**
 * Pure start-time capture logic for voice confirmation answers.
 *
 * LIVE mode binds the pending confirmation when the utterance begins (via an explicit
 * listening-start callback, or on the first partial for continuous offline engines) and the final
 * phrase may only resolve that binding: a request that appears mid-utterance is never adopted.
 *
 * CONFIRM mode binds once when the one-shot confirmation listener starts; partials never re-bind,
 * and a missing binding makes the final fail instead of adopting a newer pending request.
 */
class VoiceConfirmationBinding {
    data class Binding(val instanceId: String, val requestId: String, val sessionId: String)

    private var liveBound = false
    private var liveCaptured: Binding? = null
    private var confirmCaptured: Binding? = null

    /** Starts a LIVE utterance; repeated calls for the same utterance keep the first binding. */
    fun beginLiveUtterance(pending: Binding?) {
        if (liveBound) return
        liveBound = true
        liveCaptured = pending
    }

    /** Offline continuous engines emit no listening-start hook, so the first partial binds instead. */
    fun onLivePartial(pending: Binding?) = beginLiveUtterance(pending)

    /** Consumes the utterance binding; never falls back to the current pending confirmation. */
    fun consumeLiveFinal(): Binding? {
        val captured = liveCaptured
        liveBound = false
        liveCaptured = null
        return captured
    }

    fun clearLive() {
        liveBound = false
        liveCaptured = null
    }

    fun beginConfirm(pending: Binding?) {
        confirmCaptured = pending
    }

    /** Partials never re-bind a CONFIRM listener; the start-time capture stays authoritative. */
    fun onConfirmPartial() = Unit

    fun consumeConfirmFinal(): Binding? {
        val captured = confirmCaptured
        confirmCaptured = null
        return captured
    }

    fun clearConfirm() {
        confirmCaptured = null
    }

    companion object {
        fun of(request: ConfirmationRequest?): Binding? {
            val instance = request?.instanceId?.takeIf { it.isNotBlank() } ?: return null
            return Binding(instance, request.requestId, request.sessionId)
        }
    }
}

class VoiceManager(
    context: Context,
    private val taskEngine: TaskEngine,
    private val settingsStore: SettingsStore,
    private val speechModelManager: SpeechModelManager,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val recordingController: RecordingController? = null,
    private val webLiveActive: () -> Boolean = { false },
    private val realtimeActive: () -> Boolean = { false },
    private val confirmationManager: ConfirmationManager? = null,
    liveClassifier: LiveInstructionClassifier? = null,
    private val liveSessionTracker: LiveSessionTracker? = null,
    private val liveReservation: LiveSessionReservation = LiveSessionReservation(),
    private val contextResolver: ContextInstructionResolver? = null,
) {
    private val liveAdmission = LiveSessionAdmission(liveReservation)
    private val liveRouter = LiveInstructionRouter(taskEngine, liveClassifier, contextResolver)
    /** Start-time confirmation bindings for CONFIRM and LIVE voice answers (B4). */
    private val confirmationBinding = VoiceConfirmationBinding()
    private var liveLease: LiveSessionReservation.Lease? = null
    private var dictationLease: LiveSessionReservation.Lease? = null
    private val liveDecisionMutex = Mutex()
    @Volatile
    private var liveSessionToken = 0
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var engine: VoiceEngine? = null
    private var engineId: String? = null
    @Volatile
    private var sessionGeneration = 0
    private var restartJob: Job? = null
    /** M18-04: production terminal watcher for the bound cancellation pill. */
    private var cancelWatchJob: Job? = null
    private val cancelWatchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** H16-04: pending live-instruction decision/replacement coroutines revoked by clear/stop. */
    private val liveDecisionJobs = LinkedHashSet<Job>()
    @Volatile
    private var stopping = false
    @Volatile
    private var utteranceCancelling = false
    @Volatile
    private var liveSessionActive = false
    @Volatile
    private var liveInputPaused = false
    /** M17-05 test hook: runs inside notification stop before live teardown/cancel. */
    @Volatile
    internal var beforeStopLiveByNotificationHook: (() -> Unit)? = null
    /** M18-03 test hook: runs after freezing the UI stop target/stop line, before cancel. */
    @Volatile
    internal var beforeUiStopCancelHook: (() -> Unit)? = null
    private val lines = mutableListOf<VoiceLine>()

    private fun trackLiveDecisionJob(block: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                val self = coroutineContext[Job]
                synchronized(liveDecisionJobs) { liveDecisionJobs.remove(self) }
            }
        }
        synchronized(liveDecisionJobs) { liveDecisionJobs += job }
        job.start()
    }

    private fun cancelLiveDecisionJobs() {
        val jobs = synchronized(liveDecisionJobs) {
            liveDecisionJobs.toList().also { liveDecisionJobs.clear() }
        }
        jobs.forEach { runCatching { it.cancel() } }
    }

    private val _state = MutableStateFlow(VoiceUiState())
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun selectedEngineId(): String =
        if (settingsStore.state.value.voiceEngine == "system") "system" else "offline"

    fun recognitionAvailable(): Boolean = when (selectedEngineId()) {
        "system" -> SystemSpeechEngine.isSystemAvailable(appContext)
        else -> speechModelManager.isReady()
    }

    fun startDictation(): Boolean {
        if (_state.value.mode == VoiceMode.CONFIRM) stopConfirmationVoice()
        if (_state.value.mode == VoiceMode.DICTATION) stopDictation()
        // H1: dictation owns the shared microphone reservation (realtime / phone live / web live).
        val admission = liveAdmission.tryAcquire(LiveSessionReservation.Kind.DICTATION) {
            LiveEntryPolicy.conflictForDictation(
                realtimeActive = realtimeActive(),
                webLiveActive = webLiveActive(),
                phoneLive = _state.value.mode == VoiceMode.LIVE,
            )
        }
        if (admission is LiveSessionAdmission.Result.Rejected) {
            _state.value = _state.value.copy(error = admission.message)
            return false
        }
        val lease = (admission as LiveSessionAdmission.Result.Acquired).lease
        if (!preflight()) {
            liveReservation.release(lease)
            return false
        }
        dictationLease = lease
        stopping = false
        utteranceCancelling = false
        _state.value = _state.value.copy(
            mode = VoiceMode.DICTATION,
            listening = false,
            statusLabel = "正在听写…",
            partial = "",
            error = null,
            ended = false,
            dictationText = null,
        )
        val started = startListeningInternal(live = false)
        if (!started) {
            releaseDictationLease()
            _state.value = _state.value.copy(mode = VoiceMode.IDLE, listening = false, statusLabel = "", partial = "")
        }
        return started
    }

    fun stopDictation() {
        finishDictation(text = null, statusLabel = "")
    }

    /**
     * Single idempotent terminal path for every one-shot dictation outcome (normal final, empty
     * final, error, cancel, stop) so DICTATION reservation/engine can never stay stranded (M18).
     */
    private fun finishDictation(text: String?, statusLabel: String, error: String? = null) {
        stopping = true
        utteranceCancelling = false
        restartJob?.cancel()
        restartJob = null
        runCatching { engine?.stop() }
        releaseEngine()
        releaseDictationLease()
        _state.value = _state.value.copy(
            mode = VoiceMode.IDLE,
            listening = false,
            statusLabel = statusLabel,
            partial = "",
            error = error,
            dictationText = text,
        )
    }

    private fun releaseLiveLease() {
        liveLease?.let { liveReservation.release(it) }
        liveLease = null
    }

    private fun releaseDictationLease() {
        dictationLease?.let { liveReservation.release(it) }
        dictationLease = null
    }

    /** One-shot confirmation answer (approve/deny phrases) while a confirmation dialog is pending. */
    fun startConfirmationVoice(): Boolean {
        val manager = confirmationManager
        if (manager == null || !manager.hasPending()) return false
        if (realtimeActive()) {
            _state.value = _state.value.copy(confirmationMessage = "Gemini 实时会话正在使用麦克风，请在悬浮窗上确认")
            return false
        }
        if (_state.value.mode == VoiceMode.LIVE) {
            _state.value = _state.value.copy(confirmationMessage = "实时指令正在聆听，请直接说「允许」或「拒绝」")
            return false
        }
        // Already listening for a specific request: keep its captured instance id (a later request
        // must not inherit the still-running listener's phrase, B4).
        if (_state.value.mode == VoiceMode.CONFIRM && _state.value.confirmationListening) return true
        if (_state.value.mode == VoiceMode.DICTATION) stopDictation()
        if (_state.value.mode == VoiceMode.CONFIRM) stopConfirmationVoice()
        val pendingSnapshot = manager.pending.value
        confirmationBinding.beginConfirm(VoiceConfirmationBinding.of(pendingSnapshot))
        if (!preflight()) {
            confirmationBinding.clearConfirm()
            val message = _state.value.error ?: "语音识别不可用，请直接输入「允许」或「拒绝」"
            _state.value = _state.value.copy(error = null, confirmationMessage = message)
            return false
        }
        stopping = false
        utteranceCancelling = false
        restartJob?.cancel()
        restartJob = null
        _state.value = _state.value.copy(
            mode = VoiceMode.CONFIRM,
            listening = false,
            statusLabel = "正在聆听确认…",
            partial = "",
            error = null,
            ended = false,
            confirmationListening = true,
            confirmationPartial = "",
            confirmationMessage = null,
        )
        val started = startListeningInternal(live = false)
        if (!started) {
            val message = _state.value.error ?: "无法启动语音确认"
            confirmationBinding.clearConfirm()
            stopping = true
            releaseEngine()
            _state.value = _state.value.copy(
                mode = VoiceMode.IDLE,
                listening = false,
                statusLabel = "",
                partial = "",
                error = null,
                confirmationListening = false,
                confirmationPartial = "",
                confirmationMessage = message,
            )
        }
        return started
    }

    fun clearConfirmationMessage() {
        if (_state.value.confirmationMessage != null) {
            _state.value = _state.value.copy(confirmationMessage = null)
        }
    }

    fun stopConfirmationVoice() {
        if (_state.value.mode != VoiceMode.CONFIRM && !_state.value.confirmationListening) return
        stopping = true
        utteranceCancelling = false
        restartJob?.cancel()
        restartJob = null
        engine?.stop()
        releaseEngine()
        confirmationBinding.clearConfirm()
        _state.value = _state.value.copy(
            mode = VoiceMode.IDLE,
            listening = false,
            statusLabel = "",
            partial = "",
            confirmationListening = false,
            confirmationPartial = "",
        )
    }

    fun startLive(): Boolean {
        if (_state.value.mode == VoiceMode.CONFIRM) stopConfirmationVoice()
        // H1: atomic reservation shared with Gemini Live and web live (audio ownership included).
        val admission = liveAdmission.tryAcquire(LiveSessionReservation.Kind.PHONE_LIVE) {
            LiveEntryPolicy.conflictForPhoneLive(realtimeActive(), webLiveActive())
        }
        if (admission is LiveSessionAdmission.Result.Rejected) {
            _state.value = _state.value.copy(error = admission.message)
            return false
        }
        val lease = (admission as LiveSessionAdmission.Result.Acquired).lease
        if (!preflight()) {
            liveReservation.release(lease)
            return false
        }
        val sessionId = try {
            liveSessionTracker?.begin(LiveSessionTracker.SOURCE_PHONE)
        } catch (error: Exception) {
            liveReservation.release(lease)
            _state.value = _state.value.copy(
                error = error.message?.takeIf { it.isNotBlank() } ?: "无法开启实时指令",
            )
            return false
        }
        if (liveSessionTracker != null && sessionId == null) {
            liveReservation.release(lease)
            _state.value = _state.value.copy(error = "已有实时会话正在运行，请先停止后再开启")
            return false
        }
        liveLease = lease
        lines.clear()
        liveSessionToken++
        liveSessionActive = true
        liveInputPaused = false
        confirmationBinding.clearLive()
        stopping = false
        utteranceCancelling = false
        _state.value = VoiceUiState(
            mode = VoiceMode.LIVE,
            listening = false,
            statusLabel = "正在聆听",
            lines = emptyList(),
        )
        VoiceForegroundService.start(appContext, "正在聆听")
        val started = startListeningInternal(live = true)
        if (!started) {
            liveSessionActive = false
            confirmationBinding.clearLive()
            releaseLiveLease()
            VoiceForegroundService.stop(appContext)
            liveSessionTracker?.finish("voice_start_failed", cancelled = true)
            _state.value = _state.value.copy(mode = VoiceMode.IDLE, listening = false, statusLabel = "")
        }
        return started
    }

    /** UI close button and VoiceForegroundService ACTION_STOP: exiting live voice also cancels the live voice task. */
    fun stopLiveByUser(): RecordedSegment? = stopLive("voice_exit", cancelTask = true)

    /** Injects a typed command from the floating overlay as a final live utterance. */
    fun submitTypedLiveText(text: String): Boolean {
        if (_state.value.mode != VoiceMode.LIVE) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        liveInputPaused = false
        _state.value = _state.value.copy(typingPaused = false)
        handleFinal(trimmed)
        return true
    }

    /** Stops microphone recognition while the user types in the floating bar. */
    fun pauseLiveInputForTyping(): Boolean {
        if (_state.value.mode != VoiceMode.LIVE || !liveSessionActive) return false
        if (liveInputPaused) return true
        liveInputPaused = true
        sessionGeneration++
        restartJob?.cancel()
        restartJob = null
        runCatching { engine?.stop() }
        releaseEngine()
        confirmationBinding.clearLive()
        _state.value = _state.value.copy(listening = false, partial = "", typingPaused = true)
        VoiceForegroundService.update(appContext, "语音已暂停 · 正在输入指令")
        return true
    }

    fun resumeLiveInputAfterTyping() {
        if (!liveInputPaused) return
        liveInputPaused = false
        if (_state.value.typingPaused) {
            _state.value = _state.value.copy(typingPaused = false)
        }
        if (liveSessionActive && _state.value.mode == VoiceMode.LIVE && !stopping) {
            VoiceForegroundService.update(appContext, liveStatusLabel())
            restartJob?.cancel()
            restartJob = scope.launch {
                delay(120)
                if (liveSessionActive && !liveInputPaused && !stopping && _state.value.mode == VoiceMode.LIVE) {
                    startListeningInternal(live = true)
                }
            }
        }
    }

    /**
     * H14-03 residual: clear-all-data drops old-generation live/dictation transcript and UI state,
     * releases the microphone/foreground service and invalidates late engine callbacks without
     * saving a segment or live session for the cleared generation.
     */
    fun resetAfterDataCleared() {
        cancelWatchJob?.cancel()
        cancelWatchJob = null
        sessionGeneration++
        liveSessionToken++
        liveSessionActive = false
        liveInputPaused = false
        stopping = true
        utteranceCancelling = false
        confirmationBinding.clearLive()
        confirmationBinding.clearConfirm()
        cancelLiveDecisionJobs()
        releaseLiveLease()
        releaseDictationLease()
        restartJob?.cancel()
        restartJob = null
        engine?.stop()
        releaseEngine()
        VoiceForegroundService.stop(appContext)
        synchronized(lines) { lines.clear() }
        _state.value = VoiceUiState(statusLabel = "数据已清除")
    }

    /** Notification action calls this with voice_stop so the trace records the right cancel source. */
    fun stopLiveByNotification(cancelTask: Boolean = true) {
        beforeStopLiveByNotificationHook?.let { runCatching { it() } }
        val saved = stopLive("voice_stop", cancelTask = cancelTask)
        if (saved != null) {
            mainHandler.post {
                Toast.makeText(appContext, "已保存片段：${saved.title}（${saved.actions.size} 步）", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun stopRecordingIfActive(): RecordedSegment? =
        if (recordingController?.state?.value?.active == true) recordingController.stop() else null

    private fun stopLive(reason: String, cancelTask: Boolean): RecordedSegment? {
        if (_state.value.mode != VoiceMode.LIVE && !liveSessionActive) return null
        liveInputPaused = false
        // M18-03: freeze the voice-owned target before teardown; never re-select a successor later.
        val frozenVoiceTaskId = if (cancelTask) {
            taskEngine.current.value
                ?.takeIf { it.isActive && it.source == dev.droidcue.app.data.TaskSource.VOICE }
                ?.id
        } else {
            null
        }
        liveSessionToken++
        liveSessionActive = false
        liveInputPaused = false
        _state.value = _state.value.copy(typingPaused = false)
        confirmationBinding.clearLive()
        cancelLiveDecisionJobs()
        releaseLiveLease()
        stopping = true
        utteranceCancelling = false
        restartJob?.cancel()
        restartJob = null
        engine?.stop()
        releaseEngine()
        VoiceForegroundService.stop(appContext)
        var cancelReceipt: TaskCancelReceipt? = null
        if (cancelTask && frozenVoiceTaskId != null) {
            // M16-06/M17-05/M18-03: bind cancellation to the exact frozen instance id.
            cancelReceipt = taskEngine.cancelLocalTaskByIdWithReceipt(frozenVoiceTaskId, reason)
        }
        val cancelledActive = cancelReceipt?.let { it.accepted || it.status == TaskCancelStatus.CANCELLED } == true
        val cancelFailed = cancelReceipt?.persistenceFailed == true
        val saved = stopRecordingIfActive()
        liveSessionTracker?.finish(
            cancelReason = if (cancelledActive || cancelFailed) reason else null,
            cancelled = cancelledActive,
        )
        _state.value = _state.value.copy(
            mode = VoiceMode.IDLE,
            listening = false,
            statusLabel = if (cancelFailed) "终止任务未持久化，可重试" else "已结束实时指令",
            partial = "",
            lastCancelReceipt = cancelReceipt,
            error = if (cancelFailed) {
                cancelReceipt?.message?.takeIf { it.isNotBlank() } ?: "取消尚未持久化，可重试"
            } else {
                _state.value.error
            },
            cancelState = when (cancelReceipt?.status) {
                TaskCancelStatus.PERSISTENCE_PENDING -> "persistence_pending"
                TaskCancelStatus.REQUESTED -> "requested"
                TaskCancelStatus.CANCELLED -> "cancelled"
                else -> null
            },
            cancelMessage = cancelReceipt?.let { r ->
                if (r.persistenceFailed) r.message?.takeIf { it.isNotBlank() } ?: "取消尚未持久化，可重试"
                else null
            },
        )
        return saved
    }

    /** Big red stop button on the live-voice screen: cancels the current voice task but keeps the live session. */
    fun stopTaskFromUi(source: String = "app_stop") {
        val active = taskEngine.current.value
        val retrying = _state.value.cancelState == "persistence_pending"
        if ((active == null || !active.isActive) && !retrying) return
        // M16-06/M17-05/M18-03: freeze one exact target at entry; retry binds to the failed task,
        // otherwise bind to the active instance (never null/omitted re-selection).
        val targetId = if (retrying) {
            _state.value.lastCancelReceipt?.taskId?.takeIf { it.isNotBlank() }
        } else {
            active?.takeIf { it.isActive }?.id
        } ?: return
        taskEngine.recordVoiceStopLine("终止操作", expectedTaskId = targetId)
        synchronized(lines) { lines += VoiceLine("终止操作", "stop") }
        beforeUiStopCancelHook?.let { runCatching { it() } }
        // M16-06: structured receipt distinguishes requested/persistence-pending/cancelled.
        val receipt = taskEngine.cancelLocalTaskByIdWithReceipt(targetId, source)
        applyCancelReceiptToUi(receipt, source)
    }

    private fun applyCancelReceiptToUi(receipt: TaskCancelReceipt, source: String) {
        when (receipt.status) {
            TaskCancelStatus.PERSISTENCE_PENDING -> {
                _state.value = _state.value.copy(
                    partial = "",
                    ended = false,
                    statusLabel = "取消尚未持久化 · 可重试",
                    error = null,
                    cancelState = "persistence_pending",
                    cancelMessage = receipt.message?.takeIf { it.isNotBlank() } ?: "取消持久化失败，可重试",
                    lines = snapshotLines(),
                    lastCancelReceipt = receipt,
                )
            }
            TaskCancelStatus.REQUESTED -> {
                _state.value = _state.value.copy(
                    partial = "",
                    ended = false,
                    statusLabel = "已请求终止，正在取消",
                    error = null,
                    cancelState = "requested",
                    cancelMessage = receipt.message?.takeIf { it.isNotBlank() } ?: "正在终止…",
                    lines = snapshotLines(),
                    lastCancelReceipt = receipt,
                )
                // M18-04: production path automatically watches the bound task until its real
                // terminal/failure state arrives (no manual second UI refresh required).
                scheduleCancelTerminalWatch(receipt.internalTaskId ?: receipt.taskId)
            }
            TaskCancelStatus.CANCELLED -> {
                _state.value = _state.value.copy(
                    partial = "",
                    ended = true,
                    statusLabel = "已终止 · 可继续说新指令",
                    error = null,
                    cancelState = "cancelled",
                    cancelMessage = null,
                    lines = snapshotLines(),
                    lastCancelReceipt = receipt,
                )
            }
            TaskCancelStatus.NOT_FOUND -> {
                val detail = receipt.message?.takeIf { it.isNotBlank() }
                _state.value = _state.value.copy(
                    partial = "",
                    statusLabel = if (detail != null) detail else _state.value.statusLabel,
                    cancelState = _state.value.cancelState,
                    lines = snapshotLines(),
                    lastCancelReceipt = receipt,
                )
            }
        }
    }

    fun consumeDictation(): String? {
        val text = _state.value.dictationText
        if (text != null) _state.value = _state.value.copy(dictationText = null)
        return text
    }

    fun clearError() {
        if (_state.value.error != null) _state.value = _state.value.copy(error = null)
    }

    private fun preflight(): Boolean {
        if (!hasMicPermission()) {
            _state.value = _state.value.copy(error = "未授予麦克风权限，请在设置中允许录音后重试")
            return false
        }
        if (selectedEngineId() == "offline") {
            if (!speechModelManager.isReady()) {
                _state.value = _state.value.copy(error = SherpaVoiceEngine.MODEL_NOT_READY_MESSAGE)
                return false
            }
        } else if (!SystemSpeechEngine.isSystemAvailable(appContext)) {
            _state.value = _state.value.copy(error = "设备不支持语音识别（未安装语音服务），请改用文字输入")
            return false
        }
        return true
    }

    private fun ensureEngine(): VoiceEngine {
        val id = selectedEngineId()
        val existing = engine
        if (existing != null && engineId == id) return existing
        existing?.release()
        val generation = ++sessionGeneration
        val listener = object : VoiceEngineListener {
            override fun onPartial(text: String) {
                if (generation == sessionGeneration) handlePartial(text)
            }

            override fun onFinal(text: String) {
                if (generation == sessionGeneration) handleFinal(text)
            }

            override fun onError(message: String) {
                if (generation == sessionGeneration) handleEngineError(message)
            }

            override fun onListening(listening: Boolean) {
                if (generation == sessionGeneration) handleListening(listening)
            }
            override fun onStatus(status: String) {
                if (generation == sessionGeneration) handleStatus(status)
            }
            override fun onSpeechStart() {
                if (generation == sessionGeneration) handleSpeechStart()
            }
            override fun onUtteranceAbandoned() {
                if (generation == sessionGeneration) handleUtteranceAbandoned()
            }
        }
        val created = if (id == "system") {
            SystemSpeechEngine(appContext, settingsStore, listener)
        } else {
            SherpaVoiceEngine(appContext, speechModelManager, listener)
        }
        engine = created
        engineId = id
        return created
    }

    private fun releaseEngine() {
        engine?.release()
        engine = null
        engineId = null
    }

    private fun startListeningInternal(live: Boolean): Boolean {
        return runCatching {
            stopping = false
            utteranceCancelling = false
            restartJob?.cancel()
            val e = ensureEngine()
            // H20: binding now happens on a real speech-start event (System onBeginningOfSpeech /
            // offline VAD SpeechStarted), never before startListening/onReadyForSpeech.
            e.start(live)
            _state.value.error == null
        }.getOrElse { e ->
            _state.value = _state.value.copy(error = "无法启动语音识别：${e.message ?: "未知错误"}", listening = false)
            releaseEngine()
            false
        }
    }

    private fun liveStatusLabel(): String {
        val active = taskEngine.current.value
        return when {
            active != null && active.isActive && active.paused -> TaskEngine.PAUSED_PROGRESS
            active != null && active.isActive -> "正在执行"
            _state.value.ended -> "已终止 · 可继续说新指令"
            else -> "正在聆听"
        }
    }

    private fun scheduleLiveRestart(delayMs: Long = 260) {
        if (!liveSessionActive || stopping) return
        restartJob?.cancel()
        if (engineId == "offline") {
            // Offline engine keeps listening continuously; reset only the current utterance buffer.
            engine?.cancelUtterance()
            if (liveSessionActive && _state.value.mode == VoiceMode.LIVE) {
                _state.value = _state.value.copy(listening = true)
            }
            return
        }
        restartJob = scope.launch {
            delay(delayMs)
            if (liveSessionActive && !stopping && _state.value.mode == VoiceMode.LIVE) {
                startListeningInternal(live = true)
            }
        }
    }

    private fun handleListening(listening: Boolean) {
        val mode = _state.value.mode
        if (mode == VoiceMode.IDLE) return
        if (mode == VoiceMode.LIVE && liveInputPaused) return
        if (mode == VoiceMode.CONFIRM) {
            _state.value = _state.value.copy(listening = listening, confirmationListening = listening)
            return
        }
        if (listening) {
            if (mode == VoiceMode.LIVE) {
                _state.value = _state.value.copy(listening = true, statusLabel = liveStatusLabel())
            } else {
                _state.value = _state.value.copy(listening = true)
            }
        } else {
            _state.value = _state.value.copy(listening = false)
        }
    }

    /** Real utterance start boundary: capture the pending confirmation once per utterance. */
    private fun handleSpeechStart() {
        if (_state.value.mode != VoiceMode.LIVE || !liveSessionActive || liveInputPaused) return
        confirmationBinding.beginLiveUtterance(
            VoiceConfirmationBinding.of(confirmationManager?.pending?.value),
        )
    }

    /** Recognizer restart / abandoned utterance: drop the old binding so next speech binds fresh. */
    private fun handleUtteranceAbandoned() {
        if (_state.value.mode == VoiceMode.LIVE) {
            confirmationBinding.clearLive()
        }
    }

    private fun handleStatus(status: String) {
        if (_state.value.mode == VoiceMode.IDLE) return
        _state.value = _state.value.copy(statusLabel = status)
    }

    private fun handleEngineError(message: String) {
        when (_state.value.mode) {
            VoiceMode.LIVE -> {
                if (!liveSessionActive) return
                _state.value = _state.value.copy(error = message, listening = false)
                stopLiveInternalOnly()
            }
            VoiceMode.DICTATION -> {
                finishDictation(text = null, statusLabel = "", error = message)
            }
            VoiceMode.CONFIRM -> {
                stopping = true
                utteranceCancelling = false
                restartJob?.cancel()
                restartJob = null
                engine?.stop()
                releaseEngine()
                confirmationBinding.clearConfirm()
                _state.value = _state.value.copy(
                    mode = VoiceMode.IDLE,
                    listening = false,
                    statusLabel = "",
                    partial = "",
                    confirmationListening = false,
                    confirmationPartial = "",
                    confirmationMessage = message,
                )
            }
            VoiceMode.IDLE -> Unit
        }
    }

    private fun handlePartial(text: String) {
        if (_state.value.mode == VoiceMode.IDLE) return
        if (_state.value.mode == VoiceMode.LIVE && liveInputPaused) return
        if (utteranceCancelling) {
            if (text.isEmpty()) {
                utteranceCancelling = false
                _state.value = _state.value.copy(partial = "")
            }
            return
        }
        val mode = _state.value.mode
        if (mode == VoiceMode.CONFIRM) {
            // Partials never re-bind: the instance captured when startConfirmationVoice began stays
            // authoritative, and a missing capture must fail rather than adopt a later request.
            confirmationBinding.onConfirmPartial()
            _state.value = _state.value.copy(partial = text, confirmationPartial = text)
            return
        }
        if (mode == VoiceMode.LIVE) {
            if (text.isNotEmpty()) {
                // Continuous offline engines emit no listening-start hook; bind on the first partial
                // of the utterance. Already-bound utterances keep their original capture.
                confirmationBinding.onLivePartial(
                    VoiceConfirmationBinding.of(confirmationManager?.pending?.value),
                )
            }
            if (VoiceCommandRouter.matchCancel(text, isFinal = false)) {
                triggerStopCommand(text)
                return
            }
        }
        _state.value = _state.value.copy(partial = text)
    }

    /** M17-05 test seam: prepares an active LIVE session state without microphone/engine IO. */
    internal fun prepareLiveSessionForTest() {
        liveSessionToken++
        liveSessionActive = true
        stopping = false
        utteranceCancelling = false
        _state.value = VoiceUiState(
            mode = VoiceMode.LIVE,
            listening = false,
            statusLabel = "正在聆听",
        )
    }

    internal fun handleFinal(text: String) {
        if (_state.value.mode == VoiceMode.LIVE && liveInputPaused) return
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            when (_state.value.mode) {
                VoiceMode.LIVE -> {
                    confirmationBinding.clearLive()
                    scheduleLiveRestart()
                }
                VoiceMode.DICTATION -> {
                    // Every dictation terminal state releases the dictation reservation (M18).
                    finishDictation(text = null, statusLabel = "", error = "没有听清，请再试一次")
                }
                VoiceMode.CONFIRM -> {
                    confirmationBinding.consumeConfirmFinal()
                    confirmationBinding.clearConfirm()
                    stopping = true
                    utteranceCancelling = false
                    restartJob?.cancel()
                    restartJob = null
                    runCatching { engine?.stop() }
                    releaseEngine()
                    _state.value = _state.value.copy(
                        mode = VoiceMode.IDLE,
                        listening = false,
                        partial = "",
                        statusLabel = "",
                        confirmationListening = false,
                        confirmationPartial = "",
                        confirmationMessage = "没听清，请说「允许」或「拒绝」，或直接输入",
                    )
                }
                VoiceMode.IDLE -> Unit
            }
            return
        }
        when (_state.value.mode) {
            VoiceMode.CONFIRM -> {
                val pending = confirmationManager?.hasPending() == true
                val action = if (pending) ConfirmationPhraseRouter.match(trimmed) else null
                val binding = confirmationBinding.consumeConfirmFinal()
                val instanceId = binding?.instanceId
                val requestId = binding?.requestId
                val sessionId = binding?.sessionId
                stopping = true
                utteranceCancelling = false
                restartJob?.cancel()
                restartJob = null
                engine?.stop()
                releaseEngine()
                val message = when {
                    !pending -> "确认已结束"
                    action == ConfirmationPhraseAction.APPROVE ->
                        if (confirmationManager?.approve(ConfirmationChannel.PHONE_VOICE, instanceId, requestId, sessionId) == true) {
                            "已语音允许确认"
                        } else {
                            "确认已变化或已结束，未执行"
                        }
                    action == ConfirmationPhraseAction.DENY ->
                        if (confirmationManager?.deny(ConfirmationChannel.PHONE_VOICE, instanceId, requestId, sessionId) == true) {
                            "已语音拒绝确认"
                        } else {
                            "确认已变化或已结束"
                        }
                    else -> "没听清，请说「允许」或「拒绝」，或直接输入"
                }
                _state.value = _state.value.copy(
                    mode = VoiceMode.IDLE,
                    listening = false,
                    partial = "",
                    statusLabel = "",
                    confirmationListening = false,
                    confirmationPartial = "",
                    confirmationMessage = message,
                )
            }
            VoiceMode.DICTATION -> {
                finishDictation(text = trimmed, statusLabel = "听写完成")
            }
            VoiceMode.LIVE -> {
                // Consume the utterance-start binding; the current pending confirmation is never
                // consulted for identity when resolving the final phrase.
                val captured = confirmationBinding.consumeLiveFinal()
                val cm = confirmationManager
                if (captured != null && (cm == null || !cm.hasPending())) {
                    // H12: an utterance bound to a confirmation instance must never fall through
                    // into ordinary instruction handling after that confirmation disappeared.
                    when {
                        VoiceCommandRouter.matchCancel(trimmed, isFinal = true) -> triggerStopCommand(trimmed)
                        VoiceCommandRouter.matchPause(trimmed, isFinal = true) -> {
                            if (!pauseActiveForVoice(trimmed, pendingConfirmation = true)) {
                                _state.value = _state.value.copy(
                                    partial = "",
                                    statusLabel = "确认已变化，未执行；请重新说「允许」或「拒绝」",
                                    lines = snapshotLines(),
                                    listening = false,
                                )
                                scheduleLiveRestart()
                            }
                        }
                        else -> {
                            _state.value = _state.value.copy(
                                partial = "",
                                statusLabel = "确认已变化，未执行；请重新说「允许」或「拒绝」",
                                lines = snapshotLines(),
                                listening = false,
                            )
                            scheduleLiveRestart()
                        }
                    }
                    return
                }
                if (cm != null && cm.hasPending()) {
                    when (VoiceCommandRouter.classify(trimmed, isFinal = true)) {
                        VoiceCommandRouter.ControlCommand.CANCEL -> triggerStopCommand(trimmed)
                        VoiceCommandRouter.ControlCommand.PAUSE -> {
                            if (!pauseActiveForVoice(trimmed, pendingConfirmation = true)) {
                                _state.value = _state.value.copy(
                                    partial = "",
                                    statusLabel = "当前没有可暂停的任务",
                                    lines = snapshotLines(),
                                    listening = false,
                                )
                                scheduleLiveRestart()
                            }
                        }
                        VoiceCommandRouter.ControlCommand.RESUME -> {
                            val active = taskEngine.current.value
                            if (active != null && active.isActive && active.paused) {
                                // Paused + "继续" resumes the task; it must NOT auto-approve the dialog.
                                if (!resumeActiveForVoice(trimmed, pendingConfirmation = true)) {
                                    _state.value = _state.value.copy(
                                        partial = "",
                                        statusLabel = "恢复失败，请再试一次",
                                        lines = snapshotLines(),
                                        listening = false,
                                    )
                                    scheduleLiveRestart()
                                }
                            } else {
                                resolveLiveConfirmationPhrase(cm, trimmed, captured)
                            }
                        }
                        VoiceCommandRouter.ControlCommand.NONE ->
                            resolveLiveConfirmationPhrase(cm, trimmed, captured)
                    }
                    return
                }
                val control = VoiceCommandRouter.classify(trimmed, isFinal = true)
                if (control == VoiceCommandRouter.ControlCommand.CANCEL) {
                    triggerStopCommand(trimmed)
                } else if (control == VoiceCommandRouter.ControlCommand.PAUSE &&
                    taskEngine.current.value?.takeIf { it.isActive } == null
                ) {
                    // Pause word without an active task: acknowledge and never start a "暂停" task.
                    _state.value = _state.value.copy(
                        partial = "",
                        statusLabel = "当前没有正在执行的任务，无需暂停",
                        error = null,
                        lines = snapshotLines(),
                        listening = false,
                    )
                    scheduleLiveRestart()
                    return
                } else if (control == VoiceCommandRouter.ControlCommand.PAUSE) {
                    // Pause synchronously BEFORE the live decision mutex: a blocked classifier or
                    // in-flight routeActive can never dispatch further actions after "停下/等等".
                    if (!pauseActiveForVoice(trimmed)) {
                        _state.value = _state.value.copy(
                            partial = "",
                            listening = false,
                            statusLabel = "当前任务已结束，无法暂停",
                            error = null,
                            lines = snapshotLines(),
                        )
                        scheduleLiveRestart()
                    }
                    return
                } else if (control == VoiceCommandRouter.ControlCommand.RESUME &&
                    taskEngine.current.value?.let { it.isActive && it.paused } == true
                ) {
                    if (!resumeActiveForVoice(trimmed)) {
                        _state.value = _state.value.copy(
                            partial = "",
                            listening = false,
                            statusLabel = "恢复失败，请再试一次",
                            error = null,
                            lines = snapshotLines(),
                        )
                        scheduleLiveRestart()
                    }
                    return
                } else {
                    val active = taskEngine.current.value
                    if (active != null && active.isActive) {
                        val token = liveSessionToken
                        val entryEpoch = taskEngine.currentDataEpoch()
                        val lineIndex = synchronized(lines) {
                            lines += VoiceLine(trimmed, "instruction")
                            lines.lastIndex
                        }
                        _state.value = _state.value.copy(
                            partial = "",
                            ended = false,
                            statusLabel = "正在判断指令…",
                            error = null,
                            lines = snapshotLines(),
                            listening = false,
                        )
                        scheduleLiveRestart()
                        trackLiveDecisionJob {
                            liveDecisionMutex.withLock {
                                fun liveGuardReason(): String? = when {
                                    token != liveSessionToken || !liveSessionActive ||
                                        _state.value.mode != VoiceMode.LIVE -> "live_session_revoked"
                                    entryEpoch != taskEngine.currentDataEpoch() -> "data_cleared"
                                    else -> null
                                }
                                if (liveGuardReason() != null) {
                                    return@withLock
                                }
                                val result = runCatching {
                                    liveRouter.routeActive(
                                        active = active,
                                        text = trimmed,
                                        source = TaskSource.VOICE,
                                        voiceLine = VoiceLine(trimmed, "instruction"),
                                        sessionId = liveSessionTracker?.currentSessionId(),
                                        shouldContinue = { liveGuardReason() == null },
                                    )
                                }.getOrElse { error ->
                                    LiveRouteResult.Error(error.message?.takeIf { it.isNotBlank() } ?: "指令判断失败")
                                }
                                if (liveGuardReason() != null) {
                                    return@withLock
                                }
                                when (result) {
                                    is LiveRouteResult.Appended -> {
                                        synchronized(lines) {
                                            if (lineIndex in lines.indices) {
                                                lines[lineIndex] = lines[lineIndex].copy(kind = "append")
                                            }
                                        }
                                        val appendLabel = dev.droidcue.app.context.ContextIntentLabels.fromReason(result.reason)
                                            ?: "继续当前任务"
                                        _state.value = _state.value.copy(
                                            statusLabel = if (result.reason == "queued_workflow") {
                                                "已排队 · 自动化结束后执行"
                                            } else {
                                                "正在执行 · $appendLabel"
                                            },
                                            error = null,
                                            lines = snapshotLines(),
                                            cancelState = null,
                                            cancelMessage = null,
                                            lastCancelReceipt = null,
                                            ended = false,
                                        )
                                    }
                                    is LiveRouteResult.Replaced -> {
                                        _state.value = _state.value.copy(
                                            statusLabel = "已切换新任务",
                                            error = null,
                                            lines = snapshotLines(),
                                            cancelState = null,
                                            cancelMessage = null,
                                            lastCancelReceipt = null,
                                            ended = false,
                                        )
                                    }
                                    is LiveRouteResult.Started -> {
                                        val startedLabel = dev.droidcue.app.context.ContextIntentLabels.fromReason(result.reason)
                                        _state.value = _state.value.copy(
                                            statusLabel = if (startedLabel != null) "正在执行 · $startedLabel" else "正在执行",
                                            error = null,
                                            lines = snapshotLines(),
                                            cancelState = null,
                                            cancelMessage = null,
                                            lastCancelReceipt = null,
                                            ended = false,
                                        )
                                    }
                                    is LiveRouteResult.Paused -> {
                                        synchronized(lines) {
                                            if (lineIndex in lines.indices) {
                                                lines[lineIndex] = lines[lineIndex].copy(kind = "pause")
                                            }
                                        }
                                        _state.value = _state.value.copy(
                                            statusLabel = TaskEngine.PAUSED_PROGRESS,
                                            error = null,
                                            lines = snapshotLines(),
                                            cancelState = null,
                                            cancelMessage = null,
                                            lastCancelReceipt = null,
                                            ended = false,
                                        )
                                    }
                                    is LiveRouteResult.Resumed -> {
                                        synchronized(lines) {
                                            if (lineIndex in lines.indices) {
                                                lines[lineIndex] = lines[lineIndex].copy(kind = "resume")
                                            }
                                        }
                                        _state.value = _state.value.copy(
                                            statusLabel = "正在执行",
                                            error = null,
                                            lines = snapshotLines(),
                                            cancelState = null,
                                            cancelMessage = null,
                                            lastCancelReceipt = null,
                                            ended = false,
                                        )
                                    }
                                    is LiveRouteResult.Stopped -> {
                                        synchronized(lines) {
                                            if (lineIndex in lines.indices) {
                                                lines[lineIndex] = lines[lineIndex].copy(kind = "stop")
                                            }
                                        }
                                        _state.value = _state.value.copy(
                                            statusLabel = "已终止 · 可继续说新指令",
                                            error = null,
                                            lines = snapshotLines(),
                                            ended = true,
                                        )
                                    }
                                    is LiveRouteResult.Busy -> {
                                        _state.value = _state.value.copy(
                                            error = result.message,
                                            statusLabel = "",
                                            lines = snapshotLines(),
                                        )
                                    }
                                    is LiveRouteResult.Error -> {
                                        _state.value = _state.value.copy(
                                            error = result.message,
                                            statusLabel = "",
                                            lines = snapshotLines(),
                                        )
                                    }
                                    LiveRouteResult.Cancelled -> Unit
                                }
                            }
                        }
                        return
                    }
                    val line = VoiceLine(trimmed, "instruction")
                    synchronized(lines) { lines += line }
                    val token = liveSessionToken
                    val entryEpoch = taskEngine.currentDataEpoch()
                    fun liveGuardReason(): String? = when {
                        token != liveSessionToken || !liveSessionActive ||
                            _state.value.mode != VoiceMode.LIVE -> "live_session_revoked"
                        entryEpoch != taskEngine.currentDataEpoch() -> "data_cleared"
                        else -> null
                    }
                    val resolver = contextResolver
                    val liveSessionId = liveSessionTracker?.currentSessionId()
                    val syncResolution = resolver?.resolveIdleSync(trimmed, sessionId = liveSessionId)
                    if (syncResolution is ContextIdleResult.NeedsClassifier && resolver != null) {
                        // T3 ambiguous follow-up with valid context: one tiny classifier call guarded by
                        // the same live-session token/data-epoch guards as active live decisions.
                        _state.value = _state.value.copy(
                            partial = "",
                            ended = false,
                            statusLabel = "正在判断指令…",
                            error = null,
                            lines = snapshotLines(),
                            listening = false,
                        )
                        scheduleLiveRestart()
                        trackLiveDecisionJob {
                            liveDecisionMutex.withLock {
                                if (liveGuardReason() != null) return@withLock
                                val decision = runCatching {
                                    resolver.resolveIdle(
                                        trimmed,
                                        sessionId = liveSessionId,
                                        shouldContinue = { liveGuardReason() == null },
                                    )
                                }.getOrNull()
                                if (liveGuardReason() != null) return@withLock
                                if (decision == null) return@withLock
                                if (decision.kind == ContextRouteKind.REJECTED) {
                                    _state.value = _state.value.copy(
                                        partial = "",
                                        error = decision.errorMessage ?: "指令无法执行",
                                        statusLabel = "",
                                        lines = snapshotLines(),
                                        listening = false,
                                    )
                                    return@withLock
                                }
                                val submit = taskEngine.submitVoice(
                                    trimmed,
                                    sessionId = liveSessionId,
                                    frozenEpoch = entryEpoch,
                                    startGuard = { liveGuardReason() },
                                    liveCommitGuard = { liveGuardReason() },
                                    continuedFromTaskId = decision.continuedFromTaskId.takeIf {
                                        decision.kind == ContextRouteKind.CONTINUATION
                                    },
                                    contextBlock = decision.contextBlock.takeIf {
                                        decision.kind == ContextRouteKind.CONTINUATION
                                    },
                                    contextIntent = decision.intent?.name.takeIf {
                                        decision.kind == ContextRouteKind.CONTINUATION
                                    },
                                    resolvedPreviousPackage = decision.previousPackage.takeIf {
                                        decision.kind == ContextRouteKind.PREVIOUS_APP
                                    },
                                )
                                applyVoiceSubmitResult(submit, startedLabel = decisionStartedLabel(decision))
                            }
                        }
                        return
                    }
                    val decision = (syncResolution as? ContextIdleResult.Decided)?.decision
                    if (decision?.kind == ContextRouteKind.REJECTED) {
                        _state.value = _state.value.copy(
                            partial = "",
                            error = decision.errorMessage ?: "指令无法执行",
                            lines = snapshotLines(),
                            listening = false,
                        )
                        scheduleLiveRestart()
                        return
                    }
                    val continuation = decision?.kind == ContextRouteKind.CONTINUATION
                    val submit = taskEngine.submitVoice(
                        trimmed,
                        sessionId = liveSessionId,
                        frozenEpoch = entryEpoch,
                        startGuard = { liveGuardReason() },
                        liveCommitGuard = { liveGuardReason() },
                        continuedFromTaskId = decision?.continuedFromTaskId?.takeIf { continuation },
                        contextBlock = decision?.contextBlock?.takeIf { continuation },
                        contextIntent = decision?.intent?.name?.takeIf { continuation },
                        resolvedPreviousPackage = decision?.previousPackage?.takeIf {
                            decision.kind == ContextRouteKind.PREVIOUS_APP
                        },
                    )
                    applyVoiceSubmitResult(submit, startedLabel = decisionStartedLabel(decision))
                    scheduleLiveRestart()
                }
            }
            VoiceMode.IDLE -> Unit
        }
    }

    /** Resolves an allow/deny/none confirmation phrase against the exact captured request. */
    private fun resolveLiveConfirmationPhrase(
        cm: ConfirmationManager,
        trimmed: String,
        captured: VoiceConfirmationBinding.Binding?,
    ) {
        val action = ConfirmationPhraseRouter.match(trimmed)
        val instanceId = captured?.instanceId
        val requestId = captured?.requestId
        val sessionId = captured?.sessionId
        val status = when (action) {
            ConfirmationPhraseAction.APPROVE -> {
                if (cm.approve(ConfirmationChannel.PHONE_VOICE, instanceId, requestId, sessionId)) {
                    "已语音允许确认"
                } else {
                    "确认已变化，未执行；请重新说「允许」或「拒绝」"
                }
            }
            ConfirmationPhraseAction.DENY -> {
                if (cm.deny(ConfirmationChannel.PHONE_VOICE, instanceId, requestId, sessionId)) {
                    "已语音拒绝确认"
                } else {
                    "确认已变化；请重新说「允许」或「拒绝」"
                }
            }
            null -> "等待确认：说「允许」或「拒绝」"
        }
        _state.value = _state.value.copy(
            partial = "",
            statusLabel = status,
            lines = snapshotLines(),
            listening = false,
        )
        scheduleLiveRestart()
    }

    /**
     * Pauses the active task from a voice pause word. The pending confirmation dialog (if any) is
     * left untouched; resume continues waiting on the original confirmation flow.
     */
    private fun pauseActiveForVoice(text: String, pendingConfirmation: Boolean = false): Boolean {
        val active = taskEngine.current.value?.takeIf { it.isActive } ?: return false
        if (active.workflowId != null) {
            _state.value = _state.value.copy(
                partial = "",
                listening = false,
                error = "自动化运行中，暂不支持暂停；可说「终止操作」取消",
                lines = snapshotLines(),
            )
            scheduleLiveRestart()
            return true
        }
        if (!taskEngine.pauseActiveTask(active.id, "voice_pause")) return false
        synchronized(lines) { lines += VoiceLine(text, "pause") }
        _state.value = _state.value.copy(
            partial = "",
            listening = false,
            ended = false,
            statusLabel = if (pendingConfirmation) {
                "已暂停 · 等待确认（说「继续」恢复）"
            } else {
                TaskEngine.PAUSED_PROGRESS
            },
            error = null,
            lines = snapshotLines(),
        )
        scheduleLiveRestart()
        return true
    }

    /** Resumes the paused active task (same taskId) from a pure resume word. */
    private fun resumeActiveForVoice(text: String, pendingConfirmation: Boolean = false): Boolean {
        val active = taskEngine.current.value?.takeIf { it.isActive } ?: return false
        if (!taskEngine.resumePausedTask(active.id, "voice_resume")) return false
        synchronized(lines) { lines += VoiceLine(text, "resume") }
        _state.value = _state.value.copy(
            partial = "",
            listening = false,
            ended = false,
            statusLabel = if (pendingConfirmation) "正在执行 · 等待确认" else "正在执行",
            error = null,
            lines = snapshotLines(),
        )
        scheduleLiveRestart()
        return true
    }

    private fun decisionStartedLabel(decision: ContextRouteDecision?): String {
        val label = decision?.intentLabel?.takeIf { it.isNotBlank() } ?: return "正在执行"
        return "正在执行 · $label"
    }

    private fun applyVoiceSubmitResult(submit: SubmitResult, startedLabel: String) {
        when (submit) {
            is SubmitResult.Cancelled -> _state.value = _state.value.copy(
                partial = "",
                error = submit.message,
                lines = snapshotLines(),
                listening = false,
            )
            is SubmitResult.Busy -> _state.value = _state.value.copy(
                partial = "",
                error = "手机正在执行其他任务，暂时无法开始新任务",
                lines = snapshotLines(),
                listening = false,
            )
            is SubmitResult.PersistenceUnavailable -> _state.value = _state.value.copy(
                partial = "",
                error = submit.message,
                lines = snapshotLines(),
                listening = false,
            )
            is SubmitResult.Error -> _state.value = _state.value.copy(
                partial = "",
                error = submit.message,
                lines = snapshotLines(),
                listening = false,
            )
            is SubmitResult.Started -> _state.value = _state.value.copy(
                partial = "",
                ended = false,
                statusLabel = startedLabel,
                lines = snapshotLines(),
                listening = false,
                cancelState = null,
                cancelMessage = null,
                lastCancelReceipt = null,
            )
        }
    }

    private fun snapshotLines(): List<VoiceLine> = synchronized(lines) { lines.toList() }

    private fun triggerStopCommand(text: String) {
        stopping = true
        restartJob?.cancel()
        restartJob = null
        utteranceCancelling = true
        confirmationBinding.clearLive()
        engine?.cancelUtterance()
        // M18-03/M19-02: freeze the target once; when no target exists at entry return a
        // no-target receipt directly instead of re-resolving a successor via an omitted-id cancel.
        val frozenCurrent = taskEngine.current.value
        val targetId = frozenCurrent?.id?.takeIf { it.isNotBlank() }
        if (targetId != null) {
            taskEngine.recordVoiceStopLine(text, expectedTaskId = targetId)
        }
        val receipt = if (targetId != null) {
            taskEngine.cancelLocalTaskByIdWithReceipt(targetId, "voice_stop")
        } else {
            TaskCancelReceipt(
                status = TaskCancelStatus.NOT_FOUND,
                cancelReason = "voice_stop",
                message = "当前没有正在执行的任务",
                internalTaskId = null,
            )
        }
        synchronized(lines) { lines += VoiceLine(text, "stop") }
        if (receipt.status == TaskCancelStatus.NOT_FOUND) {
            _state.value = _state.value.copy(
                partial = "",
                listening = false,
                ended = true,
                statusLabel = "已终止 · 可继续说新指令",
                lines = snapshotLines(),
            )
        } else {
            applyCancelReceiptToUi(receipt, "voice_stop")
            _state.value = _state.value.copy(listening = false)
        }
        // Keep the live voice session alive and resume listening after a short pause.
        stopping = false
        scheduleLiveRestart(500)
    }

    private fun stopLiveInternalOnly() {
        liveSessionToken++
        liveSessionActive = false
        liveInputPaused = false
        _state.value = _state.value.copy(typingPaused = false)
        confirmationBinding.clearLive()
        cancelLiveDecisionJobs()
        releaseLiveLease()
        stopping = true
        utteranceCancelling = false
        restartJob?.cancel()
        restartJob = null
        engine?.stop()
        releaseEngine()
        VoiceForegroundService.stop(appContext)
        val active = taskEngine.current.value
        val cancelReceipt = if (active != null && active.isActive &&
            active.source == dev.droidcue.app.data.TaskSource.VOICE
        ) {
            // M18-03: exact frozen instance id, never targetless re-resolution.
            taskEngine.cancelLocalTaskByIdWithReceipt(active.id, "voice_interrupted")
        } else {
            null
        }
        val cancelledActive = cancelReceipt?.let { it.accepted || it.status == TaskCancelStatus.CANCELLED } == true
        val cancelFailed = cancelReceipt?.persistenceFailed == true
        stopRecordingIfActive()
        liveSessionTracker?.finish(
            cancelReason = if (cancelledActive || cancelFailed) "voice_interrupted" else null,
            cancelled = cancelledActive,
        )
        // Recover to IDLE while preserving the error message set by the caller, so the reservation,
        // tracker, foreground service and UI state never strand on an engine error.
        _state.value = _state.value.copy(
            mode = VoiceMode.IDLE,
            listening = false,
            statusLabel = "",
            partial = "",
            error = if (cancelFailed) {
                cancelReceipt?.message?.takeIf { it.isNotBlank() } ?: _state.value.error
            } else {
                _state.value.error
            },
            cancelState = if (cancelFailed) "persistence_pending" else null,
            cancelMessage = if (cancelFailed) cancelReceipt?.message else null,
        )
    }

    /**
     * M18-04: watch the exact cancelled task until its real persisted terminal/failure state is
     * observable; the production UI pill updates from the StateFlow without a second manual call.
     */
    private companion object {
        const val CANCEL_WATCH_TIMEOUT_MS = 7_000L
        const val CANCEL_WATCH_POLL_MS = 50L
    }

    private fun scheduleCancelTerminalWatch(targetId: String?) {
        val id = targetId?.takeIf { it.isNotBlank() } ?: return
        cancelWatchJob?.cancel()
        cancelWatchJob = cancelWatchScope.launch {
            val startedAt = System.currentTimeMillis()
            var timeoutAnnounced = false
            while (true) {
                val state = _state.value
                val receipt = state.lastCancelReceipt
                val boundId = receipt?.let { it.internalTaskId ?: it.taskId }
                if (state.cancelState !in setOf("requested", "requested_timeout") || boundId != id) {
                    return@launch
                }
                val current = taskEngine.current.value
                val matchesCurrent = current != null &&
                    (current.id == id || current.id == receipt?.taskId)
                val status = runCatching { taskEngine.statusFor(id) }.getOrNull()
                val failed = status?.compensationPending == true ||
                    status?.errorCode == "persistence_unavailable"
                if (failed) {
                    val message = status?.summary?.takeIf { it.isNotBlank() }
                        ?: status?.error?.takeIf { it.isNotBlank() }
                        ?: "取消尚未持久化，可重试"
                    _state.value = _state.value.copy(
                        partial = "",
                        cancelMessage = message,
                        statusLabel = "取消尚未持久化 · 可重试",
                        cancelState = "persistence_pending",
                    )
                    return@launch
                }
                // M19-03: re-validate identity/canonical internal instance after every async
                // return; an external alias display id must not be compared against _current.id.
                val targetTerminal = when {
                    status != null -> status.terminal
                    matchesCurrent -> current!!.status.isTerminal
                    else -> false
                }
                val targetCancelled = status?.status == "cancelled" ||
                    (matchesCurrent && current!!.status == TaskStatus.CANCELLED)
                when {
                    targetTerminal && targetCancelled -> {
                        _state.value = _state.value.copy(
                            cancelState = "cancelled",
                            cancelMessage = null,
                            ended = true,
                            statusLabel = "已终止 · 可继续说新指令",
                        )
                        return@launch
                    }
                    targetTerminal -> {
                        _state.value = _state.value.copy(
                            cancelState = null,
                            cancelMessage = null,
                            lastCancelReceipt = null,
                        )
                        return@launch
                    }
                    current != null && current.isActive && !matchesCurrent -> {
                        _state.value = _state.value.copy(
                            cancelState = null,
                            cancelMessage = null,
                            lastCancelReceipt = null,
                            ended = false,
                        )
                        return@launch
                    }
                }
                if (!timeoutAnnounced &&
                    System.currentTimeMillis() - startedAt >= CANCEL_WATCH_TIMEOUT_MS
                ) {
                    // M19-03: observation window elapsed -> explicit pending/retryable state, never
                    // a permanent "requested" pill. Keep watching protection changes to settle.
                    timeoutAnnounced = true
                    _state.value = _state.value.copy(
                        cancelState = "requested_timeout",
                        cancelMessage = "取消状态尚未确认，可重试或刷新",
                        statusLabel = "取消待确认 · 可重试",
                    )
                }
                val version = taskEngine.cancelProtectionVersion.value
                withTimeoutOrNull(CANCEL_WATCH_POLL_MS) {
                    taskEngine.cancelProtectionVersion.first { it != version }
                }
            }
        }
    }

    /** Voice text update from background threads must run on main for SpeechRecognizer. */
    fun updateTaskBackedStatus() {
        mainHandler.post {
            if (_state.value.mode != VoiceMode.LIVE) return@post
            var state = _state.value
            val lastReceipt = state.lastCancelReceipt
            val current = taskEngine.current.value
            if (state.cancelState == "requested" || state.cancelState == "requested_timeout") {
                // M19-03: use the canonical internal instance id (never an external alias) and
                // re-validate identity after the status query returns.
                val targetId = lastReceipt?.let { it.internalTaskId ?: it.taskId }
                val targetStatus = targetId?.let {
                    runCatching { taskEngine.statusFor(it) }.getOrNull()
                }
                val matchesCurrent = current != null && targetId != null &&
                    (current.id == targetId || current.id == lastReceipt?.taskId)
                val targetTerminal = when {
                    targetStatus != null -> targetStatus.terminal
                    matchesCurrent -> current!!.status.isTerminal
                    else -> false
                }
                val targetCancelled = targetStatus?.status == "cancelled" ||
                    (matchesCurrent && current!!.status == TaskStatus.CANCELLED)
                when {
                    targetTerminal && targetCancelled -> {
                        state = state.copy(
                            cancelState = "cancelled",
                            cancelMessage = null,
                            ended = true,
                            statusLabel = "已终止 · 可继续说新指令",
                        )
                    }
                    targetTerminal -> {
                        state = state.copy(
                            cancelState = null,
                            cancelMessage = null,
                            lastCancelReceipt = null,
                        )
                    }
                    current != null && current.isActive && targetId != null && !matchesCurrent -> {
                        // New instruction/task started: clear the stale "正在终止" pill.
                        state = state.copy(
                            cancelState = null,
                            cancelMessage = null,
                            lastCancelReceipt = null,
                            ended = false,
                        )
                    }
                }
            } else if (state.cancelState == "cancelled" &&
                current != null && current.isActive
            ) {
                state = state.copy(
                    cancelState = null,
                    cancelMessage = null,
                    lastCancelReceipt = null,
                    ended = false,
                )
            }
            val label = when {
                state.cancelState == "persistence_pending" -> state.statusLabel
                state.cancelState == "requested_timeout" -> "取消待确认 · 可重试"
                state.cancelState == "requested" -> "已请求终止，正在取消"
                else -> if (current != null && current.isActive) {
                    "正在执行"
                } else if (state.ended) {
                    "已终止 · 可继续说新指令"
                } else {
                    "正在聆听"
                }
            }
            _state.value = state.copy(statusLabel = label)
        }
    }
}
