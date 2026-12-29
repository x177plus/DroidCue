package dev.droidcue.app.ui

import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.RecordItem
import dev.droidcue.app.data.RecordKind
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowReadResult
import dev.droidcue.app.task.DataClearBarrier
import dev.droidcue.app.workflow.WorkflowScheduler
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * M16-03: one indivisible UI data state carrying the active epoch, workflow list, history list and
 * read failure. Publishing all fields together removes the old "new epoch + old list" window.
 */
data class UiDataState(
    val epoch: Long,
    val workflows: WorkflowsSnapshot,
    val history: HistorySnapshot,
    val readFailure: UiReadFailure? = null,
)

/** Read-only StateFlow projection over the single atomic [UiDataSnapshots.state] source. */
private class MappedStateFlow<T>(
    private val source: StateFlow<UiDataState>,
    private val mapper: (UiDataState) -> T,
) : StateFlow<T> {
    override val value: T get() = mapper(source.value)
    override val replayCache: List<T> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        source.collect(object : FlowCollector<UiDataState> {
            override suspend fun emit(value: UiDataState) {
                collector.emit(mapper(value))
            }
        })
        throw IllegalStateException("StateFlow collection completed")
    }
}

/**
 * H12-01: an indivisible UI snapshot pairing the data generation with the persisted workflow list
 * read under that generation. Publishing epoch and list separately allowed an old refresh to
 * resurrect stale workflows under a new generation after clear-all-data.
 */
data class WorkflowsSnapshot(
    val epoch: Long,
    val workflows: List<WorkflowDefinition>,
) {
    companion object {
        val EMPTY = WorkflowsSnapshot(0L, emptyList())
    }
}

/** H12-01: same atomic publication unit for the history list (epoch + data). */
data class HistorySnapshot(
    val epoch: Long,
    val items: List<RecordItem>,
) {
    companion object {
        val EMPTY = HistorySnapshot(0L, emptyList())
    }
}

/**
 * H12-01: refreshes read the generation BEFORE querying persisted lists and publish both
 * snapshots atomically inside the shared data-clear barrier only while the generation is still
 * current (and only when this refresh is the newest requested one). Stale results are discarded.
 *
 * H14-03: snapshots are only retained for the SAME generation. Clear-all-data synchronously drops
 * old-generation content via the barrier listener, and a refresh whose frozen epoch differs from
 * the published snapshot drops the old content before reading; a failed new-generation read never
 * leaves the cleared generation's clickable workflows/history on screen.
 */
class UiDataSnapshots(
    private val db: AppDatabase,
    private val barrier: DataClearBarrier,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val initialEpoch: Long
    private val _state: MutableStateFlow<UiDataState>

    init {
        // M18-01: an unreadable persistent generation must be exposed explicitly, never shown as
        // a normal empty list with silent epoch 0.
        val loadedEpoch = barrier.loadedDataEpoch()
        initialEpoch = loadedEpoch ?: 0L
        val epochError = if (loadedEpoch == null) {
            barrier.dataEpochUnavailable() ?: "数据代次加载失败"
        } else {
            null
        }
        _state = MutableStateFlow(
            UiDataState(
                epoch = initialEpoch,
                workflows = WorkflowsSnapshot(initialEpoch, emptyList()),
                history = HistorySnapshot(initialEpoch, emptyList()),
                readFailure = epochError?.let {
                    UiReadFailure(
                        historyError = it,
                        workflowsError = it,
                        epoch = initialEpoch,
                        epochError = it,
                    )
                },
            )
        )
    }
    /** M16-03: the only publication unit; epoch/list/failure always change together. */
    val state: StateFlow<UiDataState> = _state.asStateFlow()

    val workflows: StateFlow<WorkflowsSnapshot> = MappedStateFlow(state) { it.workflows }
    val history: StateFlow<HistorySnapshot> = MappedStateFlow(state) { it.history }
    /** H12-01 residual/H14-03: non-null while the newest refresh failed; cache flags per epoch. */
    val readFailure: StateFlow<UiReadFailure?> = MappedStateFlow(state) { it.readFailure }
    /** H14-03 residual: observable active data generation for Compose local-state reset. */
    val dataEpoch: StateFlow<Long> = MappedStateFlow(state) { it.epoch }

    private val requestSequence = AtomicLong(0L)
    /** M19-04: serializes sequence comparison + state publication across success/failure paths. */
    private val publishLock = Any()
    private var lastSettledSequence = 0L
    private var historyLoadedEpoch: Long? = null
    private var workflowsLoadedEpoch: Long? = null

    /** H12-01 test hook: runs after freezing epoch / before reads. */
    @Volatile internal var beforeReadHook: ((Long) -> Unit)? = null
    /** H12-01 test hook: runs after reads and before the atomic epoch-checked publish. */
    @Volatile internal var beforePublishHook: ((Long) -> Unit)? = null

    init {
        barrier.addDataClearListener { onDataCleared() }
    }

    /**
     * H14-03: invoked synchronously after a successful clear advanced the epoch. Drops every
     * old-generation item immediately so stale workflows/history can never be displayed or
     * passed to editor/save/run/delete operations even if the next refresh fails.
     */
    private fun onDataCleared() {
        val sequence = requestSequence.incrementAndGet()
        val published = barrier.withCurrentDataEpoch { epoch ->
            synchronized(publishLock) {
                if (sequence > lastSettledSequence) {
                    lastSettledSequence = sequence
                    workflowsLoadedEpoch = null
                    historyLoadedEpoch = null
                    // M16-03: epoch + empty lists + cleared error published as ONE state.
                    _state.value = UiDataState(
                        epoch = epoch,
                        workflows = WorkflowsSnapshot(epoch, emptyList()),
                        history = HistorySnapshot(epoch, emptyList()),
                        readFailure = null,
                    )
                }
            }
            true
        }
        if (published == null) {
            synchronized(publishLock) {
                if (sequence > lastSettledSequence) {
                    // M18-01: generation unavailable after clear -> explicit error/retry state, no old list.
                    lastSettledSequence = sequence
                    workflowsLoadedEpoch = null
                    historyLoadedEpoch = null
                    val error = barrier.dataEpochUnavailable() ?: "数据代次加载失败"
                    val epoch = _state.value.epoch
                    _state.value = UiDataState(
                        epoch = epoch,
                        workflows = WorkflowsSnapshot(epoch, emptyList()),
                        history = HistorySnapshot(epoch, emptyList()),
                        readFailure = UiReadFailure(
                            historyError = error,
                            workflowsError = error,
                            epoch = epoch,
                            epochError = error,
                        ),
                    )
                }
            }
        }
    }

    /** H12-01 residual: explicit retry entry for a failed list read. */
    fun retry(): Job = refresh()

    fun refresh(): Job {
        val sequence = requestSequence.incrementAndGet()
        return scope.launch(ioDispatcher) {
            val loadedEpoch = barrier.loadedDataEpoch()
            if (loadedEpoch == null) {
                // M18-01/M19-04: publish unavailable error under the SAME publishLock+sequence guard
                // as success publications so a stale failure can never overwrite a newer success.
                synchronized(publishLock) {
                    if (sequence > lastSettledSequence) {
                        lastSettledSequence = sequence
                        workflowsLoadedEpoch = null
                        historyLoadedEpoch = null
                        val error = barrier.dataEpochUnavailable() ?: "数据代次加载失败"
                        val epoch = _state.value.epoch
                        _state.value = UiDataState(
                            epoch = epoch,
                            workflows = WorkflowsSnapshot(epoch, emptyList()),
                            history = HistorySnapshot(epoch, emptyList()),
                            readFailure = UiReadFailure(
                                historyError = error,
                                workflowsError = error,
                                epoch = epoch,
                                epochError = error,
                            ),
                        )
                    }
                }
                return@launch
            }
            val epoch = loadedEpoch
            beforeReadHook?.invoke(epoch)
            // H14-03/M16-03: never retain old-generation content while reading; publish the empty
            // new-generation state atomically (never separately updating epoch/list).
            barrier.withDataEpoch(epoch) {
                synchronized(publishLock) {
                    if (sequence > lastSettledSequence && _state.value.epoch != epoch) {
                        workflowsLoadedEpoch = null
                        historyLoadedEpoch = null
                        _state.value = UiDataState(
                            epoch = epoch,
                            workflows = WorkflowsSnapshot(epoch, emptyList()),
                            history = HistorySnapshot(epoch, emptyList()),
                            readFailure = null,
                        )
                    }
                }
            }
            val historyResult = runCatching { db.listHistory() }
            // H19-09: use the strict read entry so SQLite read errors and corrupt workflow rows
            // surface as an explicit read failure instead of being swallowed into an empty list.
            val workflowsResult = runCatching {
                val list = db.readWorkflowList()
                list.error?.let { throw it }
                if (list.corruptedIds.isNotEmpty()) {
                    throw IllegalStateException("流程存储包含损坏数据")
                }
                list.workflows
            }
            beforePublishHook?.invoke(epoch)
            val historyError = historyResult.exceptionOrNull()
            val workflowsError = workflowsResult.exceptionOrNull()
            if (historyError != null || workflowsError != null) {
                // H12-01 residual/H14-03: retain a valid snapshot only for the SAME generation and
                // explicitly mark whether cached content is stale; a new-generation failure clears
                // old content and publishes an unavailable error instead.
                barrier.withDataEpoch(epoch) {
                    synchronized(publishLock) {
                    if (sequence > lastSettledSequence) {
                        lastSettledSequence = sequence
                        val current = _state.value
                        val historySameEpoch = historyLoadedEpoch == epoch && current.history.epoch == epoch
                        val workflowsSameEpoch = workflowsLoadedEpoch == epoch && current.workflows.epoch == epoch
                        // M17-09: publish both sides atomically, but let the successful side update
                        // and mark only the retained failed side as cached/unavailable.
                        val historySnapshot = if (historyError == null) {
                            historyLoadedEpoch = epoch
                            HistorySnapshot(epoch, historyResult.getOrThrow())
                        } else if (historySameEpoch) {
                            current.history
                        } else {
                            HistorySnapshot(epoch, emptyList())
                        }
                        val workflowsSnapshot = if (workflowsError == null) {
                            workflowsLoadedEpoch = epoch
                            WorkflowsSnapshot(epoch, workflowsResult.getOrThrow())
                        } else if (workflowsSameEpoch) {
                            current.workflows
                        } else {
                            WorkflowsSnapshot(epoch, emptyList())
                        }
                        val historyCached = historyError != null && historySnapshot.items.isNotEmpty()
                        val workflowsCached = workflowsError != null && workflowsSnapshot.workflows.isNotEmpty()
                        _state.value = UiDataState(
                            epoch = epoch,
                            workflows = workflowsSnapshot,
                            history = historySnapshot,
                            readFailure = UiReadFailure(
                                historyError = historyError?.let { it.message ?: it.javaClass.simpleName },
                                workflowsError = workflowsError?.let { it.message ?: it.javaClass.simpleName },
                                epoch = epoch,
                                historyCached = historyCached,
                                workflowsCached = workflowsCached,
                            ),
                        )
                    }
                    }
                }
                return@launch
            }
            val history = historyResult.getOrThrow()
            val workflows = workflowsResult.getOrThrow()
            barrier.withDataEpoch(epoch) {
                synchronized(publishLock) {
                    if (sequence > lastSettledSequence) {
                        lastSettledSequence = sequence
                        historyLoadedEpoch = epoch
                        workflowsLoadedEpoch = epoch
                        // M16-03: active epoch + both lists + cleared error published atomically.
                        _state.value = UiDataState(
                            epoch = epoch,
                            workflows = WorkflowsSnapshot(epoch, workflows),
                            history = HistorySnapshot(epoch, history),
                            readFailure = null,
                        )
                    }
                }
            }
        }
    }
}

/** H12-01 residual/H14-03: explicit unavailability state for failed persisted-list reads. */
data class UiReadFailure(
    val historyError: String? = null,
    val workflowsError: String? = null,
    val epoch: Long = 0L,
    /** True when the previous list for the SAME epoch was kept as stale-but-visible cache. */
    val historyCached: Boolean = false,
    val workflowsCached: Boolean = false,
    /** M18-01: persistent data generation could not be loaded; lists are explicitly unavailable. */
    val epochError: String? = null,
) {
    val unavailable: Boolean get() = historyError != null || workflowsError != null || epochError != null
}

/** H14-03/M14-06: testable UI-list presentation state. */
enum class UiListAvailability { OK, STALE_CACHE, UNAVAILABLE }

fun workflowListAvailability(snapshot: WorkflowsSnapshot, failure: UiReadFailure?): UiListAvailability = when {
    failure == null || failure.epoch != snapshot.epoch || failure.workflowsError == null -> UiListAvailability.OK
    failure.workflowsCached && snapshot.workflows.isNotEmpty() -> UiListAvailability.STALE_CACHE
    else -> UiListAvailability.UNAVAILABLE
}

fun historyListAvailability(snapshot: HistorySnapshot, failure: UiReadFailure?): UiListAvailability = when {
    failure == null || failure.epoch != snapshot.epoch || failure.historyError == null -> UiListAvailability.OK
    failure.historyCached && snapshot.items.isNotEmpty() -> UiListAvailability.STALE_CACHE
    else -> UiListAvailability.UNAVAILABLE
}

/**
 * H14-03/M14-07: database write result and scheduler result are reported separately so UI never
 * claims "未保存" while an enabled workflow row was already committed.
 */
data class WorkflowSaveOutcome(
    val saved: Boolean,
    val scheduled: Boolean? = null,
    val schedulePending: Boolean = false,
    val error: String? = null,
) {
    val fullyApplied: Boolean get() = saved && !schedulePending
}

/**
 * H12-01/H14-03: workflow save/enable/cancel/delete/schedule operations carry the snapshot epoch and
 * validate it under the shared write barrier before any DB write or scheduler mutation. A stale
 * snapshot returns failure without writing or scheduling.
 */
internal object WorkflowUiActions {
    fun saveWorkflow(
        barrier: DataClearBarrier,
        db: AppDatabase,
        scheduler: WorkflowScheduler,
        workflow: WorkflowDefinition,
        epoch: Long,
        schedule: Boolean = true,
    ): WorkflowSaveOutcome {
        if (barrier.currentDataEpoch() != epoch) {
            return WorkflowSaveOutcome(
                saved = false,
                scheduled = null,
                error = "数据已清除或快照已过期，本次操作未保存",
            )
        }
        val enabledSchedule = workflow.enabled && workflow.trigger.type == "schedule"
        // M17-08: an enabled schedule workflow MUST have a real next trigger time; expired once
        // requires choosing a new time instead of reporting saved+scheduled=true.
        if (enabledSchedule && WorkflowScheduler.nextTriggerMillis(workflow.trigger, System.currentTimeMillis()) == null) {
            return WorkflowSaveOutcome(
                saved = false,
                scheduled = false,
                error = "定时触发时间已过期或无效，请重新选择触发时间后再启用",
            )
        }
        // M14-07: never commit an enabled scheduled workflow while scheduler cleanup is still
        // pending/failing (otherwise UI reports not-saved while DB contains enabled=true).
        if (schedule && enabledSchedule && !scheduler.isReadyForEpoch(epoch)) {
            return WorkflowSaveOutcome(
                saved = false,
                scheduled = false,
                error = "定时清理尚未完成，未保存启用状态，请稍后重试",
            )
        }
        // M18-06: SQLite failures (e.g. stale-cache storage unavailable) are surfaced as a
        // structured failure instead of throwing through UI callbacks.
        val savedResult = runCatching {
            barrier.withDataEpoch(epoch) {
                db.saveWorkflow(workflow)
                true
            }
        }
        savedResult.exceptionOrNull()?.let { error ->
            return WorkflowSaveOutcome(
                saved = false,
                scheduled = null,
                error = "流程保存失败：${error.message ?: error.javaClass.simpleName}",
            )
        }
        val saved = savedResult.getOrNull() ?: return WorkflowSaveOutcome(
            saved = false,
            scheduled = null,
            error = "数据已清除或快照已过期，本次操作未保存",
        )
        if (!saved) {
            return WorkflowSaveOutcome(saved = false, scheduled = null, error = "流程保存失败")
        }
        if (!schedule) return WorkflowSaveOutcome(saved = true, scheduled = null)
        val scheduledOk = runCatching {
            if (enabledSchedule) {
                scheduler.schedule(workflow, dataEpoch = epoch)
            } else {
                scheduler.cancel(workflow.id, dataEpoch = epoch)
            }
        }.getOrDefault(false)
        return if (scheduledOk) {
            WorkflowSaveOutcome(saved = true, scheduled = true)
        } else {
            WorkflowSaveOutcome(
                saved = true,
                scheduled = false,
                schedulePending = true,
                error = if (enabledSchedule) {
                    "流程已保存并标记启用，但定时排程尚未生效，请稍后重试"
                } else {
                    "流程已保存，但旧定时计划清理尚未完成，请稍后重试"
                },
            )
        }
    }

    fun deleteWorkflow(
        barrier: DataClearBarrier,
        db: AppDatabase,
        scheduler: WorkflowScheduler,
        workflowId: String,
        epoch: Long,
    ): Boolean {
        if (barrier.currentDataEpoch() != epoch) return false
        // M19-07/L-2: snapshot the workflow + explicit trigger plan first. Delete the DB row
        // BEFORE cancelling the alarm; on DB failure restore the exact original instance/token/
        // scheduledAt and alarm state, while a corrupt snapshot stays isolated (never restored as
        // a fabricated valid instance) for patrol repair.
        val originalWorkflow = (db.readWorkflow(workflowId) as? WorkflowReadResult.Found)?.workflow
        val originalPlan = runCatching { scheduler.scheduledPlanSnapshot(workflowId) }.getOrNull()
        val deleted = runCatching {
            barrier.withDataEpoch(epoch) {
                db.deleteWorkflow(workflowId)
                true
            }
        }.getOrNull() ?: false
        if (!deleted) {
            val restoreWorkflow = originalWorkflow
                ?: (db.readWorkflow(workflowId) as? WorkflowReadResult.Found)?.workflow
            if (originalPlan != null) {
                runCatching {
                    scheduler.rollbackScheduleAfterFailedDelete(restoreWorkflow, originalPlan, epoch)
                }
            }
            return false
        }
        // Post-delete cleanup: on failure cancelForDelete persists a durable cleanup work order.
        runCatching { scheduler.cancelForDelete(workflowId, epoch) }
        return true
    }

    /** H14-03: history deletions carry the displayed snapshot epoch and reject stale generations. */
    fun deleteHistoryRecord(
        barrier: DataClearBarrier,
        db: AppDatabase,
        kind: RecordKind,
        id: String,
        epoch: Long,
    ): Boolean {
        if (id.isBlank() || barrier.currentDataEpoch() != epoch) return false
        // M18-06: a failed/stale-cache delete reports false instead of propagating SQLite errors.
        return runCatching {
            barrier.withDataEpoch(epoch) {
                when (kind) {
                    RecordKind.TASK -> db.deleteTask(id)
                    RecordKind.RUN -> db.deleteRun(id)
                    RecordKind.SEGMENT -> db.deleteSegment(id)
                    RecordKind.LIVE -> db.deleteLiveSession(id)
                }
                true
            }
        }.getOrNull() ?: false
    }
}
