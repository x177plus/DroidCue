package dev.droidcue.app.web

import android.app.Application
import android.os.Build
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.RecordItem
import dev.droidcue.app.data.RecordKind
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.perception.OcrModelManager
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.record.RecordingState
import dev.droidcue.app.task.ConfirmationChannel
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationPhraseAction
import dev.droidcue.app.task.ConfirmationPhraseRouter
import dev.droidcue.app.task.LiveEntryPolicy
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.task.TaskCancelStatus
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.voice.SpeechModelManager
import dev.droidcue.app.voice.VoiceFileRecognizer
import dev.droidcue.app.voice.VoiceManager
import dev.droidcue.app.voice.VoiceMode

/** Android-side bridge for [WebConsoleServer]. All decisions, execution, and confirmations stay on the phone. */
class AppWebConsoleBackend(
    private val app: Application,
    private val taskEngine: TaskEngine,
    private val db: AppDatabase,
    private val secureStore: SecureStore,
    private val settingsStore: SettingsStore,
    private val speechModelManager: SpeechModelManager,
    private val ocrModelManager: OcrModelManager,
    private val voiceFileRecognizer: VoiceFileRecognizer,
    private val confirmationManager: ConfirmationManager,
    private val voiceManager: VoiceManager,
    private val webLiveSession: WebLiveSession,
    private val webLiveAudioManager: WebLiveAudioManager,
    private val recordingController: RecordingController,
    private val realtimeActive: () -> Boolean = { false },
    private val deviceBusy: () -> Boolean = { false },
) : WebConsoleBackend {
    private data class LiveStatusCacheEntry(val status: McpTaskStatus?, val expiresAtMs: Long)

    /** Terminal/unknown live-line statuses are cached; running/queued rows are refreshed each poll. */
    private val liveLineStatusCache = object : LinkedHashMap<String, LiveStatusCacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LiveStatusCacheEntry>?): Boolean =
            size > 200
    }

    private fun liveLineStatusFor(taskId: String): McpTaskStatus? {
        val now = System.currentTimeMillis()
        synchronized(liveLineStatusCache) {
            val cached = liveLineStatusCache[taskId]
            if (cached != null && cached.expiresAtMs > now) return cached.status
        }
        val status = runCatching { taskEngine.statusFor(taskId) }.getOrNull()
        val expiresAt = when {
            status == null -> now + 5_000L
            status.terminal && status.status != "needs_user" -> Long.MAX_VALUE
            status.status == "needs_user" -> now + 1_500L
            else -> 0L
        }
        synchronized(liveLineStatusCache) {
            if (expiresAt > 0L) {
                liveLineStatusCache[taskId] = LiveStatusCacheEntry(status, expiresAt)
            } else {
                liveLineStatusCache.remove(taskId)
            }
        }
        return status
    }

    private fun enrichWebLiveLines(lines: List<VoiceLine>): List<LiveLineInfo> {
        val pendingTaskId = confirmationManager
            .pendingRequiresChannel(ConfirmationChannel.WEB_API)
            ?.taskId
            ?.takeIf { it.isNotBlank() }
        return lines.map { line ->
            val taskId = line.taskId?.takeIf { it.isNotBlank() }
                ?: return@map LiveLineInfo(line.kind, line.text)
            val status = liveLineStatusFor(taskId)
            val waiting = pendingTaskId != null && status != null && !status.terminal &&
                (pendingTaskId == taskId || pendingTaskId == status.taskId)
            LiveLineStatusMapper.map(
                kind = line.kind,
                text = line.text,
                taskId = taskId,
                status = status,
                waitingConfirmation = waiting,
            )
        }
    }

    override fun deviceName(): String =
        "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android 手机" }

    override fun accessibilityReady(): Boolean = accessibilityEnabled() && accessibilityConnected()

    override fun accessibilityMessage(): String = when {
        accessibilityReady() -> "无障碍已开启"
        accessibilityEnabled() -> "已授权但服务未连接，请重新开关一次"
        else -> "无障碍未开启，请在手机设置中开启 DroidCue 屏幕操作服务"
    }

    override fun modelConfigured(): Boolean = secureStore.getSecret(SecureStore.API_KEY)?.isNotBlank() == true

    override fun modelName(): String = settingsStore.state.value.model

    override fun speechReady(): Boolean = runCatching { speechModelManager.isReady() }.getOrDefault(false)

    override fun ocrReady(): Boolean = runCatching { ocrModelManager.isReady() }.getOrDefault(false)

    override fun statusFor(taskId: String?): McpTaskStatus? = taskEngine.statusFor(taskId)

    override fun foregroundInfo(): ForegroundAppInfo? {
        val service = DroidCueAccessibilityService.instance?.takeIf { it.isConnected() } ?: return null
        val pkg = runCatching { service.currentForegroundPackage() }.getOrNull()?.trim().orEmpty()
        if (pkg.isEmpty()) return null
        val label = runCatching {
            val pm = app.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: pkg
        return ForegroundAppInfo(
            packageName = pkg,
            label = label,
            isSelf = pkg == app.packageName,
        )
    }

    override fun pendingConfirmation(): PendingConfirmationInfo? {
        // Requests that cannot be resolved from the web (e.g. Gemini Live phone-only
        // confirmations) must not be exposed as web-approvable pending confirmations.
        val request = confirmationManager.pendingRequiresChannel(ConfirmationChannel.WEB_API) ?: return null
        val remaining = confirmationManager.remainingMs() ?: return null
        return PendingConfirmationInfo(
            instanceId = request.instanceId,
            title = request.title,
            action = request.action,
            targetApp = request.targetApp,
            riskLabel = request.riskLabel,
            riskNote = request.riskNote,
            remainingMs = remaining,
            timeoutMs = request.timeoutMs,
        )
    }

    // H1: web busy state includes the shared device execution gate (tasks/workflows/live/queue).
    override fun isBusy(): Boolean = taskEngine.isBusy || deviceBusy()

    override fun recentTasks(limit: Int): List<RecordItem> {
        val take = limit.coerceAtLeast(0)
        if (take == 0) return emptyList()
        return runCatching {
            db.listTasks(take).map { task ->
                RecordItem(
                    id = task.id,
                    kind = RecordKind.TASK,
                    title = task.instruction,
                    status = task.status,
                    sourceLabel = TaskSource.labelFor(task.source, task.clientName),
                    createdAt = task.createdAt,
                    elapsedMs = ((task.finishedAt ?: System.currentTimeMillis()) - (task.startedAt ?: task.createdAt)).coerceAtLeast(0),
                    error = task.error,
                    errorCode = task.errorCode,
                    cancelReason = task.cancelReason,
                )
            }
        }.getOrDefault(emptyList())
    }

    override suspend fun submit(instruction: String): SubmitResult =
        taskEngine.submit(instruction, TaskSource.WEB)

    override suspend fun stop(): Boolean = stopWithReceipt().action == "stopped"

    override suspend fun stopWithReceipt(): LiveSubmitResult {
        // M19-02: freeze ONE execution owner at entry; an empty target returns no_active_task
        // directly and never re-selects a successor task/runner later.
        val frozenOwner = taskEngine.current.value?.takeIf { it.isActive }?.id
            ?: return LiveSubmitResult("rejected", "当前没有正在执行的任务", errorCode = "no_active_task")
        val receipt = taskEngine.cancelLocalTaskByIdWithReceipt(frozenOwner, "web_stop")
        return when (receipt.status) {
            TaskCancelStatus.PERSISTENCE_PENDING -> LiveSubmitResult(
                action = "rejected",
                message = "取消尚未持久化，可重试：${receipt.message?.takeIf { it.isNotBlank() } ?: "持久化不可用"}",
                cancelReason = receipt.cancelReason ?: "web_stop",
                errorCode = "persistence_unavailable",
                retryable = true,
                cancelState = "persistence_pending",
            )
            TaskCancelStatus.REQUESTED -> LiveSubmitResult(
                action = "stopped",
                message = receipt.message ?: "已请求终止当前任务，正在取消",
                cancelReason = receipt.cancelReason ?: "web_stop",
                cancelState = "requested",
            )
            TaskCancelStatus.CANCELLED -> LiveSubmitResult(
                action = "stopped",
                message = receipt.message ?: "已终止当前任务",
                cancelReason = receipt.cancelReason ?: "web_stop",
                cancelState = "cancelled",
            )
            TaskCancelStatus.NOT_FOUND -> LiveSubmitResult(
                "rejected",
                "当前没有正在执行的任务",
                errorCode = "no_active_task",
            )
        }
    }

    override suspend fun appendInstruction(text: String): Boolean = taskEngine.appendVoiceInstruction(text)

    override suspend fun confirmText(text: String, instanceId: String?): LiveSubmitResult =
        // H15: /api/confirm NEVER routes through ordinary web-live text handling (which could
        // submit a task or stop an active task). It only resolves an exact phrase against the
        // currently pending confirmation and the caller-supplied instance token.
        WebConfirmRouter.confirm(confirmationManager, text, instanceId)

    override fun liveState(): LiveState? {
        if (webLiveSession.active()) {
            val snapshot = webLiveSession.state.value
            return LiveState(
                active = true,
                partial = snapshot.partial,
                lines = enrichWebLiveLines(snapshot.lines),
                client = "web",
            )
        }
        val voice = voiceManager.state.value
        if (voice.mode == VoiceMode.LIVE) {
            return LiveState(
                active = true,
                partial = voice.partial,
                lines = voice.lines.takeLast(50).map { LiveLineInfo(it.kind, it.text) },
                client = "phone",
            )
        }
        return null
    }

    override suspend fun startWebLive(): LiveStartResult {
        val phoneLive = voiceManager.state.value.mode == VoiceMode.LIVE
        if (realtimeActive()) {
            return LiveStartResult(
                ok = false,
                code = "realtime_active",
                message = LiveEntryPolicy.conflictForWebLive(true, phoneLive) ?: "实时会话冲突",
            )
        }
        if (phoneLive) {
            return LiveStartResult(
                ok = false,
                code = "phone_live_active",
                message = LiveEntryPolicy.conflictForWebLive(false, true) ?: "手机正在实时指令中",
            )
        }
        return webLiveSession.start()
    }

    override suspend fun stopWebLive(): LiveStopResult {
        if (voiceManager.state.value.mode == VoiceMode.LIVE) {
            return LiveStopResult(
                ok = false,
                code = "phone_live_active",
                message = "手机正在实时指令中，请在手机上停止实时指令",
            )
        }
        webLiveAudioManager.closeActive()
        return webLiveSession.stop()
    }

    override fun openWebLiveAudio(emit: (WebLiveAudioEvent) -> Unit): WebLiveAudioOpenResult =
        webLiveAudioManager.open(emit)

    override fun closeWebLiveAudio() {
        webLiveAudioManager.closeActive()
    }

    override fun beginLiveTextRequest(): LiveRequestContext {
        val voice = voiceManager.state.value
        if (voice.mode == VoiceMode.LIVE) {
            return LiveRequestContext(
                LiveState(
                    active = true,
                    partial = voice.partial,
                    lines = voice.lines.takeLast(50).map { LiveLineInfo(it.kind, it.text) },
                    client = "phone",
                ),
            )
        }
        // H19-06: atomically freeze state + session identity + data epoch on the first valid
        // entry; the frozen binding travels through routing and final TaskEngine admission.
        val frozen = webLiveSession.freezeRequestBinding()
        val snapshot = frozen.state ?: return LiveRequestContext(null)
        return LiveRequestContext(
            LiveState(
                active = true,
                partial = snapshot.partial,
                lines = snapshot.lines.map { LiveLineInfo(it.kind, it.text) },
                client = "web",
            ),
            frozen.binding,
        )
    }

    override suspend fun liveTextWithContext(
        text: String,
        instanceId: String?,
        context: LiveRequestContext,
    ): LiveSubmitResult {
        if (voiceManager.state.value.mode == VoiceMode.LIVE ||
            context.state?.client == "phone"
        ) {
            return LiveSubmitResult("rejected", "手机正在实时指令中，请在手机上操作")
        }
        val binding = context.binding as? WebLiveConnectionBinding
            ?: return LiveSubmitResult("rejected", "请先开启实时指令")
        return webLiveSession.submitText(text, confirmInstanceId = instanceId, binding = binding)
    }

    override suspend fun liveText(text: String, instanceId: String?): LiveSubmitResult {
        if (voiceManager.state.value.mode == VoiceMode.LIVE) {
            return LiveSubmitResult("rejected", "手机正在实时指令中，请在手机上操作")
        }
        val binding = webLiveSession.freezeRequestBinding().binding
            ?: return LiveSubmitResult("rejected", "请先开启实时指令")
        return webLiveSession.submitText(text, confirmInstanceId = instanceId, binding = binding)
    }

    override fun recordingState(): RecordingState? =
        recordingController.state.value.takeIf { it.active }

    override suspend fun startRecording(source: String): RecordingOpResult {
        if (!recordingController.start(source.ifBlank { "web" })) {
            return RecordingOpResult(ok = false, code = "already_recording", message = "已经在录制中")
        }
        return RecordingOpResult(ok = true, message = "已开始录制", steps = recordingController.state.value.stepCount)
    }

    override suspend fun stopRecording(): RecordingOpResult {
        if (!recordingController.state.value.active) {
            return RecordingOpResult(ok = false, code = "not_recording", message = "当前没有在录制")
        }
        val segment = recordingController.stop()
            ?: return RecordingOpResult(ok = false, code = "no_steps", message = "未录到可转换的步骤")
        return RecordingOpResult(
            ok = true,
            message = "已保存片段：${segment.title}",
            segment = segment,
            steps = segment.actions.size,
        )
    }

    override suspend fun recognizeAudio(wav: ByteArray): AudioRecognitionResult {
        if (!speechModelManager.isReady()) {
            return AudioRecognitionResult.Error(
                code = "speech_not_ready",
                message = "手机上的离线语音模型未安装，请先在手机「设置 → 语音与实时指令」下载（约 104 MB）",
                httpStatus = 409,
            )
        }
        if (wav.isEmpty()) return AudioRecognitionResult.Error("bad_audio", BAD_AUDIO_MESSAGE, 400)
        val parsed = when (val result = parsePcm16ToMonoFloat(wav)) {
            is WavPcmResult.Error -> return AudioRecognitionResult.Error("bad_audio", BAD_AUDIO_MESSAGE, 400)
            is WavPcmResult.Ok -> result
        }
        if (parsed.samples.isEmpty()) return AudioRecognitionResult.Ok("", 0)
        return voiceFileRecognizer.recognize(parsed.samples).fold(
            onSuccess = { text -> AudioRecognitionResult.Ok(text, parsed.durationMs) },
            onFailure = { error ->
                val message = error.message?.takeIf { it.isNotBlank() } ?: "离线语音识别失败"
                AudioRecognitionResult.Error("recognize_failed", message, 500)
            },
        )
    }

    override suspend fun captureScreenFrame(): ScreenFrameResult {
        try {
            return captureScreenFrameInternal()
        } catch (e: Exception) {
            android.util.Log.e(
                "DroidCueWeb",
                "captureScreenFrame failed: ${e.javaClass.name}: ${e.message}",
                e,
            )
            return ScreenFrameResult.Error(
                "screen_capture_failed",
                "获取屏幕画面失败（${e.javaClass.simpleName}）",
                409,
            )
        }
    }

    private suspend fun captureScreenFrameInternal(): ScreenFrameResult {
        // B4/M24: capture the monotonic confirmation state version. While any confirmation is
        // pending (especially phone-only Live confirmations whose overlay/dialog shows action +
        // target), the web console must not side-channel the screen; a confirmation that appeared
        // AND disappeared during the async capture still changes the version and discards the image.
        val versionBefore = confirmationManager.stateVersion()
        if (confirmationManager.hasPending()) return confirmationPendingBlocked()
        val service = DroidCueAccessibilityService.instance?.takeIf { it.isConnected() }
            ?: return ScreenFrameResult.Error(
                "accessibility_not_connected",
                "无障碍服务未连接，无法获取当前屏幕画面",
                409,
            )
        val captured = service.captureSnapshot(includeScreenshot = true, screenshotMaxSide = 720)
        // A confirmation may have appeared (or appeared and vanished) while the screenshot was
        // being captured: compare the monotonic version before using the image.
        if (confirmationManager.stateVersion() != versionBefore || confirmationManager.hasPending()) {
            return confirmationPendingBlocked()
        }
        return when (val result = captured) {
            is CaptureResult.Blocked -> ScreenFrameResult.Blocked(result.code, result.message)
            is CaptureResult.Error -> ScreenFrameResult.Error("screen_capture_failed", result.message, 409)
            is CaptureResult.Ok -> {
                val snapshot = result.snapshot
                when {
                    snapshot.sensitiveScanIncomplete -> ScreenFrameResult.Blocked(
                        dev.droidcue.app.safety.ScreenAccessPolicy.CODE_SCAN_INCOMPLETE,
                        dev.droidcue.app.safety.ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE,
                    )
                    snapshot.secureBlocked -> ScreenFrameResult.Blocked(
                        "secure_screen",
                        "当前页面禁止截屏，或暂时无法获取屏幕画面",
                    )
                    snapshot.hasSensitiveField -> ScreenFrameResult.Blocked(
                        "sensitive_field",
                        "当前页面含密码或验证码输入框，已暂停屏幕查看",
                    )
                    snapshot.screenshotBase64.isNullOrBlank() -> ScreenFrameResult.Error(
                        "screen_capture_failed",
                        "未能获取当前屏幕画面",
                        409,
                    )
                    else -> {
                        if (confirmationManager.stateVersion() != versionBefore || confirmationManager.hasPending()) {
                            return confirmationPendingBlocked()
                        }
                        ScreenFrameResult.Ok(
                            imageBase64 = snapshot.screenshotBase64,
                            width = snapshot.screenshotWidth,
                            height = snapshot.screenshotHeight,
                            capturedAt = System.currentTimeMillis(),
                        )
                    }
                }
            }
        }
    }

    private fun confirmationPendingBlocked(): ScreenFrameResult = ScreenFrameResult.Blocked(
        "confirmation_pending",
        "当前有待确认的操作，已暂停网页屏幕查看",
    )

    private fun accessibilityEnabled(): Boolean =
        runCatching { DroidCueAccessibilityService.isServiceEnabled(app) }.getOrDefault(false)

    private fun accessibilityConnected(): Boolean =
        DroidCueAccessibilityService.connected.value || DroidCueAccessibilityService.instance != null

    private companion object {
        const val BAD_AUDIO_MESSAGE = "需要 16 kHz 单声道 16 位 PCM WAV"
    }
}

/**
 * Dedicated, side-effect-free confirmation router for `POST /api/confirm` (H15). It can only
 * approve/deny the currently pending confirmation and never submits/append/stops tasks, regardless
 * of whether web live instructions are active.
 */
object WebConfirmRouter {
    fun confirm(confirmationManager: ConfirmationManager, text: String, instanceId: String?): LiveSubmitResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return LiveSubmitResult("rejected", "请输入「允许」或「拒绝」")
        val action = ConfirmationPhraseRouter.match(trimmed)
            ?: return LiveSubmitResult("rejected", "请输入「允许」或「拒绝」")
        // Never fill the identity from whatever is currently pending: the client must echo the
        // instance token it displayed, so a late approval can never resolve a newer request.
        val instance = instanceId?.trim().orEmpty()
        if (instance.isEmpty()) {
            return LiveSubmitResult("rejected", "确认已变化，请刷新后重试")
        }
        if (!confirmationManager.hasPending()) {
            return LiveSubmitResult("rejected", "当前没有等待确认的操作")
        }
        return when (action) {
            ConfirmationPhraseAction.APPROVE -> {
                if (!confirmationManager.approve(ConfirmationChannel.WEB_API, instance, null, null)) {
                    LiveSubmitResult("rejected", "确认已变化，请刷新后重试")
                } else {
                    LiveSubmitResult("confirmed", "已确认：允许，任务继续执行")
                }
            }
            ConfirmationPhraseAction.DENY -> {
                if (!confirmationManager.deny(ConfirmationChannel.WEB_API, instance, null, null)) {
                    LiveSubmitResult("rejected", "确认已变化，请刷新后重试")
                } else {
                    LiveSubmitResult("confirmed", "已确认：拒绝，任务不再执行该动作")
                }
            }
        }
    }
}
