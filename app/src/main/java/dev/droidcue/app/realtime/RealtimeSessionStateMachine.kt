package dev.droidcue.app.realtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LiveSessionMachineState(
    val status: LiveSessionStatus = LiveSessionStatus.IDLE,
    val endReason: LiveEndReason? = null,
    val error: String? = null,
    val startedAt: Long? = null,
    val endedAt: Long? = null,
    val reconnectAttempt: Int = 0,
) {
    val isActive: Boolean get() = status.isActive
}

sealed interface ReconnectTransition {
    data object None : ReconnectTransition
    data class Reconnect(val attempt: Int, val delayMs: Long) : ReconnectTransition
    data class Ended(val reason: LiveEndReason, val message: String?, val failed: Boolean) : ReconnectTransition
}

/**
 * Pure state machine for a live session lifecycle: idle -> connecting -> active -> ended/failed,
 * with bounded automatic reconnects and an overall timeout (10 minutes by default). All methods
 * are synchronous and testable with an injected clock.
 */
class RealtimeSessionStateMachine(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val maxReconnects: Int = DEFAULT_MAX_RECONNECTS,
    private val reconnectDelayMs: (Int) -> Long = { attempt -> 1_000L * attempt.coerceAtLeast(1) },
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onEnded: (LiveEndReason, String?) -> Unit = { _, _ -> },
) {
    private val _state = MutableStateFlow(LiveSessionMachineState())
    val state: StateFlow<LiveSessionMachineState> = _state.asStateFlow()

    val isActive: Boolean get() = _state.value.isActive

    @Synchronized
    fun start(): Boolean {
        if (_state.value.isActive) return false
        val current = now()
        _state.value = LiveSessionMachineState(
            status = LiveSessionStatus.CONNECTING,
            startedAt = current,
            reconnectAttempt = 0,
        )
        return true
    }

    @Synchronized
    fun onConnected(): Boolean {
        val cur = _state.value
        if (cur.status != LiveSessionStatus.CONNECTING && cur.status != LiveSessionStatus.RECONNECTING) return false
        _state.value = cur.copy(
            status = LiveSessionStatus.ACTIVE,
            error = null,
            reconnectAttempt = 0,
            startedAt = cur.startedAt ?: now(),
        )
        return true
    }

    /** Called when the WebSocket fails, closes unexpectedly or a reconnect attempt fails. */
    @Synchronized
    fun onDisconnected(message: String?): ReconnectTransition {
        val cur = _state.value
        if (!cur.isActive) return ReconnectTransition.None
        val nextAttempt = cur.reconnectAttempt + 1
        if (nextAttempt <= maxReconnects) {
            _state.value = cur.copy(
                status = LiveSessionStatus.RECONNECTING,
                reconnectAttempt = nextAttempt,
                error = message,
            )
            return ReconnectTransition.Reconnect(nextAttempt, reconnectDelayMs(nextAttempt))
        }
        finish(
            status = LiveSessionStatus.FAILED,
            reason = LiveEndReason.DISCONNECTED,
            message = message ?: LiveEndReason.DISCONNECTED.label,
        )
        return ReconnectTransition.Ended(
            reason = LiveEndReason.DISCONNECTED,
            message = message,
            failed = true,
        )
    }

    @Synchronized
    fun stop(reason: LiveEndReason = LiveEndReason.USER_STOP, message: String? = null): Boolean {
        if (!_state.value.isActive) return false
        if (reason == LiveEndReason.DISCONNECTED || reason == LiveEndReason.ERROR) {
            return fail(reason, message)
        }
        finish(status = LiveSessionStatus.ENDED, reason = reason, message = message)
        return true
    }

    @Synchronized
    fun fail(reason: LiveEndReason = LiveEndReason.ERROR, message: String? = null): Boolean {
        if (!_state.value.isActive) return false
        finish(status = LiveSessionStatus.FAILED, reason = reason, message = message)
        return true
    }

    /** Ends the session once the overall timeout elapses (10 minutes by default). */
    @Synchronized
    fun checkTimeout(nowMs: Long = now()): Boolean {
        val cur = _state.value
        if (!cur.isActive) return false
        val started = cur.startedAt ?: return false
        if (nowMs - started < timeoutMs) return false
        finish(status = LiveSessionStatus.ENDED, reason = LiveEndReason.TIMEOUT, message = null)
        return true
    }

    @Synchronized
    fun elapsedMs(nowMs: Long = now()): Long {
        val cur = _state.value
        val started = cur.startedAt ?: return 0L
        val end = cur.endedAt ?: nowMs
        return (end - started).coerceAtLeast(0L)
    }

    private fun finish(status: LiveSessionStatus, reason: LiveEndReason, message: String?) {
        val cur = _state.value
        val endedAt = now()
        _state.value = cur.copy(
            status = status,
            endReason = reason,
            error = message,
            endedAt = endedAt,
        )
        runCatching { onEnded(reason, message) }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10 * 60 * 1000L
        const val DEFAULT_MAX_RECONNECTS: Int = 2
    }
}
