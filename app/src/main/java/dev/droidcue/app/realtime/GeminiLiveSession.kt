package dev.droidcue.app.realtime

import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.provider.ToolSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini Live `BidiGenerateContent` session over an OkHttp WebSocket.
 *
 * One instance represents one WebSocket connection attempt; reconnection policy lives in
 * [RealtimeSessionStateMachine] / `RealtimeSessionManager`. No audio or image bytes are logged or
 * written to disk.
 *
 * - L4: before the setup handshake completes only a valid `setupComplete` or an explicit server
 *   error is accepted; any other inbound event fails the connection.
 * - H12/M1: both text and binary frames share the same bounded size limit and strict UTF-8 decode.
 * - M2: droppable media (audio/frames/text notices) respects the backpressure limit while tool
 *   receipts are sent reliably; a failed receipt is surfaced to the manager as uncertain.
 */
class GeminiLiveSession(
    private val client: OkHttpClient,
    private val config: RealtimeSessionConfig,
    private val listener: RealtimeSession.Listener,
    private val tools: List<ToolSpec> = AgentTools.specs,
    private val maxQueuedBytes: Long = MAX_QUEUED_BYTES,
) : RealtimeSession {

    private val _state = MutableStateFlow(RealtimeConnectionState.IDLE)
    override val state: StateFlow<RealtimeConnectionState> = _state.asStateFlow()

    private val closed = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val setupPayload: String = GeminiLiveProtocol.setupMessage(config, tools).toString()
    private val lock = Any()
    private var webSocket: WebSocket? = null
    @Volatile private var handshakeComplete: Boolean = false

    override fun connect() {
        var notifyConnecting = false
        synchronized(lock) {
            if (closed.get() || webSocket != null) return
            if (_state.value != RealtimeConnectionState.CONNECTING) {
                _state.value = RealtimeConnectionState.CONNECTING
                notifyConnecting = true
            }
            webSocket = client.newWebSocket(
                Request.Builder()
                    .url(GeminiLiveProtocol.websocketUrl(config.endpoint, config.apiKey))
                    .build(),
                socketListener,
            )
        }
        if (notifyConnecting) runCatching { listener.onStateChanged(RealtimeConnectionState.CONNECTING) }
    }

    override fun sendAudio(pcm16: ByteArray): Boolean {
        if (pcm16.isEmpty()) return false
        // Reject oversized PCM chunks before Base64/JSON expansion (budget per chunk).
        if (pcm16.size > GeminiLiveProtocol.MAX_AUDIO_CHUNK_BYTES) return false
        return send(GeminiLiveProtocol.audioInputMessage(pcm16), droppable = true)
    }

    override fun sendFrame(jpegBase64: String): Boolean {
        if (jpegBase64.isBlank()) return false
        return send(GeminiLiveProtocol.videoFrameMessage(jpegBase64), droppable = true)
    }

    override fun sendText(text: String): Boolean {
        if (text.isBlank()) return false
        return send(GeminiLiveProtocol.textInputMessage(text), droppable = true)
    }

    override fun sendToolResponse(functionResponses: List<JsonObject>): Boolean {
        if (functionResponses.isEmpty()) return false
        // Tool receipts are never dropped by the audio/frame backpressure policy (M2).
        return send(GeminiLiveProtocol.toolResponseMessage(functionResponses), droppable = false)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val socket = synchronized(lock) {
            val current = webSocket
            webSocket = null
            current
        }
        // User stop / timeout / privacy termination: immediately cancel the WebSocket so queued
        // audio/frames cannot keep sending and the connection is released without a graceful wait.
        runCatching { socket?.cancel() }
        updateState(RealtimeConnectionState.CLOSED)
    }

    private fun send(payload: JsonObject, droppable: Boolean): Boolean {
        if (closed.get() || _state.value != RealtimeConnectionState.CONNECTED) return false
        val socket = synchronized(lock) { webSocket } ?: return false
        val serialized = payload.toString()
        if (serialized.length > MAX_OUTBOUND_FRAME_CHARS) return false
        if (droppable) {
            // Backpressure: drop new audio/frames when OkHttp's send queue is already congested
            // (queueSize is the cumulative queued byte budget, not just an object count).
            val queued = runCatching { socket.queueSize() }.getOrDefault(0L)
            if (queued > maxQueuedBytes || queued + serialized.length > maxQueuedBytes) return false
        }
        return runCatching { socket.send(serialized) }.getOrDefault(false)
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (closed.get()) {
                runCatching { webSocket.close(CLOSE_NORMAL, "client_close") }
                return
            }
            if (!webSocket.send(setupPayload)) {
                failConnection("无法发送 setup 配置")
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (closed.get() || failed.get()) return
            if (text.length > MAX_MESSAGE_BYTES ||
                text.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES
            ) {
                listener.onError("服务端文本消息过大，已忽略", fatal = false)
                return
            }
            handleServerMessage(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (closed.get() || failed.get()) return
            if (bytes.size > MAX_MESSAGE_BYTES) {
                listener.onError("服务端二进制消息过大，已忽略", fatal = false)
                return
            }
            // Strict UTF-8: invalid sequences are rejected instead of being silently replaced.
            val text = runCatching { decodeUtf8Strict(bytes.toByteArray()) }.getOrNull()
            if (text == null) {
                listener.onError("服务端二进制消息不是有效的 UTF-8，已忽略", fatal = false)
                return
            }
            handleServerMessage(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(CLOSE_NORMAL, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (closed.get() || failed.get()) return
            val detail = buildString {
                append("连接已关闭（code=$code）")
                if (reason.isNotBlank()) append("：").append(reason)
            }
            failConnection(detail)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (closed.get() || failed.get()) return
            val detail = if (response != null) {
                "连接失败（HTTP ${response.code}）"
            } else {
                t.message?.takeIf { it.isNotBlank() } ?: "网络连接失败"
            }
            failConnection(detail)
        }
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }

    private fun handleServerMessage(raw: String) {
        val event = GeminiLiveProtocol.parseServerMessage(raw)
        if (!handshakeComplete) {
            // L4: handshake phase accepts only a valid setup response or an explicit error.
            when (event) {
                GeminiLiveServerEvent.SetupComplete -> {
                    if (!closed.get() && !failed.get()) {
                        handshakeComplete = true
                        updateState(RealtimeConnectionState.CONNECTED)
                    }
                }
                is GeminiLiveServerEvent.ServerError -> failConnection("服务端错误：${event.message}")
                else -> failConnection("握手完成前收到非法服务端消息")
            }
            return
        }
        when (event) {
            GeminiLiveServerEvent.SetupComplete -> Unit
            is GeminiLiveServerEvent.ServerContent -> {
                event.audioPcm.forEach { listener.onAudio(it) }
                if (!event.text.isNullOrEmpty()) listener.onText(event.text)
                if (event.inputTranscription != null || event.inputTranscriptionFinished) {
                    listener.onTranscript(
                        RealtimeTranscriptRole.USER,
                        event.inputTranscription.orEmpty(),
                        event.inputTranscriptionFinished,
                    )
                }
                if (event.outputTranscription != null || event.outputTranscriptionFinished) {
                    listener.onTranscript(
                        RealtimeTranscriptRole.MODEL,
                        event.outputTranscription.orEmpty(),
                        event.outputTranscriptionFinished,
                    )
                }
                if (event.interrupted) listener.onInterrupted()
                if (event.turnComplete) listener.onTurnComplete()
            }
            is GeminiLiveServerEvent.ToolCall -> listener.onToolCall(event.calls)
            is GeminiLiveServerEvent.ToolCallCancellation -> listener.onToolCallCancelled(event.ids)
            is GeminiLiveServerEvent.GoAway -> {
                val left = event.timeLeft?.let { "（剩余 $it）" } ?: ""
                listener.onError("实时会话即将到期$left，请稍后重新开启。", fatal = false)
            }
            is GeminiLiveServerEvent.ServerError -> failConnection("服务端错误：${event.message}")
            is GeminiLiveServerEvent.Malformed -> listener.onError("无法解析服务端消息：${event.message}", fatal = false)
            GeminiLiveServerEvent.Other -> Unit
        }
    }

    private fun failConnection(message: String) {
        if (closed.get()) return
        if (!failed.compareAndSet(false, true)) return
        runCatching { listener.onError(message, fatal = true) }
        val socket = synchronized(lock) { webSocket }
        runCatching { socket?.cancel() }
        updateState(RealtimeConnectionState.FAILED)
    }

    private fun updateState(newState: RealtimeConnectionState) {
        val changed: Boolean
        synchronized(lock) {
            changed = _state.value != newState
            if (changed) _state.value = newState
        }
        if (changed) runCatching { listener.onStateChanged(newState) }
    }

    companion object {
        private const val CLOSE_NORMAL = 1000
        private const val MAX_QUEUED_BYTES = 768L * 1024L
        private const val MAX_MESSAGE_BYTES = 16 * 1024 * 1024
        private const val MAX_OUTBOUND_FRAME_CHARS = 768 * 1024
    }
}
