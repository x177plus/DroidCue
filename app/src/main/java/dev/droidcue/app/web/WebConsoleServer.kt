package dev.droidcue.app.web

import dev.droidcue.app.agent.AgentLoopPolicy
import dev.droidcue.app.data.RecordItem
import dev.droidcue.app.record.RecordingState
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.SubmitResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

sealed interface AudioRecognitionResult {
    data class Ok(val text: String, val durationMs: Long) : AudioRecognitionResult
    data class Error(val code: String, val message: String, val httpStatus: Int) : AudioRecognitionResult
}

/** One-shot screen frame for the web console. Never continuous, never stored. */
sealed interface ScreenFrameResult {
    data class Ok(
        val imageBase64: String,
        val width: Int,
        val height: Int,
        val capturedAt: Long,
    ) : ScreenFrameResult
    data class Blocked(val code: String, val message: String) : ScreenFrameResult
    data class Error(val code: String, val message: String, val httpStatus: Int = 409) : ScreenFrameResult
}

/** Read-only view of a pending confirmation; phrase confirmation goes through /api/confirm. */
data class PendingConfirmationInfo(
    /** Non-reusable per-request instance token the client must echo when confirming. */
    val instanceId: String,
    val title: String,
    val action: String,
    val targetApp: String,
    val riskLabel: String,
    val riskNote: String,
    val remainingMs: Long,
    val timeoutMs: Long,
)

/** Read-only foreground app identity reported to the web console (null when unavailable). */
data class ForegroundAppInfo(
    val packageName: String,
    val label: String,
    val isSelf: Boolean,
)

interface WebConsoleBackend {
    fun deviceName(): String
    fun accessibilityReady(): Boolean
    fun accessibilityMessage(): String
    fun modelConfigured(): Boolean
    fun modelName(): String
    fun speechReady(): Boolean
    fun ocrReady(): Boolean
    /** null queries the current/latest task; an explicit id resolves pending, active and alias ids. */
    fun statusFor(taskId: String? = null): McpTaskStatus?
    /** Foreground package/label when the accessibility service is connected; read-only. */
    fun foregroundInfo(): ForegroundAppInfo? = null
    fun pendingConfirmation(): PendingConfirmationInfo?
    fun isBusy(): Boolean
    fun recentTasks(limit: Int): List<RecordItem>
    suspend fun submit(instruction: String): SubmitResult
    suspend fun stop(): Boolean
    suspend fun appendInstruction(text: String): Boolean
    suspend fun confirmText(text: String, instanceId: String?): LiveSubmitResult
    suspend fun recognizeAudio(wav: ByteArray): AudioRecognitionResult
    suspend fun captureScreenFrame(): ScreenFrameResult
    fun liveState(): LiveState?
    /** H19-06: freeze state + session/connection/epoch binding at the first valid request entry. */
    fun beginLiveTextRequest(): LiveRequestContext = LiveRequestContext(liveState())
    suspend fun startWebLive(): LiveStartResult
    suspend fun stopWebLive(): LiveStopResult
    suspend fun liveText(text: String, instanceId: String?): LiveSubmitResult
    /** H19-06: submit using the exact context frozen by [beginLiveTextRequest]. */
    suspend fun liveTextWithContext(
        text: String,
        instanceId: String?,
        context: LiveRequestContext,
    ): LiveSubmitResult = liveText(text, instanceId)
    /**
     * M16-06: structured /api/stop receipt. Default keeps legacy boolean implementations while
     * letting production/backend fakes surface persistence_unavailable/retryable truthfully.
     */
    suspend fun stopWithReceipt(): LiveSubmitResult =
        if (stop()) {
            LiveSubmitResult("stopped", "已终止当前任务", cancelState = "requested")
        } else {
            LiveSubmitResult("rejected", "当前没有正在执行的任务", errorCode = "no_active_task")
        }
    fun recordingState(): RecordingState?
    suspend fun startRecording(source: String): RecordingOpResult
    suspend fun stopRecording(): RecordingOpResult
    fun openWebLiveAudio(emit: (WebLiveAudioEvent) -> Unit): WebLiveAudioOpenResult
    fun closeWebLiveAudio()
}

data class WebConsoleState(
    val running: Boolean = false,
    val port: Int = 28766,
    val allowLan: Boolean = false,
    val error: String? = null,
    val lanAddresses: List<String> = emptyList(),
)

/**
 * Self-contained HTTPS web console server (pure JVM, no Android imports).
 * Serves the static console page and a cookie-authenticated JSON API.
 * Confirmation requires an exact approve/deny phrase while a confirmation is pending; MCP has no path.
 */
class WebConsoleServer(
    private val backend: WebConsoleBackend,
    private val security: WebConsoleSecurity,
    private val sslContextProvider: () -> SSLContext,
    private val htmlProvider: () -> String,
    private val logoProvider: (() -> ByteArray?)? = null,
    private val portProvider: () -> Int,
    private val allowLanProvider: () -> Boolean,
    private val deviceNameProvider: () -> String = { backend.deviceName() },
    private val lanAddressesProvider: () -> List<String> = { WebTls.lanIpv4Addresses() },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val _state = MutableStateFlow(WebConsoleState())
    val state: StateFlow<WebConsoleState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var acceptThread: Thread? = null
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile
    private var cachedHtml: String? = null
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val wsLock = Any()
    private var activeWs: ActiveWs? = null

    fun lanAddresses(): List<String> = runCatching { lanAddressesProvider() }.getOrDefault(emptyList())

    fun start(): Boolean {
        if (running.get()) return true
        val requestedPort = portProvider().coerceIn(0, 65535)
        val allowLan = allowLanProvider()
        val bindHost = if (allowLan) "0.0.0.0" else "127.0.0.1"
        try {
            security.ensurePin()
            val sslContext = sslContextProvider()
            val socket = sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(bindHost, requestedPort))
            serverSocket = socket
            val actualPort = socket.localPort
            val pool = Executors.newCachedThreadPool()
            executor = pool
            running.set(true)
            val addresses = if (allowLan) lanAddresses() else emptyList()
            _state.value = WebConsoleState(
                running = true,
                port = actualPort,
                allowLan = allowLan,
                error = null,
                lanAddresses = addresses,
            )
            val thread = Thread {
                while (running.get()) {
                    try {
                        val client = socket.accept()
                        clients.add(client)
                        try {
                            pool.execute { handleConnection(client) }
                        } catch (_: Exception) {
                            clients.remove(client)
                            runCatching { client.close() }
                        }
                    } catch (_: SocketException) {
                        break
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }
            thread.name = "droidcue-web-accept"
            thread.isDaemon = true
            acceptThread = thread
            thread.start()
            return true
        } catch (e: Exception) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            runCatching { executor?.shutdownNow() }
            executor = null
            running.set(false)
            val message = when (e) {
                is WebTlsException -> e.message ?: "HTTPS 证书初始化失败"
                else -> "网页控制台启动失败：${e.message ?: "端口被占用或权限不足"}"
            }
            _state.value = WebConsoleState(
                running = false,
                port = requestedPort,
                allowLan = allowLan,
                error = message,
                lanAddresses = emptyList(),
            )
            return false
        }
    }

    fun stop() {
        running.set(false)
        runCatching { closeActiveWebSocket() }
        runCatching { backend.closeWebLiveAudio() }
        runCatching { serverSocket?.close() }
        serverSocket = null
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        runCatching { executor?.shutdownNow() }
        executor = null
        acceptThread?.interrupt()
        acceptThread = null
        val prev = _state.value
        _state.value = WebConsoleState(
            running = false,
            port = prev.port,
            allowLan = prev.allowLan,
            error = null,
            lanAddresses = emptyList(),
        )
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 15_000
                val input = BufferedInputStream(s.getInputStream())
                val output = s.getOutputStream()
                handleRequest(s, input, output)
            }
        } catch (_: Exception) {
            // TLS handshake failures, probes, timeouts, or disconnects: close silently.
        } finally {
            clients.remove(socket)
        }
    }

    private fun handleWebSocketRequest(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        method: String,
        headers: Map<String, String>,
    ) {
        if (method != "GET") {
            methodNotAllowed(output, "GET")
            return
        }
        val upgrade = headers["upgrade"]?.trim()?.lowercase()
        val clientKey = headers["sec-websocket-key"]?.trim()
        if (upgrade != "websocket" || clientKey.isNullOrEmpty()) {
            respondJson(output, 400, errorJson("bad_request", "需要 WebSocket 升级请求"))
            return
        }
        val sessionId = cookieValue(headers["cookie"], COOKIE_NAME)
        if (!security.validateSession(sessionId)) {
            respondJson(output, 401, errorJson("unauthorized", "请先输入访问码"))
            return
        }
        if (headers["sec-websocket-version"]?.trim() != "13") {
            respondJson(
                output,
                426,
                errorJson("upgrade_required", "仅支持 WebSocket 版本 13"),
                mapOf("Sec-WebSocket-Version" to "13"),
            )
            return
        }
        val handshake = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: ")
            append(WebSocketCodec.acceptKey(clientKey))
            append("\r\n\r\n")
        }
        try {
            output.write(handshake.toByteArray(Charsets.US_ASCII))
            output.flush()
        } catch (_: Exception) {
            return
        }
        runCatching { socket.soTimeout = 0 }
        handleWebSocket(socket, input, output)
    }

    private fun handleWebSocket(socket: Socket, input: InputStream, output: OutputStream) {
        val ws = ActiveWs(socket, output)
        val busy = synchronized(wsLock) {
            if (activeWs != null) {
                true
            } else {
                activeWs = ws
                false
            }
        }
        if (busy) {
            ws.sendErrorAndClose("busy", "已有网页语音连接", WebSocketCodec.CLOSE_POLICY_VIOLATION)
            return
        }
        var handle: WebLiveAudioHandle? = null
        try {
            val opened = try {
                backend.openWebLiveAudio { event -> dispatchAudioEvent(ws, event) }
            } catch (e: Exception) {
                WebLiveAudioOpenResult.Error(
                    "internal_error",
                    e.message?.takeIf { it.isNotBlank() } ?: "服务器内部错误",
                )
            }
            when (opened) {
                is WebLiveAudioOpenResult.Error -> {
                    ws.sendErrorAndClose(opened.code, opened.message, WebSocketCodec.CLOSE_POLICY_VIOLATION)
                    return
                }
                is WebLiveAudioOpenResult.Ok -> handle = opened.handle
            }
            val session = handle ?: return
            val parser = WebSocketFrameParser()
            val assembler = WebSocketMessageAssembler()
            val buffer = ByteArray(16 * 1024)
            var running = true
            while (running) {
                val read = try {
                    input.read(buffer)
                } catch (_: Exception) {
                    break
                }
                if (read < 0) break
                val frames = try {
                    parser.feed(buffer, 0, read)
                } catch (e: WebSocketProtocolException) {
                    ws.sendCloseAndDisconnect(e.closeCode)
                    break
                }
                for (frame in frames) {
                    val messages = try {
                        assembler.accept(frame)
                    } catch (e: WebSocketProtocolException) {
                        ws.sendCloseAndDisconnect(e.closeCode)
                        running = false
                        break
                    }
                    for (message in messages) {
                        when (message) {
                            is WebSocketMessage.Binary -> session.feedPcm16(message.payload)
                            is WebSocketMessage.Text -> Unit
                            is WebSocketMessage.Ping -> ws.sendPong(message.payload)
                            is WebSocketMessage.Pong -> Unit
                            is WebSocketMessage.Close -> {
                                ws.sendCloseAndDisconnect(message.code ?: WebSocketCodec.CLOSE_NORMAL)
                                running = false
                                break
                            }
                        }
                    }
                    if (!running) break
                }
            }
        } catch (_: Exception) {
            // Network/write errors: cleanup below closes the session.
        } finally {
            synchronized(wsLock) {
                if (activeWs === ws) activeWs = null
            }
            ws.closeQuietly()
            runCatching { handle?.close() }
        }
    }

    private fun closeActiveWebSocket() {
        val ws = synchronized(wsLock) {
            val current = activeWs
            activeWs = null
            current
        }
        ws?.sendLiveStoppedAndClose()
    }

    private fun dispatchAudioEvent(ws: ActiveWs, event: WebLiveAudioEvent) {
        when (event) {
            is WebLiveAudioEvent.Partial -> ws.sendJson(buildJsonObject {
                put("type", "partial")
                put("text", event.text)
            })
            is WebLiveAudioEvent.Final -> ws.sendJson(buildJsonObject {
                put("type", "final")
                put("text", event.text)
            })
            is WebLiveAudioEvent.Result -> ws.sendJson(buildJsonObject {
                put("type", "result")
                put("action", event.action)
                put("message", event.message)
                if (event.taskId != null) put("task_id", event.taskId)
                put("text", event.text)
                // M17-06: mirror /api/live/text structured cancellation/failure fields.
                event.errorCode?.let {
                    put("error", it)
                    put("error_code", it)
                }
                if (event.retryable) put("retryable", true)
                event.cancelReason?.let { put("cancel_reason", it) }
                event.cancelState?.let { put("cancel_state", it) }
            })
            is WebLiveAudioEvent.Error -> ws.sendJsonThenClose(
                buildJsonObject {
                    put("type", "error")
                    if (event.code.isNotBlank()) put("code", event.code)
                    put("message", event.message)
                },
                WebSocketCodec.CLOSE_GOING_AWAY,
            )
        }
    }

    private inner class ActiveWs(
        private val socket: Socket,
        private val output: OutputStream,
    ) {
        private val lock = Any()
        private var closed = false
        private var closeSent = false

        fun sendJson(body: JsonObject): Boolean = synchronized(lock) {
            writeFrameLocked(WebSocketCodec.encodeTextFrame(json.encodeToString(JsonObject.serializer(), body)))
        }

        fun sendPong(payload: ByteArray): Boolean = synchronized(lock) {
            writeFrameLocked(WebSocketCodec.encodePong(payload))
        }

        fun sendErrorAndClose(code: String, message: String, closeCode: Int) {
            sendJsonThenClose(
                buildJsonObject {
                    put("type", "error")
                    if (code.isNotBlank()) put("code", code)
                    put("message", message)
                },
                closeCode,
            )
        }

        fun sendJsonThenClose(body: JsonObject, closeCode: Int) {
            synchronized(lock) {
                if (closed) return
                if (!closeSent) {
                    runCatching {
                        output.write(WebSocketCodec.encodeTextFrame(json.encodeToString(JsonObject.serializer(), body)))
                    }
                }
                finishCloseLocked(closeCode)
            }
        }

        fun sendLiveStoppedAndClose() {
            synchronized(lock) {
                if (closed) return
                if (!closeSent) {
                    runCatching { output.write(WebSocketCodec.encodeTextFrame("{\"type\":\"live_stopped\"}")) }
                }
                finishCloseLocked(WebSocketCodec.CLOSE_GOING_AWAY)
            }
        }

        fun sendCloseAndDisconnect(code: Int) {
            synchronized(lock) {
                if (closed) return
                finishCloseLocked(code)
            }
        }

        fun closeQuietly() {
            synchronized(lock) {
                closed = true
                runCatching { socket.close() }
            }
        }

        private fun finishCloseLocked(code: Int) {
            if (!closeSent) {
                closeSent = true
                runCatching {
                    output.write(WebSocketCodec.encodeCloseFrame(code))
                    output.flush()
                }
            }
            closed = true
            runCatching { socket.close() }
        }

        private fun writeFrameLocked(frame: ByteArray): Boolean {
            if (closed) return false
            return try {
                output.write(frame)
                output.flush()
                true
            } catch (_: Exception) {
                closed = true
                runCatching { socket.close() }
                false
            }
        }
    }

    private fun handleRequest(socket: Socket, input: InputStream, output: OutputStream) {
        val head = readHead(input) ?: return
        val method = head.method
        val path = head.path.substringBefore('?')
        val headers = head.headers
        val contentLengthHeader = headers["content-length"]
        val contentLength = contentLengthHeader?.trim()?.toIntOrNull()
        val hasContentLength = contentLength != null && contentLength >= 0

        if (path == "/ws/live") {
            handleWebSocketRequest(socket, input, output, method, headers)
            return
        }

        if (path == "/api/pair") {
            if (method != "POST") {
                methodNotAllowed(output, "POST")
                return
            }
            val body = readJsonBody(output, socket, input, hasContentLength, contentLength) ?: return
            handlePair(output, body)
            return
        }

        if (path.startsWith("/api/")) {
            val sessionId = cookieValue(headers["cookie"], COOKIE_NAME)
            if (!security.validateSession(sessionId)) {
                // Drain small JSON bodies so closing the socket does not reset the response before the client reads it.
                if (method == "POST" && contentLength != null && contentLength in 1..MAX_JSON_BODY) {
                    runCatching { readBody(input, contentLength) }
                }
                respondJson(output, 401, errorJson("unauthorized", "请先输入访问码"))
                return
            }
            when (path) {
                "/api/logout" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    if (!checkBodyHeaders(output, hasContentLength, contentLength, MAX_JSON_BODY)) return
                    readBody(input, contentLength ?: 0)
                    security.revokeSession(sessionId)
                    respondJson(
                        output,
                        200,
                        buildJsonObject { put("ok", true) },
                        mapOf("Set-Cookie" to clearCookie()),
                    )
                }
                "/api/state" -> {
                    if (method != "GET") {
                        methodNotAllowed(output, "GET")
                        return
                    }
                    respondJson(output, 200, buildStateJson())
                }
                "/api/task" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    val body = readJsonBody(output, socket, input, hasContentLength, contentLength) ?: return
                    handleTask(output, body)
                }
                "/api/task/status" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    val body = readJsonBody(output, socket, input, hasContentLength, contentLength) ?: return
                    handleTaskStatus(output, body)
                }
                "/api/stop" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    if (!checkBodyHeaders(output, hasContentLength, contentLength, MAX_JSON_BODY)) return
                    readBody(input, contentLength ?: 0)
                    val stopped = try {
                        runBlocking { backend.stopWithReceipt() }
                    } catch (_: Exception) {
                        respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
                        return
                    }
                    when {
                        stopped.action == "stopped" -> respondJson(
                            output,
                            200,
                            buildJsonObject {
                                put("ok", true)
                                if (stopped.message.isNotBlank()) put("message", stopped.message)
                                stopped.cancelState?.let { put("cancel_state", it) }
                                stopped.cancelReason?.let { put("cancel_reason", it) }
                            },
                        )
                        stopped.retryable || stopped.errorCode == "persistence_unavailable" -> respondJson(
                            output,
                            503,
                            buildJsonObject {
                                put("ok", false)
                                put("error", stopped.errorCode ?: "persistence_unavailable")
                                put("action", "rejected")
                                put("message", stopped.message.ifBlank { "取消尚未持久化，可重试" })
                                put("retryable", true)
                                stopped.cancelReason?.let { put("cancel_reason", it) }
                                stopped.cancelState?.let { put("cancel_state", it) }
                            },
                        )
                        else -> respondJson(output, 409, errorJson("no_active_task", "当前没有正在执行的任务"))
                    }
                }
                "/api/instruction" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    val body = readJsonBody(output, socket, input, hasContentLength, contentLength) ?: return
                    handleInstruction(output, body)
                }
                "/api/confirm" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    val body = readJsonBody(output, socket, input, hasContentLength, contentLength) ?: return
                    handleConfirm(output, body)
                }
                "/api/live/start" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    if (!checkBodyHeaders(output, hasContentLength, contentLength, MAX_JSON_BODY)) return
                    readBody(input, contentLength ?: 0)
                    handleLiveStart(output)
                }
                "/api/live/stop" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    if (!checkBodyHeaders(output, hasContentLength, contentLength, MAX_JSON_BODY)) return
                    readBody(input, contentLength ?: 0)
                    handleLiveStop(output)
                }
                "/api/live/text" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    val body = readJsonBody(output, socket, input, hasContentLength, contentLength) ?: return
                    handleLiveText(output, body)
                }
                "/api/recording/start" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    if (!checkBodyHeaders(output, hasContentLength, contentLength, MAX_JSON_BODY)) return
                    readBody(input, contentLength ?: 0)
                    handleRecordingStart(output)
                }
                "/api/recording/stop" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    if (!checkBodyHeaders(output, hasContentLength, contentLength, MAX_JSON_BODY)) return
                    readBody(input, contentLength ?: 0)
                    handleRecordingStop(output)
                }
                "/api/audio/recognize" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    val contentType = headers["content-type"].orEmpty().lowercase()
                    if (!contentType.startsWith("audio/wav")) {
                        respondJson(output, 400, errorJson("bad_audio", BAD_AUDIO_MESSAGE))
                        return
                    }
                    if (!checkBodyHeaders(output, hasContentLength, contentLength, MAX_AUDIO_BODY)) return
                    runCatching { socket.soTimeout = 30_000 }
                    val body = readBody(input, contentLength ?: 0)
                    handleAudio(output, body)
                }
                "/api/screen/frame" -> {
                    if (method != "POST") {
                        methodNotAllowed(output, "POST")
                        return
                    }
                    if (!checkBodyHeaders(output, hasContentLength, contentLength, MAX_JSON_BODY)) return
                    readBody(input, contentLength ?: 0)
                    handleScreenFrame(output)
                }
                else -> respondJson(output, 404, errorJson("not_found", "未找到该接口"))
            }
            return
        }

        when (path) {
            "/" -> {
                if (method != "GET") {
                    methodNotAllowed(output, "GET")
                    return
                }
                val html = try {
                    cachedHtml ?: htmlProvider().also { cachedHtml = it }
                } catch (_: Exception) {
                    null
                }
                if (html == null) {
                    respondJson(output, 500, errorJson("internal_error", "网页资源加载失败"))
                } else {
                    respond(
                        output,
                        200,
                        "text/html; charset=utf-8",
                        html.toByteArray(Charsets.UTF_8),
                        mapOf(
                            "Content-Security-Policy" to HTML_CSP,
                            "X-Frame-Options" to "DENY",
                        ),
                    )
                }
            }
            "/logo.png" -> {
                if (method != "GET") {
                    methodNotAllowed(output, "GET")
                    return
                }
                val logo = try {
                    logoProvider?.invoke()
                } catch (_: Exception) {
                    null
                }
                if (logo == null || logo.isEmpty()) {
                    respondJson(output, 404, errorJson("not_found", "未找到该页面"))
                } else {
                    respond(output, 200, "image/png", logo)
                }
            }
            "/favicon.ico" -> {
                if (method != "GET") {
                    methodNotAllowed(output, "GET")
                    return
                }
                respond(output, 204, null, ByteArray(0))
            }
            else -> respondJson(output, 404, errorJson("not_found", "未找到该页面"))
        }
    }

    private fun handlePair(output: OutputStream, body: JsonObject) {
        val code = body["code"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }?.trim()
        if (code.isNullOrEmpty()) {
            respondJson(output, 400, errorJson("bad_request", "请输入访问码"))
            return
        }
        when (val outcome = security.attemptPair(code)) {
            is PairOutcome.Ok -> respondJson(
                output,
                200,
                buildJsonObject { put("ok", true) },
                mapOf("Set-Cookie" to "$COOKIE_NAME=${outcome.sessionId}; HttpOnly; SameSite=Strict; Path=/; Secure; Max-Age=${WebConsoleSecurity.SESSION_MAX_AGE_SECONDS}"),
            )
            PairOutcome.Invalid -> respondJson(output, 401, errorJson("invalid_code", "访问码不正确"))
            is PairOutcome.Locked -> respondJson(
                output,
                429,
                buildJsonObject {
                    put("error", "too_many_attempts")
                    put("message", "尝试过多，请稍后再试")
                    put("retry_after_s", outcome.retryAfterSeconds)
                },
                mapOf("Retry-After" to outcome.retryAfterSeconds.toString()),
            )
        }
    }

    private fun handleTask(output: OutputStream, body: JsonObject) {
        val instruction = stringField(body, "instruction").trim()
        if (instruction.isEmpty()) {
            respondJson(output, 400, errorJson("empty_instruction", "请输入任务内容"))
            return
        }
        if (instruction.length > MAX_INSTRUCTION_CHARS) {
            respondJson(output, 400, errorJson("instruction_too_long", "指令过长（最多 $MAX_INSTRUCTION_CHARS 字）"))
            return
        }
        val result = try {
            runBlocking { backend.submit(instruction) }
        } catch (_: Exception) {
            respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
            return
        }
        when (result) {
            is SubmitResult.Started -> respondJson(
                output,
                202,
                buildJsonObject {
                    put("ok", true)
                    put("task_id", result.taskId)
                    put("status", "running")
                },
            )
            is SubmitResult.Busy -> respondJson(
                output,
                409,
                buildJsonObject {
                    put("error", "busy")
                    put("message", "手机正在执行其他任务，请先等待或点击停止")
                    put("active_task_id", result.activeTaskId)
                },
            )
            is SubmitResult.Cancelled -> respondJson(
                output,
                409,
                buildJsonObject {
                    put("error", "cancelled")
                    put("message", result.message)
                    put("task_id", result.taskId)
                },
            )
            is SubmitResult.PersistenceUnavailable -> respondJson(
                output,
                503,
                buildJsonObject {
                    put("error", "persistence_unavailable")
                    put("message", result.message)
                    result.taskId?.let { put("task_id", it) }
                },
            )
            is SubmitResult.Error -> respondJson(output, 422, errorJson("submit_failed", result.message))
        }
    }

    private fun handleTaskStatus(output: OutputStream, body: JsonObject) {
        val taskId = stringField(body, "task_id").trim()
        if (taskId.isEmpty()) {
            respondJson(output, 400, errorJson("missing_task_id", "缺少 task_id"))
            return
        }
        if (taskId.length > 128) {
            respondJson(output, 400, errorJson("bad_request", "task_id 过长"))
            return
        }
        val status = try {
            backend.statusFor(taskId)
        } catch (_: Exception) {
            respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
            return
        }
        if (status == null) {
            respondJson(output, 404, errorJson("task_not_found", "未找到该任务"))
            return
        }
        val pending = runCatching { backend.pendingConfirmation() }.getOrNull()
        respondJson(
            output,
            200,
            buildJsonObject {
                put("ok", true)
                put("task", taskJson(status, pending))
                put("server_time", clock())
            },
        )
    }

    private fun handleInstruction(output: OutputStream, body: JsonObject) {
        val text = stringField(body, "text").trim()
        if (text.isEmpty()) {
            respondJson(output, 400, errorJson("empty_instruction", "请输入补充内容"))
            return
        }
        if (text.length > MAX_INSTRUCTION_CHARS) {
            respondJson(output, 400, errorJson("instruction_too_long", "指令过长（最多 $MAX_INSTRUCTION_CHARS 字）"))
            return
        }
        val accepted = try {
            runBlocking { backend.appendInstruction(text) }
        } catch (_: Exception) {
            respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
            return
        }
        if (accepted) {
            respondJson(output, 200, buildJsonObject { put("ok", true) })
        } else {
            respondJson(output, 409, errorJson("no_active_task", "当前没有正在执行的任务"))
        }
    }

    private fun handleLiveStart(output: OutputStream) {
        val result = try {
            runBlocking { backend.startWebLive() }
        } catch (_: Exception) {
            respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
            return
        }
        if (result.ok) {
            respondJson(
                output,
                200,
                buildJsonObject {
                    put("ok", true)
                    put("message", result.message.ifBlank { "已开启实时指令" })
                },
            )
        } else {
            respondJson(
                output,
                409,
                errorJson(result.code.ifBlank { "live_conflict" }, result.message.ifBlank { "无法开启实时指令" }),
            )
        }
    }

    private fun handleLiveStop(output: OutputStream) {
        runCatching { closeActiveWebSocket() }
        runCatching { backend.closeWebLiveAudio() }
        val result = try {
            runBlocking { backend.stopWebLive() }
        } catch (_: Exception) {
            respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
            return
        }
        if (result.ok) {
            val segment = result.segment
            respondJson(
                output,
                200,
                buildJsonObject {
                    put("ok", true)
                    put("message", result.message.ifBlank { "已停止实时指令" })
                    put("segment_saved", segment != null)
                    if (segment != null) {
                        put("segment_id", segment.id)
                        put("segment_title", segment.title)
                        put("segment_steps", segment.actions.size)
                    }
                    result.cancelState?.let { put("cancel_state", it) }
                    result.cancelReason?.let { put("cancel_reason", it) }
                },
            )
        } else {
            respondJson(
                output,
                409,
                buildJsonObject {
                    put("ok", false)
                    put("error", result.code.ifBlank { result.errorCode ?: "live_stop_failed" })
                    put("message", result.message.ifBlank { "无法停止实时指令" })
                    if (result.retryable) put("retryable", true)
                    result.cancelReason?.let { put("cancel_reason", it) }
                    result.cancelState?.let { put("cancel_state", it) }
                    result.segment?.let { segment ->
                        put("segment_saved", true)
                        put("segment_id", segment.id)
                        put("segment_title", segment.title)
                        put("segment_steps", segment.actions.size)
                    }
                },
            )
        }
    }

    private fun handleConfirm(output: OutputStream, body: JsonObject) {
        val text = stringField(body, "text").trim()
        if (text.isEmpty()) {
            respondJson(output, 400, errorJson("empty_confirmation", "请输入「允许」或「拒绝」"))
            return
        }
        if (text.length > 64) {
            respondJson(output, 400, errorJson("confirmation_too_long", "确认内容过长，请输入「允许」或「拒绝」"))
            return
        }
        // The confirmation instance captured when the banner was rendered must be echoed back;
        // never fall back to whatever happens to be pending when this request lands.
        val instanceId = stringField(body, "instance_id").trim()
        if (instanceId.isEmpty()) {
            respondJson(output, 400, errorJson("missing_instance_id", "确认已变化，请刷新后重试"))
            return
        }
        val result = try {
            runBlocking { backend.confirmText(text, instanceId) }
        } catch (_: Exception) {
            respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
            return
        }
        if (result.action == "confirmed") {
            respondJson(
                output,
                200,
                buildJsonObject {
                    put("ok", true)
                    put("action", result.action)
                    put("message", result.message)
                },
            )
        } else {
            respondJson(
                output,
                409,
                buildJsonObject {
                    put("error", "confirmation_rejected")
                    put("action", "rejected")
                    put("message", result.message.ifBlank { "确认未生效，请输入「允许」或「拒绝」" })
                },
            )
        }
    }

    private fun handleLiveText(output: OutputStream, body: JsonObject) {
        val text = stringField(body, "text").trim()
        if (text.isEmpty()) {
            respondJson(output, 400, errorJson("empty_instruction", "请输入实时指令"))
            return
        }
        if (text.length > MAX_INSTRUCTION_CHARS) {
            respondJson(output, 400, errorJson("instruction_too_long", "指令过长（最多 $MAX_INSTRUCTION_CHARS 字）"))
            return
        }
        // H19-06: freeze state + binding once at the first valid HTTP entry and carry that exact
        // context through routing/submission; a stopped session can never be replaced by new B.
        val requestContext = try {
            backend.beginLiveTextRequest()
        } catch (_: Exception) {
            LiveRequestContext(null)
        }
        val live = requestContext.state
        if (live == null || !live.active) {
            respondJson(output, 409, errorJson("live_not_active", "请先开启实时指令"))
            return
        }
        if (live.client == "phone") {
            respondJson(output, 409, errorJson("phone_live_active", "手机正在实时指令中，请在手机上操作"))
            return
        }
        val instanceId = stringField(body, "instance_id").trim().takeIf { it.isNotEmpty() }
        val result = try {
            runBlocking { backend.liveTextWithContext(text, instanceId, requestContext) }
        } catch (_: Exception) {
            respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
            return
        }
        when (result.action) {
            "submitted", "appended", "replaced", "stopped", "confirmed" -> respondJson(
                output,
                200,
                buildJsonObject {
                    put("ok", true)
                    put("action", result.action)
                    put("message", result.message)
                    if (result.taskId != null) put("task_id", result.taskId)
                    result.cancelState?.let { put("cancel_state", it) }
                    result.cancelReason?.let { put("cancel_reason", it) }
                },
            )
            else -> {
                val persistenceFailed = result.retryable || result.errorCode == "persistence_unavailable"
                respondJson(
                    output,
                    if (persistenceFailed) 503 else 409,
                    buildJsonObject {
                        put("ok", false)
                        put("error", result.errorCode ?: "live_rejected")
                        put("action", "rejected")
                        put("message", result.message.ifBlank { "实时指令未执行" })
                        if (persistenceFailed) put("retryable", true)
                        result.cancelReason?.let { put("cancel_reason", it) }
                        result.cancelState?.let { put("cancel_state", it) }
                    },
                )
            }
        }
    }

    private fun handleScreenFrame(output: OutputStream) {
        val result = try {
            runBlocking { backend.captureScreenFrame() }
        } catch (_: Exception) {
            respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
            return
        }
        when (result) {
            is ScreenFrameResult.Ok -> respondJson(
                output,
                200,
                buildJsonObject {
                    put("ok", true)
                    put("image", "data:image/jpeg;base64,${result.imageBase64}")
                    put("width", result.width)
                    put("height", result.height)
                    put("captured_at", result.capturedAt)
                },
            )
            is ScreenFrameResult.Blocked -> respondJson(
                output,
                409,
                errorJson(result.code.ifBlank { "screen_blocked" }, result.message.ifBlank { "当前页面无法查看屏幕" }),
            )
            is ScreenFrameResult.Error -> respondJson(
                output,
                result.httpStatus.coerceIn(400, 599),
                errorJson(result.code.ifBlank { "screen_failed" }, result.message.ifBlank { "获取屏幕画面失败" }),
            )
        }
    }

    private fun handleRecordingStart(output: OutputStream) {
        val result = try {
            runBlocking { backend.startRecording("web") }
        } catch (_: Exception) {
            respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
            return
        }
        if (result.ok) {
            val recording = runCatching { backend.recordingState() }.getOrNull()
            respondJson(
                output,
                200,
                buildJsonObject {
                    put("ok", true)
                    put("message", result.message.ifBlank { "已开始录制" })
                    if (recording != null && recording.active) {
                        putJsonObject("recording") {
                            put("active", true)
                            put("started_at", recording.startedAt)
                            put("steps", recording.stepCount)
                        }
                    }
                },
            )
        } else {
            respondJson(
                output,
                409,
                errorJson(result.code.ifBlank { "recording_start_failed" }, result.message.ifBlank { "无法开始录制" }),
            )
        }
    }

    private fun handleRecordingStop(output: OutputStream) {
        val result = try {
            runBlocking { backend.stopRecording() }
        } catch (_: Exception) {
            respondJson(output, 500, errorJson("internal_error", "服务器内部错误"))
            return
        }
        if (result.ok) {
            val segment = result.segment
            respondJson(
                output,
                200,
                buildJsonObject {
                    put("ok", true)
                    put("message", result.message.ifBlank { "已保存片段" })
                    put("segment_id", segment?.id.orEmpty())
                    put("title", segment?.title.orEmpty())
                    put("steps", segment?.actions?.size ?: result.steps)
                },
            )
        } else {
            respondJson(
                output,
                409,
                errorJson(result.code.ifBlank { "recording_stop_failed" }, result.message.ifBlank { "无法停止录制" }),
            )
        }
    }

    private fun handleAudio(output: OutputStream, wav: ByteArray) {
        val outcome = try {
            runBlocking { backend.recognizeAudio(wav) }
        } catch (e: Exception) {
            val message = e.message?.takeIf { it.isNotBlank() } ?: "离线语音识别失败"
            respondJson(output, 500, errorJson("recognize_failed", message))
            return
        }
        when (outcome) {
            is AudioRecognitionResult.Ok -> respondJson(
                output,
                200,
                buildJsonObject {
                    put("text", outcome.text)
                    put("duration_ms", outcome.durationMs)
                },
            )
            is AudioRecognitionResult.Error -> respondJson(
                output,
                outcome.httpStatus,
                errorJson(outcome.code, outcome.message),
            )
        }
    }

    private fun readJsonBody(
        output: OutputStream,
        socket: Socket,
        input: InputStream,
        hasContentLength: Boolean,
        contentLength: Int?,
    ): JsonObject? {
        if (!checkBodyHeaders(output, hasContentLength, contentLength, MAX_JSON_BODY)) return null
        runCatching { socket.soTimeout = 15_000 }
        val body = readBody(input, contentLength ?: 0)
        val text = String(body, Charsets.UTF_8)
        if (text.isBlank()) {
            respondJson(output, 400, errorJson("bad_request", "请求体必须是 JSON"))
            return null
        }
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
        if (obj == null) {
            respondJson(output, 400, errorJson("bad_request", "请求体必须是 JSON"))
            return null
        }
        return obj
    }

    private fun checkBodyHeaders(
        output: OutputStream,
        hasContentLength: Boolean,
        contentLength: Int?,
        maxBytes: Int,
    ): Boolean {
        if (!hasContentLength || contentLength == null) {
            respondJson(output, 411, errorJson("length_required", "需要 Content-Length 请求头"))
            return false
        }
        if (contentLength > maxBytes) {
            respondJson(output, 413, errorJson("payload_too_large", "请求体过大"))
            return false
        }
        return true
    }

    private fun buildStateJson(): JsonObject = buildJsonObject {
        put("device", deviceNameProvider())
        put("web_port", _state.value.port)
        putJsonObject("accessibility") {
            put("ready", backend.accessibilityReady())
            put("message", backend.accessibilityMessage())
        }
        putJsonObject("model") {
            put("configured", backend.modelConfigured())
            put("name", backend.modelName())
        }
        putJsonObject("speech") { put("ready", backend.speechReady()) }
        putJsonObject("ocr") { put("ready", backend.ocrReady()) }
        put("busy", backend.isBusy())
        val foreground = runCatching { backend.foregroundInfo() }.getOrNull()
        if (foreground == null) {
            put("foreground", JsonNull)
        } else {
            putJsonObject("foreground") {
                put("package", foreground.packageName)
                put("label", foreground.label)
                put("is_self", foreground.isSelf)
            }
        }
        val task = backend.statusFor()
        if (task == null) {
            put("task", JsonNull)
        } else {
            val pendingConfirmation = runCatching { backend.pendingConfirmation() }.getOrNull()
            put("task", taskJson(task, pendingConfirmation))
        }
        val live = runCatching { backend.liveState() }.getOrNull()
        if (live == null || !live.active) {
            put("live", JsonNull)
        } else {
            putJsonObject("live") {
                put("active", true)
                put("client", live.client)
                put("partial", live.partial)
                putJsonArray("lines") {
                    live.lines.forEach { line ->
                        add(buildJsonObject {
                            put("kind", line.kind)
                            put("text", line.text)
                            put("task_id", line.taskId)
                            put("status", line.status)
                            put("terminal", line.terminal)
                            put("error_code", line.errorCode)
                            put("summary", line.summary)
                            put("waiting_confirmation", line.waitingConfirmation)
                        })
                    }
                }
            }
        }
        val recording = runCatching { backend.recordingState() }.getOrNull()
        if (recording == null || !recording.active) {
            put("recording", JsonNull)
        } else {
            putJsonObject("recording") {
                put("active", true)
                put("started_at", recording.startedAt)
                put("steps", recording.stepCount)
            }
        }
        val recent = backend.recentTasks(RECENT_LIMIT)
        putJsonArray("recent") { recent.forEach { add(recentJson(it)) } }
        put("server_time", clock())
    }

    private fun taskJson(status: McpTaskStatus, pendingConfirmation: PendingConfirmationInfo?): JsonObject = buildJsonObject {
        put("task_id", status.taskId)
        put("status", status.status)
        put("instruction", status.instruction)
        put("terminal", status.terminal)
        putJsonObject("progress") {
            put("step", status.progressStep)
            put("max_steps", AgentLoopPolicy.MAX_STEPS)
            put("last_action", status.lastAction)
            put("app", status.app)
        }
        if (status.summary != null || status.error != null || status.errorCode != null || status.cancelReason != null) {
            putJsonObject("result") {
                put("summary", status.summary ?: status.error ?: "")
                put("steps", status.stepCount)
                put("elapsed_ms", status.elapsedMs)
                put("error_code", status.errorCode)
                put("cancel_reason", status.cancelReason)
            }
        } else {
            put("result", JsonNull)
        }
        if (status.pendingUserActionType != null) {
            putJsonObject("pending_user_action") {
                put("type", status.pendingUserActionType)
                put("message", status.pendingUserMessage ?: "请在手机上处理")
            }
        } else {
            put("pending_user_action", JsonNull)
        }
        if (pendingConfirmation != null) {
            putJsonObject("pending_confirmation") {
                put("instance_id", pendingConfirmation.instanceId)
                put("title", pendingConfirmation.title)
                put("action", pendingConfirmation.action)
                put("target_app", pendingConfirmation.targetApp)
                put("risk_label", pendingConfirmation.riskLabel)
                put("risk_note", pendingConfirmation.riskNote)
                put("remaining_ms", pendingConfirmation.remainingMs)
                put("timeout_ms", pendingConfirmation.timeoutMs)
            }
        } else {
            put("pending_confirmation", JsonNull)
        }
        put("created_at", status.createdAt)
    }

    private fun recentJson(item: RecordItem): JsonObject = buildJsonObject {
        put("task_id", item.id)
        put("title", item.title)
        put("status", item.status.wire)
        put("source", item.sourceLabel)
        put("created_at", item.createdAt)
        put("elapsed_ms", item.elapsedMs)
        put("error", item.error)
        put("error_code", item.errorCode)
        put("cancel_reason", item.cancelReason)
    }

    private fun stringField(body: JsonObject, key: String): String =
        body[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }.orEmpty()

    private fun methodNotAllowed(output: OutputStream, allow: String) {
        respondJson(
            output,
            405,
            errorJson("method_not_allowed", "不支持的请求方法"),
            mapOf("Allow" to allow),
        )
    }

    private fun respondJson(
        output: OutputStream,
        status: Int,
        body: JsonObject,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val text = json.encodeToString(JsonObject.serializer(), body)
        respond(output, status, "application/json; charset=utf-8", text.toByteArray(Charsets.UTF_8), extraHeaders)
    }

    private fun respond(
        output: OutputStream,
        status: Int,
        contentType: String?,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val reason = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            409 -> "Conflict"
            411 -> "Length Required"
            413 -> "Payload Too Large"
            422 -> "Unprocessable Entity"
            426 -> "Upgrade Required"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            else -> "Error"
        }
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            if (contentType != null) append("Content-Type: $contentType\r\n")
            if (status != 204) append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
            append("\r\n")
        }
        runCatching {
            output.write(head.toByteArray(Charsets.UTF_8))
            if (body.isNotEmpty()) output.write(body)
            output.flush()
        }
    }

    private data class RequestHead(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
    )

    private fun readHead(input: InputStream): RequestHead? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val headers = mutableMapOf<String, String>()
        var count = 0
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            if (++count > MAX_HEADER_COUNT) return null
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        return RequestHead(parts[0].uppercase(), parts[1], headers)
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (out.size() == 0) null else String(out.toByteArray(), Charsets.UTF_8)
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                return if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                    String(bytes, 0, bytes.size - 1, Charsets.UTF_8)
                } else {
                    String(bytes, Charsets.UTF_8)
                }
            }
            if (out.size() >= MAX_LINE_BYTES) return null
            out.write(b)
        }
    }

    private fun readBody(input: InputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val bytes = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(bytes, read, length - read)
            if (n < 0) break
            read += n
        }
        return if (read == length) bytes else bytes.copyOf(read)
    }

    private fun cookieValue(header: String?, name: String): String? {
        if (header.isNullOrBlank()) return null
        for (part in header.split(';')) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            if (part.substring(0, idx).trim() == name) return part.substring(idx + 1).trim()
        }
        return null
    }

    private fun clearCookie(): String =
        "$COOKIE_NAME=; HttpOnly; SameSite=Strict; Path=/; Secure; Max-Age=0"

    private fun errorJson(code: String, message: String): JsonObject = buildJsonObject {
        put("error", code)
        put("message", message)
    }

    companion object {
        const val COOKIE_NAME = "dcweb"
        const val MAX_JSON_BODY = 64 * 1024
        const val MAX_AUDIO_BODY = 4 * 1024 * 1024
        const val MAX_INSTRUCTION_CHARS = 2000
        const val RECENT_LIMIT = 10
        const val BAD_AUDIO_MESSAGE = "需要 16 kHz 单声道 16 位 PCM WAV"
        const val HTML_CSP = "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self'"
        private const val MAX_HEADER_COUNT = 100
        private const val MAX_LINE_BYTES = 8192
    }
}
