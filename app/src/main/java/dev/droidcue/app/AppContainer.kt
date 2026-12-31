package dev.droidcue.app

import android.app.Application
import android.os.SystemClock
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.context.ContextInstructionResolver
import dev.droidcue.app.context.ContextIntentClassifier
import dev.droidcue.app.context.ContextScreenBridge
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.execution.DeviceRelockController
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.execution.UnlockExecutor
import dev.droidcue.app.mcp.DbMcpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.mcp.McpServer
import dev.droidcue.app.perception.OcrModelManager
import dev.droidcue.app.perception.PpOcrEngine
import dev.droidcue.app.perception.SnapshotOcrEnricher
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.realtime.RealtimeSessionManager
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.record.SegmentSink
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.service.McpForegroundService
import dev.droidcue.app.service.TaskOverlayBinder
import dev.droidcue.app.service.TaskOverlayController
import dev.droidcue.app.service.VoiceForegroundService
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.LiveInstructionClassifier
import dev.droidcue.app.task.LiveSessionReservation
import dev.droidcue.app.task.LiveSessionTitleSummarizer
import dev.droidcue.app.task.DbMcpTaskAliasStore
import dev.droidcue.app.task.LiveSessionTracker
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.update.UpdateManager
import dev.droidcue.app.voice.DualStageSpeechRecognizer
import dev.droidcue.app.voice.SpeechModelManager
import dev.droidcue.app.voice.VoiceFileRecognizer
import dev.droidcue.app.voice.VoiceManager
import dev.droidcue.app.voice.VoiceMode
import dev.droidcue.app.web.AppWebConsoleBackend
import dev.droidcue.app.web.LiveSubmitResult
import dev.droidcue.app.web.SecureStoreKv
import dev.droidcue.app.web.WebConsoleSecurity
import dev.droidcue.app.web.WebConsoleServer
import dev.droidcue.app.web.WebLiveAudioManager
import dev.droidcue.app.web.WebLiveConnectionBinding
import dev.droidcue.app.web.WebLiveSession
import dev.droidcue.app.web.WebTls
import dev.droidcue.app.workflow.ScheduledRunConstraintChecker
import dev.droidcue.app.workflow.WorkflowDraftGenerator
import dev.droidcue.app.workflow.WorkflowRecorder
import dev.droidcue.app.workflow.WorkflowRunner
import dev.droidcue.app.workflow.WorkflowScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import javax.net.ssl.SSLContext

class AppContainer(application: Application) {
    val app: Application = application
    val db = AppDatabase(application)
    val secureStore = SecureStore(application)
    val settingsStore = SettingsStore(application)
    val updateManager = UpdateManager.create(application)
    val safetyGate = SafetyGate()
    // M-01: align the confirmation clock with the agent/workflow task budgets (elapsedRealtime).
    val confirmationManager = ConfirmationManager(clock = { SystemClock.elapsedRealtime() })
    val providerFactory = ProviderFactory(secureStore)
    val executionGate = ExecutionGate()
    /** H1: single atomic reservation for Gemini Live / phone live / web live + audio ownership. */
    val liveSessionReservation = LiveSessionReservation()
    val ocrModelManager = OcrModelManager(application)
    val ocrEngine = PpOcrEngine(application, ocrModelManager)
    val snapshotOcr = SnapshotOcrEnricher(ocrEngine, ocrModelManager, settingsStore)
    val overlayController = TaskOverlayController(application, confirmationManager)
    val taskMemoryStore = dev.droidcue.app.data.DbTaskMemoryStore(db)
    val agentEngine = AgentEngine(
        settingsStore, secureStore, safetyGate, providerFactory, snapshotOcr,
        overlayEdgeControl = overlayController,
        taskMemoryStore = taskMemoryStore,
    )
    val liveSessionTitleSummarizer = LiveSessionTitleSummarizer(
        db = db,
        settingsStore = settingsStore,
        providerFactory = providerFactory,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        isModelConfigured = { secureStore.getSecret(SecureStore.API_KEY)?.isNotBlank() == true },
    )
    val liveSessionTracker = LiveSessionTracker(db, onFinished = liveSessionTitleSummarizer::schedule)
    val recordingController = RecordingController(
        sink = SegmentSink { segment -> db.saveSegment(segment) },
        liveSessionIdProvider = { liveSessionTracker.currentSessionId() },
    )
    val lockCredentialManager = LockCredentialManager(application, secureStore, settingsStore, db)
    val unlockExecutor = UnlockExecutor(application, lockCredentialManager)
    val relockController = DeviceRelockController(application)
    val workflowRunner = WorkflowRunner(
        application, db, settingsStore, safetyGate, confirmationManager, executionGate, unlockExecutor,
        snapshotOcr = snapshotOcr,
        relockController = relockController,
        repairRunner = agentEngine,
    )
    val mcpAliasStore = DbMcpTaskAliasStore(db)
    /** M18-01: epoch gate holder; set once TaskEngine exists so idempotency startup cleanup waits. */
    private val taskEngineHolder = arrayOfNulls<TaskEngine>(1)
    val mcpIdempotencyStore = McpIdempotencyStore(
        persistence = DbMcpIdempotencyPersistence(db),
        // M18-01: expired-row pruning is a startup recovery write gated on the confirmed epoch.
        startupWriteGate = { taskEngineHolder[0]?.loadedDataEpoch() != null },
    )
    val taskEngine = TaskEngine(
        application, db, settingsStore, confirmationManager, agentEngine, executionGate,
        onStepRecorded = recordingController::onStepEvent,
        workflowRunner = workflowRunner,
        mcpAliasStore = mcpAliasStore,
        mcpIdempotencyStore = mcpIdempotencyStore,
    )
    init {
        // P1-5: task_memories writes share TaskEngine's dataClearEpoch + dataWriteLock barrier so
        // clear-all-data can never be bypassed by an old-generation memory card save/touch.
        taskMemoryStore.attachBarrier(taskEngine)
    }
    val liveInstructionClassifier = LiveInstructionClassifier(providerFactory, settingsStore)
    val contextIntentClassifier = ContextIntentClassifier(providerFactory, settingsStore)
    val contextInstructionResolver = ContextInstructionResolver(
        stateProvider = { taskEngine.contextState.current() },
        epochProvider = { taskEngine.currentDataEpoch() },
        screenProvider = { ContextScreenBridge.current() },
        classifier = contextIntentClassifier,
    )
    val liveInstructionRouter = dev.droidcue.app.task.LiveInstructionRouter(
        taskEngine,
        liveInstructionClassifier,
        contextInstructionResolver,
    )
    val webLiveSession: WebLiveSession = WebLiveSession(
        taskEngine,
        recordingController,
        confirmationManager,
        liveInstructionClassifier,
        liveSessionTracker,
        realtimeActive = { realtimeSessionManager.isActive() },
        liveReservation = liveSessionReservation,
        contextResolver = contextInstructionResolver,
    )
    val workflowRecorder = WorkflowRecorder(application, db, dataBarrier = taskEngine)
    val workflowDraftGenerator = WorkflowDraftGenerator(settingsStore, providerFactory)
    val scheduler = WorkflowScheduler(application, db, dataBarrier = taskEngine)
    val scheduledRunConstraintChecker = ScheduledRunConstraintChecker(
        context = application,
        gateHeld = { executionGate.isHeld() },
    )
    val mcpServer = McpServer(db, taskEngine, settingsStore, secureStore, idempotency = mcpIdempotencyStore)
    val speechModelManager = SpeechModelManager(application)
    val voiceFileRecognizer = VoiceFileRecognizer(speechModelManager)
    val voiceManager: VoiceManager = VoiceManager(
        application, taskEngine, settingsStore, speechModelManager,
        recordingController = recordingController,
        webLiveActive = { webLiveSession.active() },
        realtimeActive = { realtimeSessionManager.isActive() },
        confirmationManager = confirmationManager,
        liveClassifier = liveInstructionClassifier,
        liveSessionTracker = liveSessionTracker,
        liveReservation = liveSessionReservation,
        contextResolver = contextInstructionResolver,
    )
    val webLiveAudioManager = WebLiveAudioManager(
        webLiveActive = { webLiveSession.active() },
        phoneLiveActive = { voiceManager.state.value.mode == VoiceMode.LIVE },
        speechReady = { runCatching { speechModelManager.isReady() }.getOrDefault(false) },
        recognizerFactory = { DualStageSpeechRecognizer(application, speechModelManager) },
        submitFinal = { text -> webLiveSession.submitFinal(text) },
        updatePartial = { text -> webLiveSession.updatePartial(text) },
        onSpeechStart = { webLiveSession.beginUtterance() },
        onUtteranceAbandoned = { webLiveSession.abandonUtterance() },
        onActiveChanged = { active ->
            if (voiceManager.state.value.mode != VoiceMode.LIVE) {
                if (active) VoiceForegroundService.start(application, "网页实时指令中")
                else VoiceForegroundService.stop(application)
            }
        },
        // H18-06: audio callbacks are bound to the exact live session/lease captured at open.
        captureConnectionBinding = { webLiveSession.currentConnectionBinding() },
        submitFinalBound = { text, binding ->
            val b = binding as? WebLiveConnectionBinding
            if (b == null) LiveSubmitResult("rejected", "实时指令已结束")
            else webLiveSession.submitFinal(text, b)
        },
        updatePartialBound = { text, binding ->
            (binding as? WebLiveConnectionBinding)?.let { webLiveSession.updatePartial(text, it) }
        },
        onSpeechStartBound = { binding ->
            (binding as? WebLiveConnectionBinding)?.let { webLiveSession.beginUtterance(it) }
        },
        onUtteranceAbandonedBound = { binding ->
            (binding as? WebLiveConnectionBinding)?.let { webLiveSession.abandonUtterance(it) }
        },
        // N-02: closed audio connections clear their partial/utterance through a dedicated
        // path that does not require the revoked connection permit.
        onConnectionClosedBound = { binding ->
            (binding as? WebLiveConnectionBinding)?.let { webLiveSession.onAudioConnectionClosed(it) }
        },
    )
    val realtimeSessionManager: RealtimeSessionManager = RealtimeSessionManager(
        context = application,
        settingsStore = settingsStore,
        secureStore = secureStore,
        confirmationManager = confirmationManager,
        safetyGate = safetyGate,
        agentEngine = agentEngine,
        taskEngine = taskEngine,
        workflowRunner = workflowRunner,
        voiceManager = voiceManager,
        webLiveSession = webLiveSession,
        executionGate = executionGate,
        liveReservation = liveSessionReservation,
    )
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val overlayBinder = TaskOverlayBinder(application, overlayController)
    val webConsoleSecurity = WebConsoleSecurity(SecureStoreKv(secureStore))
    private val webBackend = AppWebConsoleBackend(
        app = application,
        taskEngine = taskEngine,
        db = db,
        secureStore = secureStore,
        settingsStore = settingsStore,
        speechModelManager = speechModelManager,
        ocrModelManager = ocrModelManager,
        voiceFileRecognizer = voiceFileRecognizer,
        confirmationManager = confirmationManager,
        voiceManager = voiceManager,
        webLiveSession = webLiveSession,
        webLiveAudioManager = webLiveAudioManager,
        recordingController = recordingController,
        realtimeActive = { realtimeSessionManager.isActive() },
        deviceBusy = { executionGate.isHeld() },
    )
    val webConsoleServer = WebConsoleServer(
        backend = webBackend,
        security = webConsoleSecurity,
        sslContextProvider = { loadWebSslContext() },
        htmlProvider = { readWebHtml() },
        logoProvider = { app.assets.open(WEB_LOGO_ASSET).use { it.readBytes() } },
        portProvider = { webPort() },
        allowLanProvider = { settingsStore.state.value.mcpAllowLan },
        deviceNameProvider = { webBackend.deviceName() },
    )

    init {
        // M18-01: now that TaskEngine exists, run its epoch-gated deferred startup cleanup
        // (expired idempotency pruning) if the persistent generation loaded successfully.
        taskEngineHolder[0] = taskEngine
        runCatching { mcpIdempotencyStore.retryStartupCleanup() }
        // TaskEngine is built after WorkflowRunner; wire the external-run MCP queue drain once both
        // exist so scheduled/manual workflow runs still release queued MCP tasks when they end.
        workflowRunner.onRunFinalized = { taskEngine.requestMcpQueueDrain() }
        workflowRunner.onDismissed = { taskEngine.requestMcpQueueDrain() }
        // H12-02 residual: clear-all-data revokes the recorder before the data epoch advances.
        taskEngine.addDataClearPreHook { workflowRecorder.invalidateForDataClear() }
        // H14-02: recording controller and live-session tracker share the same barrier and
        // are revoked BEFORE the data epoch advances so stale stop/finish calls can never write.
        recordingController.attachDataClearBarrier(taskEngine)
        liveSessionTracker.attachDataClearBarrier(taskEngine)
        taskEngine.addDataClearPreHook {
            recordingController.invalidateForDataClear()
            liveSessionTracker.invalidateForDataClear()
        }
        // H10-02/M12-01: clear-all-data also clears scheduled trigger/retry local state after the
        // shared data-clear barrier released; listener reports whether cleanup completed.
        taskEngine.addDataClearCleanupListener { scheduler.resetAfterDataCleared() }
        // H14-03 residual: drop old-generation live voice/dictation transcript/UI state on clear.
        taskEngine.addDataClearListener { runCatching { voiceManager.resetAfterDataCleared() } }
        // H4: every shared execution-gate release path (TaskEngine, WorkflowRunner startup rollback,
        // RealtimeSessionManager, work/realtime cleanup) notifies the unified idle scheduler.
        executionGate.onReleased = { taskEngine.requestMcpQueueDrain() }
        // M18-01: live-session recovery is executed inside TaskEngine's epoch-confirmed retryable
        // startup recovery phase (never as an unconditional pre-epoch container write).
        overlayBinder.bind(
            scope = observerScope,
            taskEngine = taskEngine,
            workflowRunner = workflowRunner,
            confirmationManager = confirmationManager,
            voiceManager = voiceManager,
            webLiveSession = webLiveSession,
            realtimeManager = realtimeSessionManager,
            onStopWebLive = {
                webLiveAudioManager.closeActive()
                webLiveSession.stop()
            },
        )
    }

    fun webPort(): Int {
        val next = settingsStore.state.value.mcpPort + 1
        return if (next in 1..65535) next else 28766
    }

    fun startMcp(): Boolean {
        val ok = mcpServer.start()
        if (ok) {
            settingsStore.update { it.copy(mcpEnabled = true) }
            val text = remoteStatusText()
            if (text.isNotEmpty()) McpForegroundService.start(app, text)
        }
        return ok
    }

    fun stopMcp() {
        // M14-01: keep settings untouched when stopping fails; successful stop clears the switch.
        mcpServer.stop()
        settingsStore.update { it.copy(mcpEnabled = false) }
        afterRemoteServiceStopped()
    }

    fun startWeb(): Boolean {
        val ok = webConsoleServer.start()
        if (ok) {
            settingsStore.update { it.copy(webEnabled = true) }
            val text = remoteStatusText()
            if (text.isNotEmpty()) McpForegroundService.start(app, text)
        }
        return ok
    }

    fun stopWeb() {
        // Closing the console must also release web live voice/session ownership so the shared
        // WEB_LIVE reservation and live-session tracker cannot leak.
        // M14-01: stop effects BEFORE modifying settings; if web live stop fails the server
        // setting is kept unchanged so the clear preflight can abort without lying about state.
        webLiveAudioManager.closeActive()
        if (webLiveSession.active()) webLiveSession.stop()
        webConsoleServer.stop()
        settingsStore.update { it.copy(webEnabled = false) }
        afterRemoteServiceStopped()
    }

    /**
     * M14-01: unified preflight for clear-all-data. Stops remote services and reports an explicit
     * failure so callers abort the clear BEFORE advancing the data epoch or deleting DB rows.
     * On failure, already-stopped services remain stopped (their enabled switch may be false)
     * while the failing service's switch keeps its original value.
     */
    fun stopRemoteServicesForDataClear(): String? {
        val errors = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        val mcpWasEnabled = settingsStore.state.value.mcpEnabled
        val webWasEnabled = settingsStore.state.value.webEnabled
        try {
            stopMcp()
            if (mcpWasEnabled) stopped += "MCP 服务已停止（mcpEnabled 已置为关闭）"
        } catch (t: Throwable) {
            errors += "停止 MCP 服务失败：${t.message ?: t.javaClass.simpleName}（mcpEnabled 保持原值）"
        }
        try {
            stopWeb()
            if (webWasEnabled) stopped += "网页控制台已停止（webEnabled 已置为关闭）"
        } catch (t: Throwable) {
            errors += "停止网页控制台/实时指令失败：${t.message ?: t.javaClass.simpleName}（webEnabled 保持原值）"
        }
        if (errors.isEmpty()) return null
        val note = if (stopped.isEmpty()) "" else "；${stopped.joinToString("，")}"
        return errors.joinToString("；") + note
    }

    fun currentWebPin(): String = webConsoleSecurity.ensurePin()

    fun refreshWebPin(): String = webConsoleSecurity.refreshPin()

    fun clearWebTls() {
        runCatching { File(app.filesDir, WEB_TLS_DIR).deleteRecursively() }
    }

    private fun afterRemoteServiceStopped() {
        if (mcpServer.state.value.running || webConsoleServer.state.value.running) {
            val text = remoteStatusText()
            if (text.isNotEmpty()) McpForegroundService.update(app, text)
        } else {
            McpForegroundService.stop(app)
        }
    }

    private fun remoteStatusText(): String {
        val mcp = mcpServer.state.value
        val web = webConsoleServer.state.value
        return when {
            mcp.running && web.running ->
                "DroidCue MCP / 网页控制台运行中 · 端口 ${mcp.port} / ${web.port}"
            web.running -> {
                val host = if (web.allowLan) (web.lanAddresses.firstOrNull() ?: "127.0.0.1") else "127.0.0.1"
                "DroidCue 网页控制台 · https://$host:${web.port}/"
            }
            mcp.running -> {
                val host = if (mcp.allowLan) "0.0.0.0" else "127.0.0.1"
                "http://$host:${mcp.port}/mcp · Token 已启用"
            }
            else -> ""
        }
    }

    @Synchronized
    private fun loadWebSslContext(): SSLContext {
        val certFile = File(File(app.filesDir, WEB_TLS_DIR), WEB_TLS_FILE)
        val password = secureStore.getSecret(SecureStore.WEB_TLS_PASS)?.takeIf { it.isNotBlank() }
            ?: secureStore.generateToken(24).also { secureStore.putSecret(SecureStore.WEB_TLS_PASS, it) }
        val ips = LinkedHashSet<String>()
        ips.add("127.0.0.1")
        ips.addAll(WebTls.lanIpv4Addresses())
        return WebTls.loadOrCreateSslContext(
            certFile = certFile,
            password = password.toCharArray(),
            dnsNames = listOf("localhost"),
            ipAddresses = ips.toList(),
        )
    }

    private fun readWebHtml(): String =
        app.assets.open(WEB_INDEX_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }

    companion object {
        const val WEB_TLS_DIR = "web_tls"
        const val WEB_TLS_FILE = "droidcue-web.p12"
        const val WEB_INDEX_ASSET = "web/index.html"
        const val WEB_LOGO_ASSET = "web/logo.png"
    }
}
