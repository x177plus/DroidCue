package dev.droidcue.app.realtime

import dev.droidcue.app.agent.ExternalToolApproval
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.safety.LiveBlock
import dev.droidcue.app.safety.SecureScreenState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Connection state of a single realtime WebSocket session. */
enum class RealtimeConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    CLOSED,
    FAILED,
}

enum class RealtimeTranscriptRole {
    USER,
    MODEL,
}

data class RealtimeToolCall(
    val id: String,
    val name: String,
    val arguments: JsonObject,
)

data class RealtimeSessionConfig(
    val apiKey: String,
    val model: String,
    val systemInstruction: String,
    val responseModality: String = GeminiLiveProtocol.MODALITY_AUDIO,
    val voiceName: String = GeminiLiveProtocol.DEFAULT_VOICE,
    val endpoint: String = GeminiLiveProtocol.DEFAULT_ENDPOINT,
)

/**
 * Realtime (Live) session abstraction. First implementation is [GeminiLiveSession] over the
 * Gemini Live `BidiGenerateContent` WebSocket. Audio is raw PCM16 (16 kHz mono in, 24 kHz mono out)
 * and frames are JPEG base64 strings; neither is ever persisted.
 */
interface RealtimeSession {
    val state: StateFlow<RealtimeConnectionState>

    fun connect()
    fun sendAudio(pcm16: ByteArray): Boolean
    fun sendFrame(jpegBase64: String): Boolean
    fun sendText(text: String): Boolean
    fun sendToolResponse(functionResponses: List<JsonObject>): Boolean
    fun close()

    interface Listener {
        fun onAudio(pcm16: ByteArray) {}
        fun onTranscript(role: RealtimeTranscriptRole, text: String, finished: Boolean) {}
        fun onText(text: String) {}
        fun onToolCall(calls: List<RealtimeToolCall>) {}
        fun onToolCallCancelled(ids: List<String>) {}
        fun onInterrupted() {}
        fun onTurnComplete() {}
        fun onStateChanged(state: RealtimeConnectionState) {}
        fun onError(message: String, fatal: Boolean) {}
    }
}

enum class LiveSessionStatus(val isActive: Boolean) {
    IDLE(false),
    CONNECTING(true),
    ACTIVE(true),
    RECONNECTING(true),
    ENDED(false),
    FAILED(false),
}

enum class LiveEndReason(val label: String) {
    USER_STOP("已停止"),
    RETURN_TO_APP("已返回应用，会话结束"),
    TIMEOUT("已超过 10 分钟上限，会话自动结束"),
    DISCONNECTED("连接已断开"),
    ERROR("会话异常结束"),
}

enum class RealtimeLineRole {
    USER,
    MODEL,
    TOOL,
    SYSTEM,
}

data class RealtimeLine(
    val id: Long,
    val role: RealtimeLineRole,
    val text: String,
)

data class RealtimeUiState(
    val status: LiveSessionStatus = LiveSessionStatus.IDLE,
    val endReason: LiveEndReason? = null,
    val error: String? = null,
    val notice: String? = null,
    val startedAt: Long? = null,
    val elapsedMs: Long = 0L,
    val lines: List<RealtimeLine> = emptyList(),
    val partialUser: String = "",
    val partialModel: String = "",
    val toolStatus: String? = null,
    val model: String = "",
    val outputAudio: Boolean = true,
    val screenStatus: String = "",
    /** A tool action finished but its receipt could not be delivered: outcome is uncertain. */
    val toolResultUncertain: Boolean = false,
    /** Microphone capture is temporarily paused while the overlay input is active. */
    val inputPaused: Boolean = false,
) {
    val isActive: Boolean get() = status.isActive
}

/** Bounds in screen pixels without pulling an Android type into unit tests. */
data class LiveBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

/** Minimal, immutable element info carried in the latest live screen snapshot. */
data class RealtimeToolElement(
    val id: Int,
    val label: String,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val editable: Boolean = false,
    val source: String = "tree",
    val bounds: LiveBounds? = null,
    val clickable: Boolean = false,
    val viewId: String = "",
    val className: String = "",
    val longClickable: Boolean = false,
    val scrollable: Boolean = false,
    val enabled: Boolean = true,
    val description: String = "",
    val hint: String = "",
    val text: String = "",
) {
    val boundsText: String
        get() = bounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: ""
}

/**
 * Safe screen snapshot used for tool safety assessment and for the latest screen summary sent
 * back in tool responses. Password/OTP pages never populate this (elements are empty and summary
 * only states that reading is paused).
 */
data class LiveScreenSnapshot(
    val snapshotId: String,
    val packageName: String,
    val fingerprint: String,
    val hasSensitiveField: Boolean,
    val secureBlocked: Boolean,
    val summary: String,
    val elements: List<RealtimeToolElement> = emptyList(),
    val width: Int = 0,
    val height: Int = 0,
    val windowPackages: List<String> = emptyList(),
    /** Bounds of up to 120 elements used only for local coordinate/swipe risk matching. */
    val riskElements: List<RealtimeToolElement> = emptyList(),
    /** Sensitive-field scan was incomplete: the screen is treated as unsafe (no upload/exec). */
    val sensitiveScanIncomplete: Boolean = false,
    /** True when screenshot capability was actually probed; tree-only observations leave it false. */
    val secureProbed: Boolean = true,
    /** Window-change version of the observation the model saw (H5). */
    val windowVersion: Long = 0L,
    /** Content/text-change version of the observation the model saw (H5). */
    val contentVersion: Long = 0L,
    /** H6: window identity (id/title/root class) bound into external approvals. */
    val windowIdentity: String = "",
    /** DroidCue own UI contains secret controls; secret reveal/copy/refresh actions are refused. */
    val hasSecretControls: Boolean = false,
) {
    val secureState: SecureScreenState
        get() = when {
            secureBlocked -> SecureScreenState.SECURE_BLOCKED
            !secureProbed -> SecureScreenState.UNPROBED
            else -> SecureScreenState.ALLOWED
        }
}

data class LiveToolContext(
    val settings: AppSettings,
    val snapshot: LiveScreenSnapshot? = null,
    val blockedCode: String? = null,
    val blockedMessage: String? = null,
    /** M8: package actually hit by the active block (written by markBlocked; cleared with it). */
    val blockedPackageName: String = "",
    /** M-08: immutable block attribution; code/message/package always travel together. */
    val block: LiveBlock? = null,
    val sensitiveFieldPage: Boolean = false,
    /** Session id / connection generation the tool call belongs to (H2/H3). */
    val sessionId: String = "",
    val connectionGeneration: Long = 0L,
    /** Approval bound to this exact call, filled by [LiveToolBridge] after phone approval (B1). */
    val approval: ExternalToolApproval? = null,
    /** Dynamic check: toolCallCancellation or connection/session no longer current. */
    val isCancelled: () -> Boolean = { false },
    /**
     * Newest safe observation within the same batch, used ONLY for receipt/summary fields. The
     * batch [snapshot] stays authoritative for snapshotId validation of each call.
     */
    val receiptSnapshot: LiveScreenSnapshot? = null,
    /**
     * H-02/H5-02: absolute monotonic deadline propagated to every capture/readback. Production
     * Live contexts always set this from the remaining live-session budget; null is only for
     * manually constructed test/policy contexts.
     */
    val deadlineElapsedMs: Long? = null,
)

data class LiveExecutionResult(
    val ok: Boolean,
    val status: String,
    val message: String,
    val screenSummary: String? = null,
    val screenSnapshot: LiveScreenSnapshot? = null,
    val screenBlockCode: String? = null,
    val screenBlockMessage: String? = null,
    /** Package that actually caused the block (for manager attribution). */
    val blockedPackageName: String = "",
    /** M-08: immutable block attribution (code+message+package) from the executor. */
    val block: LiveBlock? = null,
    /** True when a side-effecting action was actually dispatched (even if it later failed). */
    val actionDispatched: Boolean = false,
    /** True when a gesture may have taken effect but its outcome is unknown (never auto-retry). */
    val actionOutcomeUnknown: Boolean = false,
)

data class LiveToolOutcome(
    val callId: String,
    val name: String,
    val ok: Boolean,
    val status: String,
    val message: String,
    val screenSummary: String? = null,
    val screenSnapshot: LiveScreenSnapshot? = null,
    val screenBlockCode: String? = null,
    val screenBlockMessage: String? = null,
    /** Package that actually caused a block (for fixed-template audit attribution). */
    val blockedPackageName: String = "",
    /** M-08: immutable block attribution shared across the batch/audit pipeline. */
    val block: LiveBlock? = null,
    /** True when a side-effecting action was actually dispatched (for receipt-uncertain tracking). */
    val actionDispatched: Boolean = false,
    /** True when the executor's screenSnapshot is a real fresh observation (not echoed context). */
    val freshObservation: Boolean = false,
    /** True when the failure must never be retried automatically (e.g. unknown gesture outcome). */
    val nonRetryable: Boolean = false,
    /** True once the action was observed as dispatched at the real system boundary. */
    val dispatchedObserved: Boolean = false,
) {
    val retryable: Boolean
        get() = !nonRetryable && !actionDispatched && !dispatchedObserved &&
            (status == STATUS_SNAPSHOT_STALE || status == STATUS_ACTION_FAILED)

    fun toFunctionResponse(): JsonObject = buildJsonObject {
        put("id", callId)
        put("name", name)
        put("response", buildJsonObject {
            put("status", status)
            put("retryable", retryable)
            put("message", message)
            screenSummary?.takeIf { it.isNotBlank() }?.let { put("screen_summary", it) }
        })
    }

    companion object {
        const val STATUS_OK = "ok"
        const val STATUS_ERROR = "error"
        const val STATUS_DENIED = "denied"
        const val STATUS_TIMEOUT = "timeout"
        const val STATUS_BLOCKED_PROTECTED = "protected_app"
        const val STATUS_BLOCKED_SENSITIVE = "sensitive_app"
        const val STATUS_NEEDS_USER = "needs_user"
        const val STATUS_SNAPSHOT_STALE = "snapshot_stale"
        const val STATUS_ACTION_FAILED = "action_failed"
        const val STATUS_CANCELLED = "cancelled"
        const val STATUS_CONFIRMATION_REQUIRED = "confirmation_required"
        const val STATUS_SECURE_BLOCKED = "secure_blocked"
        const val STATUS_DEVICE_LOCKED = "device_locked"
        /** Multi-receiver link handed to the system chooser: pause automation until user acts. */
        const val STATUS_TAKE_OVER = "take_over"
        /** The action ran but the tool receipt could not be sent; never auto-replay. */
        const val STATUS_RECEIPT_UNCERTAIN = "receipt_uncertain"
    }
}
