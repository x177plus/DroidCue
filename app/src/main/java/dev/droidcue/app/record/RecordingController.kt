package dev.droidcue.app.record

import dev.droidcue.app.data.RecordedAction
import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.data.newId
import dev.droidcue.app.task.DataClearBarrier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RecordingState(
    val active: Boolean = false,
    val startedAt: Long = 0L,
    val stepCount: Int = 0,
    val source: String = "",
    /** H14-02: cleared/failure notice when an old-generation recording was discarded. */
    val message: String? = null,
)

/** One successfully executed agent action, emitted by TaskEngine/AgentEngine. */
data class RecordedStepEvent(
    val taskId: String,
    val source: TaskSource,
    val instruction: String,
    val tool: String,
    val argsJson: String? = null,
    val summary: String,
    val targetSummary: String,
    val packageName: String? = null,
    val workflowStep: WorkflowStep? = null,
    val at: Long = System.currentTimeMillis(),
)

fun interface SegmentSink {
    fun saveSegment(segment: RecordedSegment)
}

fun segmentTitle(actions: List<RecordedAction>): String {
    val firstInstruction = actions.firstOrNull { it.instruction.isNotBlank() }
        ?.instruction
        ?.trim()
        ?.replace(Regex("\\s+"), " ")
        .orEmpty()
    return firstInstruction.take(24).ifBlank { "实时指令片段" }
}

/**
 * App-level recording of successful agent/voice steps across tasks into a segment stored in DB.
 * Thread-safe; start/stop can be called from UI or web threads while steps arrive from agent threads.
 *
 * H14-02: connected to the shared [DataClearBarrier] plus a recording session token. Starting
 * freezes the data epoch and allocates a session; stopping/saving/discarding/cancelling validates
 * the exact session and epoch under the barrier before calling the sink or publishing a segment,
 * and clear-all-data revokes the active recording in its pre-epoch hook.
 */
class RecordingController(
    private val sink: SegmentSink,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { newId("seg") },
    private val liveSessionIdProvider: () -> String? = { null },
    dataBarrier: DataClearBarrier? = null,
) {
    @Volatile
    private var dataBarrier: DataClearBarrier? = dataBarrier

    /** H14-02: wired after TaskEngine construction (cycle-free in AppContainer). */
    fun attachDataClearBarrier(barrier: DataClearBarrier) {
        dataBarrier = barrier
    }

    private val lock = Any()
    private val actions = mutableListOf<RecordedAction>()
    private var startedAt = 0L
    private var source = ""
    private var sessionId: String? = null
    private var recordingEpoch = 0L
    private var sessionCounter = 0L
    private var activeSession = 0L
    private var stopInProgressSession = 0L
    /** H14-02 test hook: runs after stop snapshots state and before the barrier/DB save. */
    @Volatile internal var beforeSaveSegmentHook: (() -> Unit)? = null

    private data class PendingSegment(
        val session: Long,
        val epoch: Long,
        val segment: RecordedSegment,
    )

    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    fun start(source: String = "phone", sessionId: String? = null): Boolean {
        val barrier = dataBarrier
        return if (barrier != null) {
            barrier.withCurrentDataEpoch { epoch -> startLocked(source, sessionId, epoch) } ?: false
        } else {
            startLocked(source, sessionId, 0L)
        }
    }

    private fun startLocked(source: String, sessionId: String?, epoch: Long): Boolean =
        synchronized(lock) {
            if (_state.value.active) return false
            actions.clear()
            val now = clock()
            startedAt = now
            this.source = source.ifBlank { "phone" }
            this.sessionId = sessionId ?: liveSessionIdProvider()
            recordingEpoch = epoch
            sessionCounter++
            activeSession = sessionCounter
            stopInProgressSession = 0L
            _state.value = RecordingState(
                active = true,
                startedAt = now,
                stepCount = 0,
                source = this.source,
            )
            return true
        }

    /** Called for every successful recordable agent step. Ignored when inactive or not convertible. */
    fun onStepEvent(event: RecordedStepEvent) {
        val step = event.workflowStep ?: return
        synchronized(lock) {
            if (!_state.value.active || stopInProgressSession != 0L) return
            val action = RecordedAction(
                seq = actions.size + 1,
                at = event.at,
                instruction = event.instruction.trim(),
                summary = event.summary,
                targetSummary = event.targetSummary,
                packageName = event.packageName ?: step.packageName,
                tool = event.tool,
                argsJson = event.argsJson,
                workflowStep = step,
            )
            actions += action
            _state.value = _state.value.copy(stepCount = actions.size)
        }
    }

    /**
     * Stops recording and saves a segment. Returns null when inactive, when no convertible steps
     * were recorded, or when the recording generation/session was revoked by clear-all-data.
     */
    fun stop(): RecordedSegment? {
        var pending: PendingSegment? = null
        synchronized(lock) {
            if (!_state.value.active) return null
            if (stopInProgressSession != 0L && stopInProgressSession == activeSession) return null
            val captured = actions.toList()
            val started = startedAt
            val src = source
            val sid = sessionId
            val session = activeSession
            val epoch = recordingEpoch
            if (captured.isEmpty()) {
                actions.clear()
                startedAt = 0L
                source = ""
                sessionId = null
                recordingEpoch = 0L
                activeSession = 0L
                stopInProgressSession = 0L
                _state.value = RecordingState()
                return null
            }
            val now = clock()
            val instruction = captured.firstOrNull { it.instruction.isNotBlank() }?.instruction?.trim().orEmpty()
            val segment = RecordedSegment(
                id = idGenerator(),
                title = segmentTitle(captured),
                source = src,
                instruction = instruction,
                startedAt = started,
                endedAt = now,
                createdAt = now,
                actions = captured,
                sessionId = sid,
            )
            stopInProgressSession = session
            pending = PendingSegment(session, epoch, segment)
        }
        val segmentPlan = pending ?: return null
        beforeSaveSegmentHook?.invoke()
        var thrown: Throwable? = null
        var saved = false
        val persist = {
            synchronized(lock) {
                if (activeSession == segmentPlan.session &&
                    stopInProgressSession == segmentPlan.session &&
                    recordingEpoch == segmentPlan.epoch
                ) {
                    sink.saveSegment(segmentPlan.segment)
                    actions.clear()
                    startedAt = 0L
                    source = ""
                    sessionId = null
                    recordingEpoch = 0L
                    activeSession = 0L
                    stopInProgressSession = 0L
                    _state.value = RecordingState()
                    saved = true
                    true
                } else {
                    false
                }
            }
        }
        val barrier = dataBarrier
        try {
            val applied = if (barrier != null) {
                barrier.withDataEpoch(segmentPlan.epoch) { persist() }
            } else {
                persist()
            }
            saved = applied == true && saved
        } catch (t: Throwable) {
            thrown = t
        }
        if (!saved) {
            synchronized(lock) {
                if (activeSession == segmentPlan.session || activeSession == 0L) {
                    actions.clear()
                    startedAt = 0L
                    source = ""
                    sessionId = null
                    recordingEpoch = 0L
                    activeSession = 0L
                    stopInProgressSession = 0L
                    _state.value = RecordingState(
                        message = if (thrown != null) {
                            "保存录制片段失败：${thrown.message ?: thrown.javaClass.simpleName}"
                        } else {
                            "数据已清除，录制片段已丢弃"
                        },
                    )
                }
            }
        }
        if (thrown != null) throw thrown!!
        return if (saved) segmentPlan.segment else null
    }

    fun cancel() {
        synchronized(lock) {
            actions.clear()
            startedAt = 0L
            source = ""
            sessionId = null
            recordingEpoch = 0L
            activeSession = 0L
            stopInProgressSession = 0L
            _state.value = RecordingState()
        }
    }

    /** H14-02: clear-all-data revokes the recording BEFORE advancing the data epoch. */
    fun invalidateForDataClear() {
        synchronized(lock) {
            val wasActive = _state.value.active || stopInProgressSession != 0L
            actions.clear()
            startedAt = 0L
            source = ""
            sessionId = null
            recordingEpoch = 0L
            activeSession = 0L
            stopInProgressSession = 0L
            _state.value = if (wasActive) {
                RecordingState(message = "数据已清除，录制已取消")
            } else {
                RecordingState()
            }
        }
    }
}
