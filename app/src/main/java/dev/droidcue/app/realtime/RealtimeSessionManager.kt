package dev.droidcue.app.realtime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentLoopPolicy
import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.safety.ProtectedApps
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.LiveBlock
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.service.RealtimeForegroundService
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationSource
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.LiveEntryPolicy
import dev.droidcue.app.task.LiveSessionAdmission
import dev.droidcue.app.task.LiveSessionReservation
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.voice.VoiceManager
import dev.droidcue.app.voice.VoiceMode
import dev.droidcue.app.web.WebLiveSession
import dev.droidcue.app.workflow.WorkflowRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Orchestrates one realtime (Gemini Live) session:
 * - lifecycle/timeout/stop via [RealtimeSessionStateMachine] (10 minutes, bounded reconnects), the
 *   shared [ExecutionGate] and the atomic [LiveSessionReservation] shared with phone/web live
 *   instructions;
 * - foreground-service start handshake (session-scoped) is a precondition for microphone capture;
 * - 16 kHz PCM microphone streaming (only while connected + foreground ready) and optional 24 kHz
 *   AudioTrack playback;
 * - event-driven, throttled JPEG screen frames (<=768 px long side) with lock-screen / protected /
 *   sensitive / password / FLAG_SECURE / self-app / unknown-scan filtering in capture, upload and
 *   tool-receipt paths;
 * - tool calls bridged to SafetyGate + phone-only ConfirmationManager (instance-bound request ids)
 *   + AgentEngine, bound to the exact echoed snapshot id and to the current WebSocket connection;
 * - reliable tool receipts separated from droppable media, with an explicit uncertain state;
 * - microphone foreground service notification and overlay state.
 */
class RealtimeSessionManager(
    context: Context,
    private val settingsStore: SettingsStore,
    private val secureStore: SecureStore,
    private val confirmationManager: ConfirmationManager,
    private val safetyGate: SafetyGate,
    private val agentEngine: AgentEngine,
    private val taskEngine: TaskEngine,
    private val workflowRunner: WorkflowRunner,
    private val voiceManager: VoiceManager,
    private val webLiveSession: WebLiveSession,
    private val executionGate: ExecutionGate,
    private val liveReservation: LiveSessionReservation = LiveSessionReservation(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sessionFactory: ((RealtimeSessionConfig, RealtimeSession.Listener) -> RealtimeSession)? = null,
    /** H5-02: monotonic clock in AgentEngine's SystemClock.elapsedRealtime domain. */
    private val elapsedRealtimeClock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private val appContext = context.applicationContext
    private val liveAdmission = LiveSessionAdmission(liveReservation)
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(RealtimeUiState())
    val state: StateFlow<RealtimeUiState> = _state.asStateFlow()

    private val lock = Any()
    private val framePolicy = RealtimeFramePolicy(
        minIntervalMs = FRAME_INTERVAL_MS,
        minChangeIntervalMs = FRAME_CHANGE_MIN_GAP_MS,
    )
    private val lineCounter = AtomicLong(0)
    private val generation = AtomicLong(0)
    private val coordinator = LiveCallCoordinator()

    private var machine: RealtimeSessionStateMachine? = null
    private var currentConfig: RealtimeSessionConfig? = null
    private var currentSession: RealtimeSession? = null
    @Volatile private var inputPausedForTyping = false
    private var currentSessionId: String = ""
    private var activeSlot: SessionSlot? = null
    private var audioCapture: RealtimeAudioCapture? = null
    private var audioPlayer: RealtimeAudioPlayer? = null
    private var timerJob: Job? = null
    private var screenJob: Job? = null
    private var reconnectJob: Job? = null
    private var connectTimeoutJob: Job? = null
    @Volatile private var currentInstance: SessionInstance? = null
    /** Tracker of the session being torn down, so a dispatch accepted during teardown still turns uncertain. */
    @Volatile private var endingTracker: LiveDeliveryTracker? = null
    @Volatile private var endingSessionId: String = ""
    private var liveLease: LiveSessionReservation.Lease? = null
    private val takeOver = LiveTakeOverState()
    @Volatile private var sessionCleaned = true
    @Volatile private var gateOwnerId: String? = null
    @Volatile private var foregroundReady: Boolean = false
    @Volatile private var connectedAtMs: Long? = null
    /**
     * H7-03: ONE absolute session deadline frozen in the elapsedRealtime domain at session start
     * (shared across reconnects; never re-derived from the nanoTime state-machine clock).
     */
    @Volatile private var sessionDeadlineElapsedMs: Long? = null
    /** Lock-free (B1): safe to evaluate inside ConfirmationManager callbacks without session lock. */
    private val toolReceiptUncertain: Boolean
        get() = currentInstance?.deliveryTracker?.uncertain == true

    @Volatile private var latestSnapshot: LiveScreenSnapshot? = null
    /** M-08: immutable screen block (code+message+package actually hit) replaced/cleared atomically. */
    @Volatile private var blockedScreen: LiveBlock? = null
    private val blockedScreenCode: String? get() = blockedScreen?.code
    private val blockedScreenMessage: String? get() = blockedScreen?.message
    private val blockedScreenPackage: String? get() = blockedScreen?.packageName?.takeIf { it.isNotBlank() }
    @Volatile private var sensitiveFieldPage: Boolean = false
    @Volatile private var lastSummaryKey: String? = null
    @Volatile private var lastModelNoticeKey: String? = null

    private class SessionSlot {
        @Volatile var session: RealtimeSession? = null
        @Volatile var lastError: String? = null
        @Volatile var sessionGeneration: Long = 0L
        @Volatile var connectionGeneration: Long = 0L
    }

    /**
     * One Live session instance owns its immutable generation, tool Channel and worker Job together.
     * Callbacks capture this instance so an old connection can only ever touch its own queue.
     */
    private class SessionInstance(
        val sessionId: String,
        val sessionGeneration: Long,
        val channel: Channel<LiveCallCoordinator.QueuedBatch>,
    ) {
        @Volatile var workerJob: Job? = null
        /** Session-scoped delivery state: old workers can never pollute a newer session's tracker. */
        val deliveryTracker = LiveDeliveryTracker()
    }

    private val bridge: LiveToolBridge = LiveToolBridge(
        safetyGate = safetyGate,
        awaitConfirmation = { request, context ->
            val preDeadline = context.deadlineElapsedMs
            val alreadyExpired = preDeadline != null && elapsedRealtimeClock() >= preDeadline
            if (!alreadyExpired) {
                _state.update { if (it.isActive) it.copy(toolStatus = "等待你在手机上确认：${request.action.take(60)}") else it }
            }
            val beforePackage = withContext(Dispatchers.Main.immediate) {
                DroidCueAccessibilityService.instance?.currentForegroundPackage().orEmpty()
            }
            val choice = try {
                if (alreadyExpired) {
                    ConfirmationChoice.TIMEOUT
                } else {
                    // B1/B3: cancelCheck is evaluated by ConfirmationManager ONLY outside its lock and
                    // reads this session's state lock-free (frozen instance + volatile tracker).
                    confirmationManager.request(request, cancelCheck = { context.isCancelled() })
                }
            } finally {
                if (!alreadyExpired) {
                    _state.update { if (it.isActive) it.copy(toolStatus = "执行中…") else it }
                }
            }
            // M9: restoring the previous app is an independent navigation side effect. Only do it
            // when the call was not cancelled, the session/connection is still current, and the
            // confirmation dialog actually left DroidCue in the foreground.
            val deadlineAt = context.deadlineElapsedMs
            val restoreAllowed = choice != ConfirmationChoice.CANCELLED &&
                !context.isCancelled() &&
                (deadlineAt == null || elapsedRealtimeClock() < deadlineAt) &&
                isLiveCallContextCurrent(context)
            if (restoreAllowed) {
                withContext(Dispatchers.Main.immediate) {
                    val service = DroidCueAccessibilityService.instance
                    if (service != null) {
                        val current = service.currentForegroundPackage()
                        if (ScreenAccessPolicy.shouldRestorePreviousApp(beforePackage, current, appContext.packageName)) {
                            // H7-03: the same frozen absolute deadline bounds the restore and the
                            // launch dispatch; an expired deadline must never navigate.
                            val guard = ActionDispatchGuard(
                                isCancelled = {
                                    !isLiveCallContextCurrent(context) ||
                                        context.isCancelled() ||
                                        (deadlineAt != null && elapsedRealtimeClock() >= deadlineAt)
                                },
                                isBudgetExpired = {
                                    context.isCancelled() ||
                                        (deadlineAt != null && elapsedRealtimeClock() >= deadlineAt)
                                },
                                deadlineElapsedMs = deadlineAt,
                                budgetMaxDurationMs = AgentLoopPolicy.TASK_MAX_DURATION_MS,
                            )
                            service.returnToForeground(
                                beforePackage,
                                guard = guard,
                                deadlineElapsedMs = deadlineAt,
                            )
                        }
                    }
                }
            }
            choice
        },
        executor = AgentLiveActionExecutor(
            agentEngine = agentEngine,
            settingsStore = settingsStore,
            isSessionActive = {
                val m = machine
                m != null && LiveExecutionGatePolicy.toolsAllowed(
                    m.state.value.status, foregroundReady, sessionCleaned,
                )
            },
            isConnectionCurrent = { gen ->
                val m = machine
                m != null && LiveExecutionGatePolicy.toolsAllowed(
                    m.state.value.status, foregroundReady, sessionCleaned,
                    connectionCurrent = coordinator.currentConnectionGeneration() == gen,
                )
            },
            isCallCancelled = { id -> coordinator.isCallCancelled(id) },
            audit = { actionType, risk, decision, targetApp ->
                Log.i(TAG, LiveLog.auditLine(actionType, risk, decision, targetApp))
            },
            selfPackage = appContext.packageName,
            onActionDispatched = { callId, context ->
                // H12/M2: register the side effect at the real dispatch boundary (not after settle
                // or readback) on the session-owned tracker, scoped by session + connection so an
                // old worker can never touch a newer session/connection's state.
                var lateTeardownDispatch = false
                synchronized(lock) {
                    val inst = currentInstance
                    val slot = activeSlot
                    if (inst != null && !sessionCleaned && context.sessionId == inst.sessionId) {
                        val sameConnection = context.connectionGeneration == 0L ||
                            (
                                slot != null &&
                                    slot.connectionGeneration == context.connectionGeneration &&
                                    coordinator.isCurrent(slot.sessionGeneration, context.connectionGeneration)
                                )
                        if (sameConnection) {
                            inst.deliveryTracker.registerDispatched(callId)
                        } else {
                            // Accepted on an old connection: its receipt can no longer be delivered.
                            inst.deliveryTracker.markUncertain()
                        }
                    } else if (sessionCleaned && context.sessionId == endingSessionId) {
                        endingTracker?.let {
                            it.registerDispatched(callId)
                            it.markUncertain()
                            lateTeardownDispatch = true
                        }
                    }
                }
                // H2: a dispatch accepted during teardown must still surface in the published final state.
                if (lateTeardownDispatch) {
                    _state.update { st ->
                        if (st.isActive || st.toolResultUncertain) st else st.copy(
                            toolResultUncertain = true,
                            notice = LiveReceiptPolicy.uncertainNotice(),
                        )
                    }
                }
            },
        ),
        launchAppResolver = { appName ->
            DroidCueAccessibilityService.instance?.let { service ->
                LaunchAppPolicy.matchByPackageManager(service.packageManager, appName)
            }
        },
        launchAppPackageNormalizer = { packageName ->
            DroidCueAccessibilityService.instance?.let { service ->
                LaunchAppPolicy.normalizePackage(
                    packageName,
                    LaunchAppPolicy.launcherEntries(service.packageManager),
                )
            }
        },
        launchAppPackageVerifier = { packageName ->
            DroidCueAccessibilityService.instance?.let { service ->
                LaunchAppPolicy.verifiedPackage(
                    packageName,
                    LaunchAppPolicy.launcherEntries(service.packageManager),
                )
            }
        },
        audit = { actionType, risk, decision, targetApp ->
            Log.i(TAG, LiveLog.auditLine(actionType, risk, decision, targetApp))
        },
        elapsedRealtimeClock = elapsedRealtimeClock,
    )

    /** Verifies the tool call still belongs to the current session instance and connection (no lock held by callers). */
    private fun isLiveCallContextCurrent(context: LiveToolContext): Boolean = synchronized(lock) {
        val inst = currentInstance
        if (sessionCleaned || inst == null) return@synchronized false
        if (context.sessionId.isNotBlank() && context.sessionId != inst.sessionId) return@synchronized false
        if (context.sessionId.isNotBlank() && coordinator.currentSessionId() != context.sessionId) return@synchronized false
        if (context.connectionGeneration != 0L) {
            val slot = activeSlot
            if (slot == null || slot.connectionGeneration != context.connectionGeneration) return@synchronized false
            if (!coordinator.isCurrent(slot.sessionGeneration, context.connectionGeneration)) return@synchronized false
        }
        true
    }

    /** H7-03 test seam: avoid AndroidKeyStore in Robolectric lifecycle tests. */
    @Volatile internal var liveApiKeyForTest: String? = null

    /** Resolves the Live Gemini API key: dedicated encrypted field first, then the model Gemini key. */
    fun resolveApiKey(settings: AppSettings = settingsStore.state.value): String {
        liveApiKeyForTest?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        secureStore.getSecret(SecureStore.LIVE_API_KEY)?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        if (settings.provider == "gemini") {
            return secureStore.getSecret(SecureStore.API_KEY)?.trim().orEmpty()
        }
        return ""
    }

    fun isActive(): Boolean = state.value.isActive || gateOwnerId != null

    /** Stops microphone capture while the user types in the floating bar. */
    fun pauseInputForTyping(): Boolean {
        val capture = synchronized(lock) {
            if (!_state.value.isActive || currentSession == null) return false
            if (inputPausedForTyping) return true
            inputPausedForTyping = true
            audioCapture.also { audioCapture = null }
        }
        runCatching { capture?.stop() }
        _state.update { st -> if (st.isActive) st.copy(inputPaused = true) else st }
        return true
    }

    fun resumeInputForTyping() {
        val active = synchronized(lock) {
            if (!inputPausedForTyping) return
            inputPausedForTyping = false
            val m = machine ?: return
            val slot = activeSlot ?: return
            if (!m.isActive || !_state.value.isActive) return
            m to slot
        }
        _state.update { st -> if (st.inputPaused) st.copy(inputPaused = false) else st }
        scope.launch { maybeStartCapture(active.first, active.second) }
    }

    /** Sends a typed command from the floating overlay into the active Gemini Live session. */
    fun sendTypedUserText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val session = synchronized(lock) {
            if (!_state.value.isActive || currentSession == null) return false
            currentSession
        } ?: return false
        if (!session.sendText(trimmed)) return false
        _state.update { st ->
            if (!st.isActive) st else st.copy(
                partialUser = "",
                lines = appendLineTo(st.lines, RealtimeLineRole.USER, trimmed),
            )
        }
        return true
    }

    fun start(): Boolean {
        synchronized(lock) {
            if (startingOrActiveLocked()) return false
            val settings = settingsStore.state.value
            if (!settings.realtimeEnabled) {
                failStartLocked("实时会话未开启，请先在「设置 → 实时会话（Live）」中开启并保存 Gemini API Key")
                return false
            }
            val apiKey = resolveApiKey(settings)
            if (apiKey.isBlank()) {
                failStartLocked("未配置 Gemini API Key，请在「设置 → 实时会话（Live）」填写（或把模型供应商设为 Gemini 并填写 Key）")
                return false
            }
            val model = settings.realtimeModel.trim()
            GeminiLiveProtocol.validateModelName(model)?.let { error ->
                failStartLocked(error)
                return false
            }
            val service = DroidCueAccessibilityService.instance
            if (service == null || !service.isConnected()) {
                failStartLocked("无障碍服务未连接，请到「设置 → 运行前自检」开启 DroidCue 屏幕操作")
                return false
            }
            if (service.isDeviceLocked()) {
                failStartLocked("设备已锁屏，请先解锁后再开启实时会话")
                return false
            }
            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                failStartLocked("未授予麦克风权限，请先允许录音后再开启实时会话")
                return false
            }
            val voiceMode = voiceManager.state.value.mode
            if (voiceMode == VoiceMode.DICTATION || voiceMode == VoiceMode.CONFIRM) {
                failStartLocked("当前正在进行语音听写或语音确认，请先结束后再开启实时会话")
                return false
            }
            // H1: atomic reservation + precondition check shared with phone/web live instructions.
            val admission = liveAdmission.tryAcquire(LiveSessionReservation.Kind.REALTIME) {
                LiveEntryPolicy.conflictForRealtime(
                    taskBusy = taskEngine.isBusy,
                    workflowActive = workflowRunner.isActive,
                    phoneLive = voiceMode == VoiceMode.LIVE,
                    webLiveActive = webLiveSession.active(),
                    confirmationPending = confirmationManager.hasPending(),
                    executionGateHeld = executionGate.isHeld(),
                    dictationActive = voiceMode == VoiceMode.DICTATION || voiceMode == VoiceMode.CONFIRM,
                )
            }
            val lease = when (admission) {
                is LiveSessionAdmission.Result.Rejected -> {
                    failStartLocked(admission.message)
                    return false
                }
                is LiveSessionAdmission.Result.Acquired -> admission.lease
            }

            val now = clock()
            val modality = if (settings.realtimeModality.equals(GeminiLiveProtocol.MODALITY_TEXT, ignoreCase = true)) {
                GeminiLiveProtocol.MODALITY_TEXT
            } else {
                GeminiLiveProtocol.MODALITY_AUDIO
            }
            val config = RealtimeSessionConfig(
                apiKey = apiKey,
                model = model,
                systemInstruction = RealtimePrompts.SYSTEM,
                responseModality = modality,
            )
            coordinator.startSession()
            val sessionId = coordinator.currentSessionId()
            val owner = "realtime:$sessionId"
            if (!executionGate.tryAcquire(owner)) {
                coordinator.endSession()
                liveReservation.release(lease)
                failStartLocked("当前有任务或实时会话正在进行，请先结束后再开启实时会话")
                return false
            }
            currentSessionId = sessionId
            gateOwnerId = owner
            liveLease = lease
            endingTracker = null
            endingSessionId = ""
            sessionDeadlineElapsedMs = elapsedRealtimeClock() +
                minOf(SESSION_TIMEOUT_MS, AgentLoopPolicy.TASK_MAX_DURATION_MS).coerceAtLeast(0L)
            val newMachine = RealtimeSessionStateMachine(
                timeoutMs = SESSION_TIMEOUT_MS,
                maxReconnects = MAX_RECONNECTS,
                now = clock,
            )
            newMachine.start()
            machine = newMachine
            currentConfig = config
            sessionCleaned = false
            foregroundReady = false
            connectedAtMs = null
            takeOver.clear()
            latestSnapshot = null
            blockedScreen = null
            sensitiveFieldPage = false
            lastSummaryKey = null
            lastModelNoticeKey = null
            framePolicy.reset()
            audioPlayer = if (modality == GeminiLiveProtocol.MODALITY_AUDIO) {
                RealtimeAudioPlayer(onError = { message ->
                    scope.launch { onAudioPlayerError(message) }
                })
            } else {
                null
            }
            _state.value = RealtimeUiState(
                status = LiveSessionStatus.CONNECTING,
                startedAt = now,
                model = model,
                outputAudio = modality == GeminiLiveProtocol.MODALITY_AUDIO,
                screenStatus = "正在连接 Gemini Live…",
            )
            // M3/M8: foreground-service start is session-scoped; capture only starts after the
            // service confirms it was promoted to foreground for this exact session id.
            if (!RealtimeForegroundService.start(appContext, sessionId, "正在连接")) {
                finishSession(
                    newMachine,
                    LiveSessionStatus.FAILED,
                    LiveEndReason.ERROR,
                    "无法启动前台麦克风服务，已结束会话",
                )
                return false
            }
            val channel = Channel<LiveCallCoordinator.QueuedBatch>(capacity = TOOL_QUEUE_CAPACITY)
            val sessionGeneration = coordinator.currentSessionGeneration()
            val instance = SessionInstance(sessionId, sessionGeneration, channel)
            currentInstance = instance
            instance.workerJob = scope.launch { runToolWorker(instance) }
            openSessionLocked(config, newMachine)
            timerJob = scope.launch { runTimer() }
            screenJob = scope.launch { runScreenLoop() }
            Log.i(TAG, "session started model=${LiveLog.safeModelName(model)} modality=$modality")
            return true
        }
    }

    private fun startingOrActiveLocked(): Boolean {
        val m = machine
        return m != null && m.isActive
    }

    private fun failStartLocked(message: String) {
        _state.update { it.copy(error = message) }
    }

    fun stopByUser() = stopWithReason(LiveEndReason.USER_STOP)

    /**
     * Notification stop action carrying the session id it was created for: a stale notification
     * from an old session must never stop a newly started session (M3/M8).
     */
    fun stopByNotification(sessionId: String? = null) {
        // M5: stopping requires a valid owning session id; a stale/missing id never stops a session.
        if (sessionId.isNullOrBlank()) return
        val matches = synchronized(lock) { !sessionCleaned && currentSessionId == sessionId }
        if (!matches) return
        stopWithReason(LiveEndReason.USER_STOP)
    }

    fun stopByReturnToApp() = stopWithReason(LiveEndReason.RETURN_TO_APP)

    /** True when [sessionId] is the currently active session (foreground service / notification guard). */
    fun isSessionActive(sessionId: String?): Boolean = synchronized(lock) {
        !sessionCleaned && sessionId != null && currentSessionId == sessionId &&
            machine?.state?.value?.isActive == true
    }

    fun onForegroundServiceReady(sessionId: String?) {
        val m: RealtimeSessionStateMachine
        val slot: SessionSlot?
        synchronized(lock) {
            if (sessionCleaned || sessionId == null || currentSessionId != sessionId) return
            val current = machine ?: return
            if (!current.isActive) return
            foregroundReady = true
            m = current
            slot = activeSlot
        }
        Log.i(TAG, "foreground service ready generation=${slot?.connectionGeneration ?: 0L}")
        if (m.state.value.status == LiveSessionStatus.ACTIVE && slot != null) {
            scope.launch { maybeStartCapture(m, slot) }
        }
    }

    fun onForegroundServiceFailed(detail: String, sessionId: String? = null) {
        val m: RealtimeSessionStateMachine?
        synchronized(lock) {
            if (sessionCleaned) return
            if (sessionId != null && sessionId != currentSessionId) return
            m = machine
        }
        if (m != null && m.isActive) {
            finishSession(m, LiveSessionStatus.FAILED, LiveEndReason.ERROR, "前台服务启动失败：$detail")
        } else if (synchronized(lock) { !sessionCleaned }) {
            finishSession(m, LiveSessionStatus.FAILED, LiveEndReason.ERROR, "前台服务启动失败：$detail")
        }
    }

    /** Foreground service destroyed by the system; only affects the session that owns it. */
    fun onForegroundServiceStopped(sessionId: String?) {
        val m: RealtimeSessionStateMachine?
        synchronized(lock) {
            if (sessionCleaned || sessionId == null || sessionId != currentSessionId) return
            m = machine
        }
        if (m != null && m.isActive) {
            finishSession(m, LiveSessionStatus.FAILED, LiveEndReason.ERROR, "前台麦克风服务被系统销毁")
        }
    }

    /** Used after "clear all local data": stop any session and reset in-memory Live state. */
    fun resetAfterDataCleared() {
        val m = syncMachine()
        if (m != null && m.isActive) {
            finishSession(m, LiveSessionStatus.ENDED, LiveEndReason.USER_STOP, null)
        }
        val owner: String?
        var sessionId: String?
        var lease: LiveSessionReservation.Lease?
        synchronized(lock) {
            owner = gateOwnerId
            gateOwnerId = null
            lease = liveLease
            liveLease = null
            sessionId = currentSessionId.takeIf { it.isNotBlank() }
            if (!sessionCleaned) {
                sessionCleaned = true
                generation.incrementAndGet()
                coordinator.endSession()
                sessionDeadlineElapsedMs = null
                currentSessionId = ""
                latestSnapshot = null
                blockedScreen = null
                sensitiveFieldPage = false
                lastSummaryKey = null
                lastModelNoticeKey = null
                currentConfig = null
                activeSlot = null
                foregroundReady = false
                connectedAtMs = null
                currentInstance?.channel?.close()
                currentInstance = null
                takeOver.clear()
                framePolicy.reset()
            }
        }
        // B1: cross-manager cancellation outside the session lock.
        confirmationManager.cancelWhere { it.source == ConfirmationSource.LIVE_REALTIME }
        sessionId?.let { runCatching { RealtimeForegroundService.stop(appContext, it) } }
        owner?.let { executionGate.release(it) }
        lease?.let { liveReservation.release(it) }
        _state.value = RealtimeUiState()
    }

    private fun stopWithReason(reason: LiveEndReason) {
        val m = syncMachine()
        if (m == null || !m.isActive) return
        finishSession(m, LiveSessionStatus.ENDED, reason, null)
    }

    private fun syncMachine(): RealtimeSessionStateMachine? = synchronized(lock) { machine }

    private fun openSessionLocked(config: RealtimeSessionConfig, m: RealtimeSessionStateMachine) {
        val sessionGeneration: Long
        val sessionId: String
        val instance: SessionInstance?
        synchronized(lock) {
            // H4: validate the state machine/instance BEFORE reading session identity or any
            // cross-manager cancellation, so a stale caller cannot touch a newer session.
            if (machine !== m || !m.isActive || sessionCleaned) return
            sessionGeneration = coordinator.currentSessionGeneration()
            sessionId = coordinator.currentSessionId()
            instance = currentInstance
        }
        confirmationManager.cancelWhere {
            it.source == ConfirmationSource.LIVE_REALTIME && it.sessionId == sessionId
        }
        val slot = SessionSlot()
        slot.sessionGeneration = sessionGeneration
        val listener = buildListener(m, slot, instance)
        val session = sessionFactory?.invoke(config, listener)
            ?: GeminiLiveSession(client, config, listener, AgentTools.specs)
        slot.session = session
        val accepted = synchronized(lock) {
            if (machine !== m || !m.isActive || sessionCleaned || currentInstance !== instance) {
                false
            } else {
                // H2: generation is opened only after the machine/session ownership check, in the
                // same lock that installs the slot.
                val connectionGeneration = coordinator.openConnection(sessionGeneration)
                slot.connectionGeneration = connectionGeneration
                val previous = currentSession
                currentSession = session
                activeSlot = slot
                currentConfig = config
                connectedAtMs = null
                framePolicy.reset()
                lastSummaryKey = null
                lastModelNoticeKey = null
                latestSnapshot = null
                blockedScreen = null
                sensitiveFieldPage = false
                if (previous != null && previous !== session) runCatching { previous.close() }
                true
            }
        }
        if (!accepted) {
            runCatching { session.close() }
            return
        }
        connectTimeoutJob?.cancel()
        connectTimeoutJob = scope.launch {
            delay(SETUP_TIMEOUT_MS)
            val timedOut = synchronized(lock) {
                val waiting = machine === m && currentSession === session && activeSlot === slot && !sessionCleaned &&
                    coordinator.isCurrent(slot.sessionGeneration, slot.connectionGeneration) &&
                    (m.state.value.status == LiveSessionStatus.CONNECTING ||
                        m.state.value.status == LiveSessionStatus.RECONNECTING)
                if (waiting) session else null
            }
            if (timedOut != null) {
                runCatching { timedOut.close() }
                handleDisconnected(m, "连接超时", slot)
            }
        }
        session.connect()
        Log.i(TAG, "connection opened generation=${slot.connectionGeneration}")
    }

    private fun buildListener(
        m: RealtimeSessionStateMachine,
        slot: SessionSlot,
        instance: SessionInstance?,
    ): RealtimeSession.Listener =
        object : RealtimeSession.Listener {
            override fun onStateChanged(state: RealtimeConnectionState) {
                if (!isCurrent(m, slot, instance)) return
                when (state) {
                    RealtimeConnectionState.CONNECTED -> handleConnected(m, slot)
                    RealtimeConnectionState.FAILED -> handleDisconnected(m, detailFor(slot) ?: "连接失败", slot)
                    RealtimeConnectionState.CLOSED -> handleDisconnected(m, detailFor(slot) ?: "连接已关闭", slot)
                    else -> Unit
                }
            }

            override fun onError(message: String, fatal: Boolean) {
                if (!isCurrent(m, slot, instance)) return
                if (fatal) {
                    slot.lastError = message
                } else {
                    _state.update { if (it.isActive) it.copy(notice = message) else it }
                }
            }

            override fun onAudio(pcm16: ByteArray) {
                // H4: only enqueue into the player owned by the still-current session instance.
                val player = synchronized(lock) {
                    if (!isCurrentLocked(m, slot, instance)) return
                    audioPlayer
                }
                player?.enqueue(pcm16)
            }

            override fun onTranscript(role: RealtimeTranscriptRole, text: String, finished: Boolean) {
                if (!isCurrent(m, slot, instance)) return
                // H3: unrelated inbound events never confirm tool receipt delivery.
                handleTranscript(role, text, finished)
            }

            override fun onText(text: String) {
                if (!isCurrent(m, slot, instance)) return
                handleModelText(text)
            }

            override fun onToolCall(calls: List<RealtimeToolCall>) {
                // H3: no delivery confirmation before session/connection/instance verification.
                // H2: verify session/instance/connection and enqueue into the captured session's
                // Channel in the SAME synchronized boundary; a late callback from an old connection
                // can never enqueue into a new session or touch its worker.
                var rejected: List<RealtimeToolCall> = emptyList()
                var rejectDetail: String? = null
                val failure = synchronized(lock) {
                    if (!isCurrentLocked(m, slot, instance)) return
                    if (instance == null) return
                    when (val result = coordinator.tryEnqueue(calls, slot.sessionGeneration, slot.connectionGeneration)) {
                        is LiveCallCoordinator.EnqueueResult.Accepted -> {
                            if (instance.channel.trySend(result.batch).isSuccess) {
                                null
                            } else {
                                // M13: roll back the active-id reservation of calls that never
                                // reached the worker, so queue congestion cannot leak the budget.
                                coordinator.rollbackEnqueue(
                                    slot.sessionGeneration,
                                    slot.connectionGeneration,
                                    result.batch.calls.map { it.id },
                                )
                                rejected = result.batch.calls
                                rejectDetail = "queue_full"
                                "queue_full"
                            }
                        }
                        is LiveCallCoordinator.EnqueueResult.Rejected ->
                            if (result.reason == "stale_connection") null else {
                                rejected = calls
                                rejectDetail = result.reason
                                result.detail
                            }
                    }
                }
                if (failure != null) {
                    _state.update {
                        if (!it.isActive) it else it.copy(notice = "工具调用未被接受：$failure")
                    }
                    Log.i(TAG, "tool_enqueue_rejected count=${calls.size} reason=${rejectDetail ?: "limit"}")
                    if (rejected.isNotEmpty()) {
                        val responses = rejected.map { call ->
                            LiveToolOutcome(
                                callId = call.id,
                                name = call.name,
                                ok = false,
                                status = LiveToolOutcome.STATUS_ERROR,
                                message = "工具调用未被接受：$failure（未执行，请稍后重试）",
                                screenSummary = null,
                                screenSnapshot = null,
                                nonRetryable = false,
                            ).toFunctionResponse()
                        }
                        val targetSession = synchronized(lock) {
                            if (isCurrentLocked(m, slot, instance)) slot.session else null
                        }
                        runCatching { targetSession?.sendToolResponse(responses) }
                    }
                }
            }

            override fun onToolCallCancelled(ids: List<String>) {
                var newly: Set<String> = emptySet()
                var sessionId = ""
                synchronized(lock) {
                    if (!isCurrentLocked(m, slot, instance)) return
                    newly = coordinator.cancel(ids, slot.sessionGeneration, slot.connectionGeneration)
                    sessionId = instance?.sessionId ?: ""
                }
                // B1: cross-manager cancellation happens OUTSIDE the session lock and re-verifies
                // the frozen session id + cancelled call ids inside ConfirmationManager.
                if (newly.isNotEmpty()) {
                    confirmationManager.cancelWhere {
                        it.source == ConfirmationSource.LIVE_REALTIME &&
                            it.sessionId == sessionId &&
                            it.requestId in newly
                    }
                }
                Log.i(TAG, "toolCallCancellation count=${ids.size} cancelled=${newly.size}")
            }

            override fun onInterrupted() {
                val player = synchronized(lock) {
                    if (!isCurrentLocked(m, slot, instance)) return
                    audioPlayer
                }
                handleInterrupted(player)
            }

            override fun onTurnComplete() {
                if (!isCurrent(m, slot, instance)) return
                handleTurnComplete()
            }
        }

    private fun detailFor(slot: SessionSlot): String? = slot.lastError

    private fun isCurrent(
        m: RealtimeSessionStateMachine,
        slot: SessionSlot,
        instance: SessionInstance? = null,
    ): Boolean = synchronized(lock) { isCurrentLocked(m, slot, instance) }

    private fun isCurrentLocked(
        m: RealtimeSessionStateMachine,
        slot: SessionSlot,
        instance: SessionInstance? = null,
    ): Boolean =
        machine === m && currentSession === slot.session && !sessionCleaned &&
            coordinator.isCurrent(slot.sessionGeneration, slot.connectionGeneration) &&
            (instance == null || currentInstance === instance)

    /**
     * Atomically verifies the slot is still current and transitions CONNECTING/RECONNECTING ->
     * ACTIVE under [lock], so a concurrent stop/timeout can never be overwritten by a late callback.
     */
    private fun handleConnected(m: RealtimeSessionStateMachine, slot: SessionSlot) {
        val connected = synchronized(lock) {
            if (machine !== m || currentSession !== slot.session || sessionCleaned) return
            if (!coordinator.isCurrent(slot.sessionGeneration, slot.connectionGeneration)) return
            if (!m.onConnected()) return
            connectTimeoutJob?.cancel()
            connectTimeoutJob = null
            connectedAtMs = clock()
            _state.update {
                if (!it.isActive) it else it.copy(
                    status = LiveSessionStatus.ACTIVE,
                    error = null,
                    notice = null,
                    screenStatus = "正在同步画面…",
                )
            }
            true
        }
        if (!connected) return
        val sessionId = synchronized(lock) { currentSessionId }
        RealtimeForegroundService.update(appContext, sessionId, "实时会话进行中 · 音频不保存")
        scope.launch { maybeStartCapture(m, slot) }
        Log.i(TAG, "session connected generation=${slot.connectionGeneration}")
    }

    /** Capture requires both the foreground-service handshake and a current ACTIVE connection. */
    private suspend fun maybeStartCapture(m: RealtimeSessionStateMachine, slot: SessionSlot) {
        val shouldStart = synchronized(lock) {
            machine === m && currentSession === slot.session && !sessionCleaned &&
                m.state.value.status == LiveSessionStatus.ACTIVE &&
                coordinator.isCurrent(slot.sessionGeneration, slot.connectionGeneration) &&
                foregroundReady
        }
        if (shouldStart) ensureCapture(m, slot)
    }

    private suspend fun ensureCapture(m: RealtimeSessionStateMachine, slot: SessionSlot) {
        var startError: String? = null
        synchronized(lock) {
            if (machine !== m || m.state.value.status != LiveSessionStatus.ACTIVE || sessionCleaned) return
            if (!coordinator.isCurrent(slot.sessionGeneration, slot.connectionGeneration)) return
            if (!foregroundReady) return
            if (inputPausedForTyping) return
            if (audioCapture?.isRunning == true) return
            val capture = RealtimeAudioCapture(
                onAudio = { bytes ->
                    val active = synchronized(lock) {
                        if (machine === m && m.state.value.status == LiveSessionStatus.ACTIVE &&
                            coordinator.isCurrent(slot.sessionGeneration, slot.connectionGeneration) &&
                            foregroundReady && currentSession === slot.session && !inputPausedForTyping
                        ) {
                            currentSession
                        } else {
                            null
                        }
                    }
                    active?.sendAudio(bytes)
                },
                onError = { message ->
                    scope.launch {
                        if (machine === m && m.isActive) {
                            finishSession(m, LiveSessionStatus.FAILED, LiveEndReason.ERROR, "麦克风不可用：$message")
                        }
                    }
                },
            )
            startError = capture.start()
            if (startError == null) {
                audioCapture = capture
            }
        }
        if (startError != null) {
            finishSession(m, LiveSessionStatus.FAILED, LiveEndReason.ERROR, "无法启动麦克风：$startError")
        }
    }

    private fun handleDisconnected(m: RealtimeSessionStateMachine, detail: String, slot: SessionSlot) {
        var transition: ReconnectTransition? = null
        var capture: RealtimeAudioCapture? = null
        var deadSession: RealtimeSession? = null
        var needsUncertain = false
        var player: RealtimeAudioPlayer? = null
        var instance: SessionInstance? = null
        var sid = ""
        var needsCancelConfirmation = false
        synchronized(lock) {
            if (machine !== m || currentSession !== slot.session || sessionCleaned) return
            if (!coordinator.isCurrent(slot.sessionGeneration, slot.connectionGeneration)) return
            if (!m.isActive) return
            instance = currentInstance
            sid = instance?.sessionId ?: currentSessionId
            val transitionResult = m.onDisconnected(detail)
            transition = transitionResult
            if (transitionResult is ReconnectTransition.Reconnect) {
                coordinator.closeConnection(slot.sessionGeneration, slot.connectionGeneration)
                needsCancelConfirmation = true
                if (instance != null) {
                    while (true) {
                        val drained = instance.channel.tryReceive().getOrNull() ?: break
                        coordinator.completeBatch(
                            drained.sessionGeneration,
                            drained.connectionGeneration,
                            drained.calls.map { it.id },
                        )
                    }
                }
                if (instance?.deliveryTracker?.onConnectionLost() == true) {
                    needsUncertain = true
                }
                capture = audioCapture
                audioCapture = null
                player = audioPlayer
                deadSession = currentSession
                currentSession = null
                activeSlot = null
                connectedAtMs = null
                framePolicy.reset()
                lastSummaryKey = null
                lastModelNoticeKey = null
                latestSnapshot = null
                blockedScreen = null
                sensitiveFieldPage = false
                // M14: user take-over is bound to the full Live session lifecycle; a reconnect
                // must NOT clear it. It is only cleared when the selector is left (observe) or the
                // session ends.
            }
        }
        // B1: cross-manager cancellation outside the session lock, re-verified by session id.
        if (needsCancelConfirmation && sid.isNotBlank()) {
            confirmationManager.cancelWhere {
                it.source == ConfirmationSource.LIVE_REALTIME && it.sessionId == sid
            }
        }
        when (val tr = transition) {
            null, ReconnectTransition.None -> Unit
            is ReconnectTransition.Reconnect -> {
                runCatching { capture?.stop() }
                runCatching { deadSession?.close() }
                // H4: every shared-state side effect is gated on the frozen instance still owning
                // the session; old teardown can never flush, notify or overwrite a newer session.
                val stillOwned = synchronized(lock) {
                    machine === m && !sessionCleaned && currentInstance === instance
                }
                if (!stillOwned) return
                runCatching { player?.flush() }
                if (needsUncertain) markToolReceiptUncertainFor(instance)
                _state.update {
                    if (!it.isActive) it else it.copy(
                        status = LiveSessionStatus.RECONNECTING,
                        error = "连接断开（$detail），${tr.delayMs / 1000} 秒后重连（${tr.attempt}/$MAX_RECONNECTS）",
                        screenStatus = "正在重连…",
                    )
                }
                if (sid.isNotBlank() && isSessionActive(sid)) {
                    RealtimeForegroundService.update(appContext, sid, "重连中（${tr.attempt}/$MAX_RECONNECTS）")
                }
                synchronized(lock) {
                    if (machine === m && !sessionCleaned && currentInstance === instance) {
                        val config = currentConfig
                        reconnectJob?.cancel()
                        reconnectJob = scope.launch {
                            delay(tr.delayMs)
                            val stillWaiting = synchronized(lock) {
                                machine === m && m.state.value.status == LiveSessionStatus.RECONNECTING &&
                                    !sessionCleaned && currentSession == null && currentInstance === instance
                            }
                            if (!stillWaiting || config == null) return@launch
                            openSessionLocked(config, m)
                        }
                    }
                }
                Log.i(TAG, "session disconnected reconnectAttempt=${tr.attempt}")
            }
            is ReconnectTransition.Ended -> {
                finishSession(m, LiveSessionStatus.FAILED, tr.reason, tr.message ?: detail)
            }
        }
    }

    /** H4: marks only the frozen session instance's tracker uncertain and updates UI if current. */
    private fun markToolReceiptUncertainFor(instance: SessionInstance?) {
        val tracker = instance?.deliveryTracker ?: return
        synchronized(lock) {
            tracker.markUncertain()
            if (currentInstance === instance && !sessionCleaned) {
                coordinator.clearAdvertisedSnapshot()
                _state.update {
                    if (!it.isActive) it else it.copy(
                        toolResultUncertain = true,
                        toolStatus = null,
                        notice = LiveReceiptPolicy.uncertainNotice(),
                    )
                }
            }
        }
        Log.i(TAG, "tool_receipt_uncertain")
    }

    private suspend fun runTimer() {
        while (currentCoroutineContext().isActive) {
            delay(TIMER_TICK_MS)
            val m = machine ?: break
            if (!m.isActive) break
            val now = clock()
            // H7-03: the frozen elapsedRealtime deadline is authoritative even across deep sleep
            // where the nanoTime-derived state-machine clock drifts.
            val frozenDeadline = sessionDeadlineElapsedMs
            if (m.checkTimeout(now) ||
                (frozenDeadline != null && elapsedRealtimeClock() >= frozenDeadline)
            ) {
                finishSession(m, LiveSessionStatus.ENDED, LiveEndReason.TIMEOUT, null)
                break
            }
            // M3: if the foreground service never acknowledged promotion, fail instead of running
            // without recorder protection.
            val readyDeadline = synchronized(lock) {
                val connected = connectedAtMs
                m.state.value.status == LiveSessionStatus.ACTIVE && !foregroundReady &&
                    connected != null && now - connected > FOREGROUND_READY_TIMEOUT_MS
            }
            if (readyDeadline) {
                finishSession(m, LiveSessionStatus.FAILED, LiveEndReason.ERROR, "前台麦克风服务未就绪，已结束会话")
                break
            }
            val elapsed = m.elapsedMs(now)
            _state.update { if (it.isActive) it.copy(elapsedMs = elapsed) else it }
        }
    }

    private suspend fun runScreenLoop() {
        var lastPollAt = 0L
        var lastChangeVersion = -1L
        while (currentCoroutineContext().isActive) {
            delay(POLL_TICK_MS)
            val m = machine ?: break
            if (!m.isActive) break
            if (m.state.value.status != LiveSessionStatus.ACTIVE || !foregroundReady) {
                lastPollAt = 0L
                continue
            }
            val service = DroidCueAccessibilityService.instance
            if (service == null || !service.isConnected()) {
                delay(POLL_TICK_MS)
                continue
            }
            val session = synchronized(lock) { currentSession } ?: continue
            val now = clock()
            val version = service.screenChangeVersion()
            if (!LiveScreenPollPolicy.shouldPoll(lastPollAt, now, lastChangeVersion, version)) continue
            val changed = lastChangeVersion != -1L && version != lastChangeVersion
            lastPollAt = now
            lastChangeVersion = version
            val foreground = withContext(Dispatchers.Main.immediate) { service.currentForegroundPackage() }
            if (foreground == appContext.packageName) {
                // N4-M03: even though self-screen capture stops early, keep observing the real
                // window list so a chooser covering DroidCue is still recognized, and a receiver
                // after the chooser disappears can release take-over.
                if (takeOver.active) observeTakeOverOnSelf(service, now)
                markSelfPaused(session)
                continue
            }
            try {
                pollScreen(m, session)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "screen poll failed: ${e.javaClass.simpleName}")
            }
            if (changed) delay(LiveScreenPollPolicy.CHANGED_POLL_MS)
        }
    }

    private suspend fun pollScreen(m: RealtimeSessionStateMachine, session: RealtimeSession) {
        val service = DroidCueAccessibilityService.instance ?: return
        if (!service.isConnected()) return
        val now = clock()
        when (val tree = service.captureSnapshot(
            includeScreenshot = false,
            skipScreenshot = true,
            blockSelfPackage = appContext.packageName,
        )) {
            is CaptureResult.Blocked -> {
                markBlocked(LiveBlock(tree.code, tree.message, tree.packageName), session)
            }
            is CaptureResult.Error -> markScreenUnavailable(tree.message, session)
            is CaptureResult.Ok -> {
                val snap = tree.snapshot
                if (snap.sensitiveScanIncomplete) {
                    markScreenUnavailable(ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE, session)
                    return
                }
                if (takeOver.active) {
                    // H8: independent session take-over state; stays paused while the system/OEM
                    // chooser is visible regardless of the chooser package name.
                    val stillPaused = takeOver.observe(
                        packageName = snap.packageName,
                        windowPackages = snap.windowPackages,
                        chooserUiHint = LiveTakeOverState.looksLikeChooserUi(snap.pageText),
                        now = now,
                        windowReadOk = snap.windowsReadOk,
                        selfPackage = appContext.packageName,
                    )
                    if (stillPaused) {
                        updateScreenStatus("等待你在系统选择器中完成选择…")
                        return
                    }
                    clearTakeOverState()
                }
                val info = ScreenFrameInfo(
                    packageName = snap.packageName,
                    fingerprint = snap.fingerprint,
                    hasSensitiveField = snap.hasSensitiveField,
                    hardProtected = ProtectedApps.isHardProtected(snap.packageName) ||
                        snap.windowPackages.any { ProtectedApps.isHardProtected(it) },
                    sensitiveApp = ProtectedApps.isSensitive(snap.packageName) ||
                        snap.windowPackages.any { ProtectedApps.isSensitive(it) },
                    secureBlocked = snap.secureBlocked,
                )
                when (framePolicy.decide(now, info).kind) {
                    FrameDecisionKind.BLOCKED_PROTECTED -> markBlocked(
                        LiveBlock(
                            LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
                            "微信（com.tencent.mm）硬保护",
                            blockedPackageOf(snap, protected = true),
                        ),
                        session,
                    )
                    FrameDecisionKind.BLOCKED_SENSITIVE_APP -> markBlocked(
                        LiveBlock(
                            LiveToolOutcome.STATUS_BLOCKED_SENSITIVE,
                            "敏感 App 默认禁止自动读取与操作",
                            blockedPackageOf(snap, protected = false),
                        ),
                        session,
                    )
                    FrameDecisionKind.PAUSED_SENSITIVE_PAGE -> markSensitivePage(session)
                    FrameDecisionKind.SKIP -> Unit
                    FrameDecisionKind.SEND_FRAME, FrameDecisionKind.SEND_SUMMARY_ONLY -> {
                        captureAndSendFrame(m, session, service, snap, now)
                    }
                }
            }
        }
    }

    private fun isSelfScreen(packageName: String, windowPackages: List<String>): Boolean =
        packageName == appContext.packageName || appContext.packageName in windowPackages

    /**
     * N4-M03: reads real window metadata even while the active foreground is DroidCue itself (or
     * self capture returned early). A failed/partial window read stays fail-closed inside
     * LiveTakeOverState; a recognized chooser window keeps take-over paused.
     */
    private suspend fun observeTakeOverOnSelf(service: DroidCueAccessibilityService, now: Long): Boolean {
        if (!takeOver.active) return false
        val observed = withContext(Dispatchers.Main.immediate) {
            runCatching {
                val foreground = service.currentForegroundPackage()
                // H5-06: explicit window-list read result; failure is never treated as chooser gone.
                val read = service.readVisibleWindowPackages()
                foreground to read
            }.getOrNull()
        }
        val foreground = observed?.first?.takeIf { it.isNotBlank() } ?: appContext.packageName
        val readOk = observed != null && observed.second.readOk
        val windows = if (readOk) observed!!.second.packages else emptyList()
        val stillPaused = takeOver.observe(
            packageName = foreground,
            windowPackages = windows,
            chooserUiHint = false,
            now = now,
            windowReadOk = readOk,
            selfPackage = appContext.packageName,
        )
        if (!stillPaused) clearTakeOverState()
        return stillPaused
    }

    /**
     * Reuses the tree snapshot from the poll (M12) and captures only the screenshot, re-verifying
     * lock / protected / sensitive / window-version / self state before and after the async
     * capture, then re-checks [LiveFrameGuard] right before upload. No stale snapshot is ever
     * uploaded or attached to a receipt.
     */
    private suspend fun captureAndSendFrame(
        m: RealtimeSessionStateMachine,
        session: RealtimeSession,
        service: DroidCueAccessibilityService,
        treeSnapshot: dev.droidcue.app.accessibility.UiSnapshot,
        now: Long,
    ) {
        val sessionGeneration = activeSlot?.sessionGeneration ?: coordinator.currentSessionGeneration()
        val connectionGeneration = activeSlot?.connectionGeneration ?: coordinator.currentConnectionGeneration()
        val windowVersionBefore = treeSnapshot.windowVersion
        val contentVersionBefore = treeSnapshot.contentVersion
        val result = service.captureScreenshotForSnapshot(
            treeSnapshot,
            FRAME_MAX_SIDE,
            blockSelfPackage = appContext.packageName,
        )
        when (result) {
            is CaptureResult.Blocked -> {
                markBlocked(LiveBlock(result.code, result.message, result.packageName), session)
                return
            }
            is CaptureResult.Error -> {
                markScreenUnavailable(result.message, session)
                return
            }
            is CaptureResult.Ok -> {
                val snap = result.snapshot
                if (snap.sensitiveScanIncomplete) {
                    markScreenUnavailable(ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE, session)
                    return
                }
                if (takeOver.active) {
                    updateScreenStatus("等待你在系统选择器中完成选择…")
                    return
                }
                if (snap.hasSensitiveField) {
                    markSensitivePage(session)
                    return
                }
                // H5: re-verify window package/lock/sensitive state after the async screenshot and
                // right before uploading anything; discard the frame on any switch or uncertainty.
                // M-08: attribution comes ONLY from the live frame safety state (the package that
                // actually caused the block), never from the pre-screenshot snapshot.
                val guardBlock = LiveFrameGuard.block(
                    expectedPackage = snap.packageName,
                    expectedWindowVersion = windowVersionBefore,
                    expectedContentVersion = contentVersionBefore,
                    state = service.liveFrameSafetyState(),
                    selfPackage = appContext.packageName,
                )
                if (guardBlock != null) {
                    when (guardBlock.code) {
                        LiveFrameGuard.REASON_DEVICE_LOCKED,
                        LiveFrameGuard.REASON_PROTECTED,
                        LiveFrameGuard.REASON_SENSITIVE_APP -> markBlocked(guardBlock, session)
                        LiveFrameGuard.REASON_SENSITIVE_FIELD -> markSensitivePage(session)
                        LiveFrameGuard.REASON_SELF_APP -> markSelfPaused(session)
                        LiveFrameGuard.REASON_SCAN_INCOMPLETE -> markScreenUnavailable(guardBlock.message, session)
                        else -> {
                            framePolicy.reset()
                            updateScreenStatus("界面切换中，已丢弃本帧")
                        }
                    }
                    return
                }
                val current = synchronized(lock) {
                    machine === m && currentSession === session && !sessionCleaned &&
                        coordinator.isCurrent(sessionGeneration, connectionGeneration) && foregroundReady
                }
                if (!current || m.state.value.status != LiveSessionStatus.ACTIVE) return
                val frameSent = if (snap.secureState == dev.droidcue.app.safety.SecureScreenState.ALLOWED &&
                    snap.screenshotBase64 != null
                ) {
                    session.sendFrame(snap.screenshotBase64)
                } else {
                    false
                }
                val screen = LiveScreenSummary.fromSnapshot(snap)
                latestSnapshot = screen
                blockedScreen = null
                sensitiveFieldPage = false
                // H5: the advertised observation identity also includes window + content versions
                // so silent WebView/Canvas/content changes never reuse the previous snapshot id.
                val summaryKey = "${snap.packageName}|${snap.windowPackages.joinToString(",")}|" +
                    "${snap.fingerprint}|${snap.secureState.name}|${snap.windowVersion}|${snap.contentVersion}"
                if (summaryKey != lastSummaryKey) {
                    val sent = session.sendText(RealtimePrompts.screenObservation(screen.summary))
                    if (sent) {
                        lastSummaryKey = summaryKey
                        coordinator.updateAdvertisedSnapshot(sessionGeneration, connectionGeneration, screen)
                    }
                }
                lastModelNoticeKey = null
                framePolicy.onSent(now, LiveFramePolicy.infoFor(screen))
                val status = when {
                    snap.secureState == dev.droidcue.app.safety.SecureScreenState.SECURE_BLOCKED ->
                        "FLAG_SECURE 页面：仅同步界面树，不发送截图"
                    snap.secureState == dev.droidcue.app.safety.SecureScreenState.UNPROBED ->
                        "页面未探测截屏能力：仅同步界面树，禁止坐标动作"
                    frameSent -> "画面与界面已同步"
                    else -> "界面已同步（未发送截图）"
                }
                updateScreenStatus(status, clearNotice = true)
            }
        }
    }

    private fun blockedPackageOf(snapshot: dev.droidcue.app.accessibility.UiSnapshot, protected: Boolean): String {
        val candidates = buildList {
            if (snapshot.packageName.isNotBlank()) add(snapshot.packageName)
            addAll(snapshot.windowPackages)
        }
        return candidates.firstOrNull { pkg ->
            if (protected) ProtectedApps.isHardProtected(pkg) else ProtectedApps.isSensitive(pkg)
        } ?: snapshot.packageName
    }

    private fun markBlocked(block: LiveBlock, session: RealtimeSession) {
        latestSnapshot = null
        blockedScreen = block
        sensitiveFieldPage = false
        framePolicy.reset()
        lastSummaryKey = null
        coordinator.clearAdvertisedSnapshot()
        val code = block.code
        val local = when (code) {
            LiveToolOutcome.STATUS_BLOCKED_PROTECTED -> "当前应用受保护（微信硬保护），已暂停画面与操作"
            LiveToolOutcome.STATUS_BLOCKED_SENSITIVE -> "当前应用属于敏感 App，已暂停画面与操作"
            ScreenAccessPolicy.CODE_DEVICE_LOCKED -> "设备已锁屏，已暂停读取与操作"
            else -> "当前界面已暂停读取与操作"
        }
        updateScreenStatus(local, notice = local)
        sendModelNotice(
            session,
            key = "blocked:$code",
            text = "当前界面受保护、已锁屏或无法安全读取，DroidCue 已暂停读取画面与界面，无法操作。请让用户切回普通应用并解锁后再继续。",
        )
        Log.i(TAG, "screen blocked code=$code target=${LiveLog.auditTargetOrUnknown(block.packageName)}")
    }

    private fun clearTakeOverState() {
        takeOver.clear()
        if (blockedScreenCode == LiveToolOutcome.STATUS_TAKE_OVER) {
            blockedScreen = null
        }
        coordinator.clearAdvertisedSnapshot()
        framePolicy.reset()
        lastSummaryKey = null
        updateScreenStatus("已离开系统选择器，继续同步画面")
    }

    /** DroidCue's own UI is never captured/uploaded, but navigation tools (launch_app/open_url) stay usable. */
    private fun markSelfPaused(session: RealtimeSession) {
        latestSnapshot = null
        if (!takeOver.active) {
            blockedScreen = null
        }
        sensitiveFieldPage = false
        framePolicy.reset()
        lastSummaryKey = null
        coordinator.clearAdvertisedSnapshot()
        updateScreenStatus("DroidCue 自身界面不会被采集，请切换到目标应用")
        sendModelNotice(
            session,
            key = "self_app",
            text = "当前前台是 DroidCue 自身界面，DroidCue 不采集自身画面；请让用户切换到目标应用，或直接使用 launch_app 打开应用。",
        )
    }

    private fun markScreenUnavailable(message: String, session: RealtimeSession) {
        latestSnapshot = null
        blockedScreen = LiveBlock("screen_unavailable", message, "")
        sensitiveFieldPage = false
        framePolicy.reset()
        lastSummaryKey = null
        coordinator.clearAdvertisedSnapshot()
        val local = "读取屏幕失败：$message"
        updateScreenStatus(local, notice = local)
        sendModelNotice(
            session,
            key = "screen_unavailable",
            text = "当前界面无法安全读取，DroidCue 已暂停屏幕同步与操作。",
        )
    }

    private fun markSensitivePage(session: RealtimeSession) {
        latestSnapshot = null
        blockedScreen = null
        sensitiveFieldPage = true
        framePolicy.reset()
        lastSummaryKey = null
        coordinator.clearAdvertisedSnapshot()
        val local = "检测到密码/验证码输入页，已暂停读取画面与界面"
        updateScreenStatus(local, notice = local)
        sendModelNotice(
            session,
            key = "sensitive_page",
            text = "当前页面包含密码或验证码输入框，DroidCue 已暂停读取画面与界面，也不会输入或发送。请让用户自己完成这一步。",
        )
        Log.i(TAG, "screen paused sensitive_page")
    }

    private fun sendModelNotice(session: RealtimeSession, key: String, text: String) {
        if (lastModelNoticeKey == key) return
        if (session.sendText(RealtimePrompts.systemNotice(text))) {
            lastModelNoticeKey = key
        }
    }

    private fun updateScreenStatus(status: String, clearNotice: Boolean = false, notice: String? = null) {
        _state.update { st ->
            if (!st.isActive) return@update st
            st.copy(
                screenStatus = status,
                notice = when {
                    notice != null -> notice
                    clearNotice && !toolReceiptUncertain -> null
                    else -> st.notice
                },
            )
        }
    }

    private fun currentToolContext(batch: LiveCallCoordinator.QueuedBatch, callId: String): LiveToolContext {
        val rawSnap = batch.snapshot
        // DroidCue's own UI is a normal operable observation; secret controls are filtered from
        // the snapshot and refused at execution (SelfAppSafetyPolicy).
        val snap = rawSnap
        val sessionGeneration = batch.sessionGeneration
        val connectionGeneration = batch.connectionGeneration
        val takeOverActive = takeOver.active
        val currentBlock = blockedScreen ?: when {
            takeOverActive -> LiveBlock(
                LiveToolOutcome.STATUS_TAKE_OVER,
                "正在等待你在系统选择器中完成选择，自动操作已暂停",
                "",
            )
            else -> null
        }
        val blockedCode = currentBlock?.code
        val blockedMsg = currentBlock?.message
        // B1: freeze the owning instance/tracker so cancelCheck is lock-free (no session lock).
        val instanceAtStart = currentInstance
        val trackerAtStart = instanceAtStart?.deliveryTracker
        // H7-03: one frozen absolute deadline feeds confirmation, foreground restore, dispatch
        // and result acceptance; expiry is part of the lock-free cancellation predicate.
        val deadlineAt = liveToolDeadlineElapsedMs()
        return LiveToolContext(
            settings = settingsStore.state.value,
            snapshot = snap,
            blockedCode = blockedCode,
            blockedMessage = blockedMsg,
            blockedPackageName = currentBlock?.packageName.orEmpty(),
            block = currentBlock,
            sensitiveFieldPage = sensitiveFieldPage || snap?.hasSensitiveField == true ||
                snap?.sensitiveScanIncomplete == true,
            sessionId = batch.sessionId,
            connectionGeneration = connectionGeneration,
            approval = null,
            isCancelled = {
                // Lock-free (B1): evaluated by ConfirmationManager outside its lock.
                // M1: take-over is a distinct blocked state (blockedCode), never reported as cancel.
                coordinator.isCallCancelled(callId) ||
                    !coordinator.isCurrent(sessionGeneration, connectionGeneration) ||
                    !foregroundReady ||
                    trackerAtStart?.uncertain == true ||
                    currentInstance !== instanceAtStart ||
                    elapsedRealtimeClock() >= deadlineAt
            },
            deadlineElapsedMs = deadlineAt,
        )
    }

    /**
     * H5-02: every production Live tool call gets an explicit absolute deadline: the remaining
     * live-session budget (SESSION_TIMEOUT_MS = 10 minutes, same source as the state machine and
     * AgentLoopPolicy.TASK_MAX_DURATION_MS), converted into AgentEngine's monotonic clock domain.
     */
    /** H5-02 test seam: exercises the real production context construction path. */
    internal fun currentToolContextForTest(batch: LiveCallCoordinator.QueuedBatch, callId: String): LiveToolContext =
        currentToolContext(batch, callId)

    /** H7-03 test seam: current started session identity and connection generations. */
    internal fun currentSessionInfoForTest(): Triple<String, Long, Long>? = synchronized(lock) {
        val slot = activeSlot ?: return@synchronized null
        if (sessionCleaned || currentInstance == null) return@synchronized null
        Triple(currentSessionId, slot.sessionGeneration, slot.connectionGeneration)
    }

    /** H7-03 test seam: exercises the real production bridge/confirmation/restore path. */
    internal suspend fun handleLiveToolForTest(call: RealtimeToolCall, context: LiveToolContext): LiveToolOutcome =
        bridge.handle(call, context)

    internal fun liveToolDeadlineElapsedMs(): Long {
        // H7-03: a started session uses the single frozen elapsedRealtime-domain deadline (never
        // cross-converted from nanoTime, never shifted by deep sleep or reconnect).
        sessionDeadlineElapsedMs?.let { return it }
        return elapsedRealtimeClock() +
            minOf(SESSION_TIMEOUT_MS, AgentLoopPolicy.TASK_MAX_DURATION_MS).coerceAtLeast(0L)
    }

    private fun markToolReceiptUncertain() {
        synchronized(lock) { currentInstance?.deliveryTracker?.markUncertain() }
        coordinator.clearAdvertisedSnapshot()
        _state.update {
            if (!it.isActive) it else it.copy(
                toolResultUncertain = true,
                toolStatus = null,
                notice = LiveReceiptPolicy.uncertainNotice(),
            )
        }
        Log.i(TAG, "tool_receipt_uncertain")
    }

    private suspend fun runToolWorker(instance: SessionInstance) {
        val delivery = instance.deliveryTracker
        for (batch in instance.channel) {
            val batchAction = LiveWorkerBatchPolicy.decide(
                batchSessionGeneration = batch.sessionGeneration,
                workerSessionGeneration = instance.sessionGeneration,
                coordinatorSessionGeneration = coordinator.currentSessionGeneration(),
                connectionCurrent = coordinator.isCurrent(batch.sessionGeneration, batch.connectionGeneration),
            )
            if (batchAction == LiveWorkerBatchPolicy.Action.DROP) {
                // A batch from an older session/connection must be dropped; never exit the active
                // worker. Generation-scoped completion cannot touch the newer connection's state.
                coordinator.completeBatch(batch.sessionGeneration, batch.connectionGeneration, batch.calls.map { it.id })
                continue
            }
            val m = machine ?: continue
            if (m.state.value.status != LiveSessionStatus.ACTIVE) {
                coordinator.completeBatch(batch.sessionGeneration, batch.connectionGeneration, batch.calls.map { it.id })
                continue
            }
            val session = synchronized(lock) {
                if (currentInstance === instance && !sessionCleaned) currentSession else null
            }
            if (session == null) {
                coordinator.completeBatch(batch.sessionGeneration, batch.connectionGeneration, batch.calls.map { it.id })
                continue
            }
            val tracker = LiveBatchTracker(selfPackage = appContext.packageName)
            val responses = mutableListOf<JsonObject>()
            var lastFreshSnapshot: LiveScreenSnapshot? = null
            var lastScreenBlocked = false
            var batchDispatchedAny = false
            var aborted = false
            val dispatchedCallIds = mutableListOf<String>()
            for (call in batch.calls) {
                if (!coordinator.isCurrent(batch.sessionGeneration, batch.connectionGeneration) ||
                    machine !== m || m.state.value.status != LiveSessionStatus.ACTIVE
                ) {
                    aborted = true
                    break
                }
                if (coordinator.isCallCancelled(call.id)) {
                    coordinator.completeCall(batch.sessionGeneration, batch.connectionGeneration, call.id)
                    continue
                }
                if (!LiveReceiptPolicy.allowFurtherToolCalls(delivery.uncertain)) {
                    // M2: an earlier receipt failed; never blindly execute more actions on an uncertain state.
                    coordinator.cancel(listOf(call.id), batch.sessionGeneration, batch.connectionGeneration)
                    coordinator.completeCall(batch.sessionGeneration, batch.connectionGeneration, call.id)
                    continue
                }
                val safeName = LiveLog.safeToolName(call.name)
                _state.update { if (it.isActive) it.copy(toolStatus = "正在执行：$safeName") else it }
                val readyForTools = synchronized(lock) {
                    currentInstance === instance && LiveExecutionGatePolicy.toolsAllowed(
                        status = m.state.value.status,
                        foregroundReady = foregroundReady,
                        sessionCleaned = sessionCleaned,
                        connectionCurrent = coordinator.isCurrent(batch.sessionGeneration, batch.connectionGeneration),
                    )
                }
                val startedAt = clock()
                val outcome = if (!readyForTools) {
                    // H25: foreground service not ready yet -> no side effect and no screen read.
                    LiveToolOutcome(
                        callId = call.id,
                        name = call.name,
                        ok = false,
                        status = LiveToolOutcome.STATUS_CANCELLED,
                        message = "前台服务尚未就绪，未执行该工具调用。",
                        screenSummary = null,
                        screenSnapshot = null,
                    )
                } else {
                    val context = tracker.contextFor(currentToolContext(batch, call.id), call.name)
                    try {
                        bridge.handle(call, context)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LiveToolOutcome(
                            callId = call.id,
                            name = call.name,
                            ok = false,
                            status = LiveToolOutcome.STATUS_ERROR,
                            message = "工具执行异常：${e.javaClass.simpleName}",
                            screenSummary = null,
                            screenSnapshot = null,
                        )
                    }
                }
                val durationMs = (clock() - startedAt).coerceAtLeast(0L)
                if (outcome.actionDispatched || outcome.dispatchedObserved) {
                    delivery.registerDispatched(call.id)
                    dispatchedCallIds += call.id
                    batchDispatchedAny = true
                }
                if (!coordinator.isCurrent(batch.sessionGeneration, batch.connectionGeneration)) {
                    // The connection/session changed while the tool was running. Never send this
                    // result on the new connection; if a side effect was dispatched the receipt is
                    // now uncertain and must stay visible (never silently dropped/replayed).
                    Log.i(TAG, LiveLog.toolLine(outcome.name, outcome.status, outcome.ok, durationMs))
                    coordinator.completeCall(batch.sessionGeneration, batch.connectionGeneration, call.id)
                    if (batchDispatchedAny && currentInstance === instance) markToolReceiptUncertain()
                    aborted = true
                    break
                }
                val observation = tracker.observe(outcome)
                when {
                    observation.selfApp -> {
                        markSelfPaused(session)
                        lastFreshSnapshot = null
                        lastScreenBlocked = true
                    }
                    observation.block != null -> {
                        val block = observation.block
                        val code = block.code
                        val message = block.message.ifBlank { observation.outcome.message }
                        when (code) {
                            ScreenAccessPolicy.CODE_SELF_APP -> markSelfPaused(session)
                            "sensitive_field_page" -> markSensitivePage(session)
                            "sensitive_scan_incomplete" -> markScreenUnavailable(
                                ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE,
                                session,
                            )
                            "screen_unavailable" -> markScreenUnavailable(message, session)
                            LiveToolOutcome.STATUS_TAKE_OVER -> {
                                // M-08/N3-H02: never fall back to an unrelated old batch snapshot
                                // package; activation must not depend on a non-blank package (a
                                // snapshot-less/self origin uses the frozen source or `unknown`).
                                markBlocked(block, session)
                                // N4-M03: initialize take-over ONLY on the first REAL chooser
                                // dispatch. An echoed take_over block from repeated model calls
                                // has no dispatch fact and must never reset chooserSeen/time.
                                val realDispatch = outcome.actionDispatched || outcome.dispatchedObserved
                                if (realDispatch && !takeOver.active) {
                                    takeOver.beginFromBlock(block, clock())
                                }
                            }
                            else -> markBlocked(block, session)
                        }
                        lastFreshSnapshot = null
                        lastScreenBlocked = true
                    }
                    observation.needsUser -> {
                        markSensitivePage(session)
                        lastFreshSnapshot = null
                        lastScreenBlocked = true
                    }
                    observation.freshSnapshot != null -> {
                        val fresh = observation.freshSnapshot
                        latestSnapshot = fresh
                        sensitiveFieldPage = fresh.hasSensitiveField
                        if (!fresh.hasSensitiveField) {
                            blockedScreen = null
                        }
                        lastSummaryKey = null
                        lastFreshSnapshot = fresh
                        if (fresh.secureState != SecureScreenState.ALLOWED) {
                            // Keep secure metadata for the next tool call but don't treat as block.
                            blockedScreen = null
                        }
                    }
                    else -> {
                        // Echoed/old context never overwrites the batch's newer fresh observation.
                        lastFreshSnapshot = tracker.latestFreshSnapshot() ?: lastFreshSnapshot
                    }
                }
                responses += observation.outcome.toFunctionResponse()
                appendLine(RealtimeLineRole.TOOL, "$safeName：${observation.outcome.message.take(160)}")
                _state.update { if (it.isActive) it.copy(toolStatus = null) else it }
                coordinator.completeCall(batch.sessionGeneration, batch.connectionGeneration, call.id)
                Log.i(TAG, LiveLog.toolLine(outcome.name, outcome.status, outcome.ok, durationMs))
            }
            if (aborted && batchDispatchedAny &&
                synchronized(lock) { currentInstance === instance && !sessionCleaned }
            ) {
                markToolReceiptUncertain()
            }
            if (responses.isNotEmpty() &&
                coordinator.isCurrent(batch.sessionGeneration, batch.connectionGeneration)
            ) {
                val stillCurrent = synchronized(lock) {
                    currentInstance === instance && currentSession === session && !sessionCleaned &&
                        coordinator.isCurrent(batch.sessionGeneration, batch.connectionGeneration)
                }
                if (stillCurrent) {
                    val sent = session.sendToolResponse(responses)
                    when (LiveReceiptPolicy.classify(sent)) {
                        LiveReceiptPolicy.SendResult.Delivered -> {
                            // Local enqueue only: H3 — no server acknowledgement exists for a tool
                            // response, so pending stays pending and disconnect/session end turns it
                            // uncertain (never auto-replayed).
                            delivery.markQueued(dispatchedCallIds)
                            if (lastScreenBlocked) {
                                coordinator.applyToolOutcomeSnapshot(
                                    batch.sessionGeneration,
                                    batch.connectionGeneration,
                                    null,
                                    batch.snapshot?.snapshotId,
                                )
                            } else if (lastFreshSnapshot != null) {
                                coordinator.applyToolOutcomeSnapshot(
                                    batch.sessionGeneration,
                                    batch.connectionGeneration,
                                    lastFreshSnapshot,
                                    batch.snapshot?.snapshotId,
                                )
                            }
                        }
                        LiveReceiptPolicy.SendResult.Uncertain -> {
                            // M2: the action already ran; never silently drop the receipt or replay it.
                            if (synchronized(lock) { currentInstance === instance && !sessionCleaned }) {
                                markToolReceiptUncertain()
                            } else if (aborted) {
                                // Session is ending: finishSession reads pendingCount and reports it.
                            }
                        }
                    }
                } else if (batchDispatchedAny &&
                    synchronized(lock) { currentInstance === instance && !sessionCleaned }
                ) {
                    // Connection ended between action completion and receipt delivery.
                    markToolReceiptUncertain()
                }
            }
            coordinator.completeBatch(batch.sessionGeneration, batch.connectionGeneration, batch.calls.map { it.id })
        }
    }

    private fun onAudioPlayerError(message: String) {
        _state.update {
            if (!it.isActive) it else it.copy(notice = "音频播放不可用：$message")
        }
        Log.i(TAG, "audio_error")
    }

    private fun handleTranscript(role: RealtimeTranscriptRole, text: String, finished: Boolean) {
        when (role) {
            RealtimeTranscriptRole.USER -> _state.update { st ->
                if (!st.isActive) return@update st
                val combined = (st.partialUser + text).take(MAX_TRANSCRIPT_CHARS)
                if (finished) {
                    st.copy(partialUser = "", lines = appendLineTo(st.lines, RealtimeLineRole.USER, combined))
                } else {
                    st.copy(partialUser = combined)
                }
            }
            RealtimeTranscriptRole.MODEL -> _state.update { st ->
                if (!st.isActive) return@update st
                val combined = (st.partialModel + text).take(MAX_TRANSCRIPT_CHARS)
                if (finished) {
                    st.copy(partialModel = "", lines = appendLineTo(st.lines, RealtimeLineRole.MODEL, combined))
                } else {
                    st.copy(partialModel = combined)
                }
            }
        }
    }

    private fun handleModelText(text: String) {
        if (text.isEmpty()) return
        _state.update { st ->
            if (!st.isActive) st else st.copy(partialModel = (st.partialModel + text).take(MAX_TRANSCRIPT_CHARS))
        }
    }

    private fun handleInterrupted(player: RealtimeAudioPlayer?) {
        runCatching { player?.flush() }
        _state.update { st ->
            if (!st.isActive) return@update st
            val modelLine = st.partialModel
            st.copy(
                partialModel = "",
                lines = if (modelLine.isNotBlank()) appendLineTo(st.lines, RealtimeLineRole.MODEL, modelLine) else st.lines,
            )
        }
    }

    private fun handleTurnComplete() {
        _state.update { st ->
            if (!st.isActive) return@update st
            var lines = st.lines
            if (st.partialUser.isNotBlank()) lines = appendLineTo(lines, RealtimeLineRole.USER, st.partialUser)
            if (st.partialModel.isNotBlank()) lines = appendLineTo(lines, RealtimeLineRole.MODEL, st.partialModel)
            st.copy(partialUser = "", partialModel = "", lines = lines)
        }
    }

    private fun appendLine(role: RealtimeLineRole, text: String) {
        _state.update { st ->
            if (!st.isActive) st else st.copy(lines = appendLineTo(st.lines, role, text))
        }
    }

    private fun appendLineTo(lines: List<RealtimeLine>, role: RealtimeLineRole, text: String): List<RealtimeLine> {
        val trimmed = text.trim().take(MAX_LINE_CHARS)
        if (trimmed.isEmpty()) return lines
        val next = lines + RealtimeLine(lineCounter.incrementAndGet(), role, trimmed)
        return if (next.size > MAX_LINES) next.takeLast(MAX_LINES) else next
    }

    private fun finishSession(
        m: RealtimeSessionStateMachine?,
        status: LiveSessionStatus,
        reason: LiveEndReason,
        message: String?,
    ) {
        val session: RealtimeSession?
        val capture: RealtimeAudioCapture?
        val player: RealtimeAudioPlayer?
        val jobs: List<Job?>
        val owner: String?
        val lease: LiveSessionReservation.Lease?
        val sessionId: String
        var uncertainAtEnd = false
        var endedTracker: LiveDeliveryTracker? = null
        var finalStatus = status
        var finalReason = reason
        var finalError = message
        synchronized(lock) {
            if (sessionCleaned) return
            if (m != null && machine != null && machine !== m) return
            sessionCleaned = true
            inputPausedForTyping = false
            generation.incrementAndGet()
            val endedSessionId = coordinator.currentSessionId().ifBlank { currentSessionId }
            sessionId = endedSessionId
            coordinator.endSession()
            session = currentSession
            currentSession = null
            activeSlot = null
            capture = audioCapture
            audioCapture = null
            player = audioPlayer
            audioPlayer = null
            owner = gateOwnerId
            gateOwnerId = null
            lease = liveLease
            liveLease = null
            val instance = currentInstance
            jobs = listOf(timerJob, screenJob, reconnectJob, connectTimeoutJob, instance?.workerJob)
            timerJob = null
            screenJob = null
            reconnectJob = null
            connectTimeoutJob = null
            instance?.channel?.close()
            currentInstance = null
            sessionDeadlineElapsedMs = null
            val trackerAtEnd = instance?.deliveryTracker
            endedTracker = trackerAtEnd
            endingTracker = trackerAtEnd
            endingSessionId = sessionId
            if (trackerAtEnd != null && (trackerAtEnd.pendingCount() > 0 || trackerAtEnd.uncertain)) {
                uncertainAtEnd = true
            }
            takeOver.clear()
            val mState = m ?: machine
            if (mState != null) {
                when (status) {
                    LiveSessionStatus.FAILED -> mState.fail(reason, message)
                    else -> mState.stop(reason, message)
                }
                val snapshot = mState.state.value
                if (snapshot.status == LiveSessionStatus.FAILED) finalStatus = LiveSessionStatus.FAILED
                finalReason = snapshot.endReason ?: reason
                if (finalStatus == LiveSessionStatus.FAILED && finalError.isNullOrBlank()) {
                    finalError = snapshot.error ?: snapshot.endReason?.label
                }
            }
            latestSnapshot = null
            blockedScreen = null
            sensitiveFieldPage = false
            lastSummaryKey = null
            lastModelNoticeKey = null
            currentConfig = null
            currentSessionId = ""
            foregroundReady = false
            connectedAtMs = null
            framePolicy.reset()
        }
        // B1: cancellation outside the session lock, bound to the frozen ended session id.
        confirmationManager.cancelWhere {
            it.source == ConfirmationSource.LIVE_REALTIME &&
                (sessionId.isBlank() || it.sessionId == sessionId)
        }
        jobs.forEach { it?.cancel() }
        runCatching { capture?.stop() }
        runCatching { player?.release() }
        runCatching { session?.close() }
        // Stop the foreground service before releasing the gate so a new session cannot share it.
        runCatching { RealtimeForegroundService.stop(appContext, sessionId) }
        val uncertainFinal = uncertainAtEnd || endedTracker?.let { it.pendingCount() > 0 || it.uncertain } == true
        val now = clock()
        // State update happens before releasing the gate: no new session can exist yet, so old
        // cleanup can never overwrite a newer session's UI state (M8).
        _state.update { st ->
            val elapsed = st.startedAt?.let { (now - it).coerceAtLeast(0L) } ?: st.elapsedMs
            st.copy(
                status = finalStatus,
                endReason = finalReason,
                error = if (finalStatus == LiveSessionStatus.FAILED) finalError else null,
                elapsedMs = elapsed,
                inputPaused = false,
                partialUser = "",
                partialModel = "",
                toolStatus = null,
                screenStatus = "",
                toolResultUncertain = uncertainFinal,
                notice = when {
                    uncertainFinal -> LiveReceiptPolicy.uncertainNotice()
                    finalStatus == LiveSessionStatus.FAILED -> st.notice
                    else -> null
                },
            )
        }
        // H2: a gesture/node dispatch accepted right at teardown may register after uncertainFinal
        // was computed; merge that late dispatch fact into the already-published terminal state.
        if (endedTracker != null && (endedTracker.pendingCount() > 0 || endedTracker.uncertain)) {
            _state.update { st ->
                if (st.isActive || st.toolResultUncertain) st else st.copy(
                    toolResultUncertain = true,
                    notice = LiveReceiptPolicy.uncertainNotice(),
                )
            }
        }
        owner?.let { executionGate.release(it) }
        lease?.let { liveReservation.release(it) }
        Log.i(TAG, "session finished status=${finalStatus.name} reason=${finalReason.name}")
    }

    companion object {
        private const val TAG = "DroidCueRealtime"
        const val SESSION_TIMEOUT_MS: Long = 10 * 60 * 1000L
        const val MAX_RECONNECTS: Int = 2
        private const val TIMER_TICK_MS: Long = 500L
        private const val POLL_TICK_MS: Long = 120L
        private const val SETUP_TIMEOUT_MS: Long = 15_000L
        private const val FOREGROUND_READY_TIMEOUT_MS: Long = 5_000L
        private const val FRAME_INTERVAL_MS: Long = 1_000L
        private const val FRAME_CHANGE_MIN_GAP_MS: Long = 300L
        private const val FRAME_MAX_SIDE: Int = 768
        private const val MAX_LINES: Int = 200
        private const val MAX_LINE_CHARS: Int = 4_000
        private const val MAX_TRANSCRIPT_CHARS: Int = 16_000
        private const val TOOL_QUEUE_CAPACITY: Int = 32
    }
}
