package dev.droidcue.app.web

import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.task.LiveRouteResult

data class LiveLineInfo(
    val kind: String,
    val text: String,
    /** Task started/continued by this Web Live instruction line; null for phone/stop/confirm lines. */
    val taskId: String? = null,
    /** Current McpTaskStatus wire status; null when no task is associated or unavailable. */
    val status: String? = null,
    val terminal: Boolean? = null,
    val errorCode: String? = null,
    val summary: String? = null,
    /** True while a confirmation request is pending for this line's task. */
    val waitingConfirmation: Boolean = false,
)

/** Pure helpers for Web Live instruction lines; keeps stop/confirm lines unbound from tasks. */
object WebLiveLinePolicy {
    fun instructionLine(text: String, taskId: String): VoiceLine =
        VoiceLine(text, "instruction", taskId = taskId)

    fun routeLine(text: String, result: LiveRouteResult): VoiceLine? = when (result) {
        is LiveRouteResult.Appended -> VoiceLine(text, "append", taskId = result.taskId)
        is LiveRouteResult.Replaced -> VoiceLine(text, "instruction", taskId = result.newTaskId)
        is LiveRouteResult.Started -> VoiceLine(text, "instruction", taskId = result.taskId)
        else -> null
    }

    fun stopLine(text: String): VoiceLine = VoiceLine(text, "stop")

    fun pauseLine(text: String): VoiceLine = VoiceLine(text, "pause")

    fun resumeLine(text: String): VoiceLine = VoiceLine(text, "resume")

    fun confirmLine(text: String): VoiceLine = VoiceLine(text, "confirm")
}

/** Pure mapping used by the backend and unit tests to attach live task status to one line. */
object LiveLineStatusMapper {
    fun map(
        kind: String,
        text: String,
        taskId: String?,
        status: dev.droidcue.app.task.McpTaskStatus?,
        waitingConfirmation: Boolean,
    ): LiveLineInfo {
        if (taskId.isNullOrBlank()) return LiveLineInfo(kind, text)
        if (status == null) {
            return LiveLineInfo(
                kind = kind,
                text = text,
                taskId = taskId,
                status = "unknown",
                terminal = true,
                errorCode = null,
                summary = null,
                waitingConfirmation = false,
            )
        }
        val terminal = status.terminal
        val waiting = waitingConfirmation && !terminal
        return LiveLineInfo(
            kind = kind,
            text = text,
            taskId = taskId,
            status = status.status,
            terminal = terminal,
            errorCode = status.errorCode,
            summary = status.summary ?: status.error ?: status.pendingUserMessage,
            waitingConfirmation = waiting,
        )
    }
}

data class LiveState(
    val active: Boolean = true,
    val partial: String = "",
    val lines: List<LiveLineInfo> = emptyList(),
    val client: String = "web",
)

/** H19-06: web-live state snapshot paired with the exact binding frozen at request entry. */
data class LiveRequestContext(
    val state: LiveState? = null,
    val binding: Any? = null,
)

data class LiveStartResult(
    val ok: Boolean,
    val code: String = "",
    val message: String = "",
)

data class LiveStopResult(
    val ok: Boolean,
    val code: String = "",
    val message: String = "",
    val segment: RecordedSegment? = null,
    val cancelledTask: Boolean = false,
    /** M16-06: real cancellation receipt fields (persistence failure is never reported as success). */
    val cancelReason: String? = null,
    val errorCode: String? = null,
    val retryable: Boolean = false,
    val cancelState: String? = null,
)

data class LiveSubmitResult(
    val action: String, // submitted | appended | stopped | confirmed | rejected
    val message: String = "",
    val taskId: String? = null,
    /** M16-06: structured cancellation details preserved through Web/HTTP receipts. */
    val cancelReason: String? = null,
    val errorCode: String? = null,
    val retryable: Boolean = false,
    val cancelState: String? = null,
)

data class RecordingOpResult(
    val ok: Boolean,
    val code: String = "",
    val message: String = "",
    val segment: RecordedSegment? = null,
    val steps: Int = 0,
)

/** Events emitted by a phone-side web live audio session (pure data, safe for JVM fakes). */
sealed interface WebLiveAudioEvent {
    data class Partial(val text: String) : WebLiveAudioEvent
    data class Final(val text: String) : WebLiveAudioEvent
    data class Result(
        val action: String,
        val message: String,
        val taskId: String? = null,
        val text: String,
        /** M17-06: structured cancellation/failure fields equivalent to /api/live/text. */
        val cancelReason: String? = null,
        val errorCode: String? = null,
        val retryable: Boolean = false,
        val cancelState: String? = null,
    ) : WebLiveAudioEvent
    data class Error(val code: String, val message: String) : WebLiveAudioEvent
}

/** Handle for one active web live audio WebSocket session. */
interface WebLiveAudioHandle {
    fun feedPcm16(bytes: ByteArray)
    fun close()
}

sealed interface WebLiveAudioOpenResult {
    data class Ok(val handle: WebLiveAudioHandle) : WebLiveAudioOpenResult
    data class Error(val code: String, val message: String) : WebLiveAudioOpenResult
}
