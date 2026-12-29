package dev.droidcue.app.task

import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.LiveSessionRecord
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.newId
import dev.droidcue.app.data.provisionalLiveTitle

/**
 * Owns the currently open live instruction session. Child tasks and recordings are linked to
 * [currentSessionId]; the session itself becomes one packed record in history.
 *
 * H14-02: begin/finish are connected to the shared [DataClearBarrier]; clear-all-data revokes the
 * active session in its pre-epoch hook and a stale finish can never write the old session back.
 */
class LiveSessionTracker(
    private val db: AppDatabase,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { newId("live") },
    private val onFinished: (LiveSessionRecord, List<TaskRecord>) -> Unit = { _, _ -> },
    dataBarrier: DataClearBarrier? = null,
) {
    private val lock = Any()
    private var activeId: String? = null
    private var activeEpoch = 0L
    private var revocationCounter = 0L
    @Volatile private var dataBarrier: DataClearBarrier? = dataBarrier
    /** H14-02 test hook: runs after finish snapshots the active handle and before the guarded write. */
    @Volatile internal var beforeFinishSaveHook: (() -> Unit)? = null

    /** H14-02: wired after TaskEngine construction (cycle-free in AppContainer). */
    fun attachDataClearBarrier(barrier: DataClearBarrier) {
        dataBarrier = barrier
    }

    fun currentSessionId(): String? = synchronized(lock) { activeId }

    private data class ActiveHandle(val id: String, val epoch: Long, val revocation: Long)

    private data class FinishResult(
        val finished: LiveSessionRecord,
        val tasks: List<TaskRecord>,
    )

    /** Creates a live session row and marks it active. Returns null if another session is active. */
    fun begin(source: String): String? {
        val barrier = dataBarrier
        return if (barrier != null) {
            barrier.withCurrentDataEpoch { epoch -> beginWithEpoch(source, epoch) }
        } else {
            beginWithEpoch(source, 0L)
        }
    }

    private fun beginWithEpoch(source: String, epoch: Long): String? = synchronized(lock) {
        if (activeId != null) return null
        val now = clock()
        val id = idGenerator()
        db.saveLiveSession(
            LiveSessionRecord(
                id = id,
                source = source,
                status = TaskStatus.RUNNING,
                startedAt = now,
                createdAt = now,
            )
        )
        // M19-04: remember sessions created by THIS process so a delayed/retried startup recovery
        // can never delete or cancel them as stale old-process orphans.
        synchronized(processCreatedLock) {
            processCreatedLiveSessions += id
            while (processCreatedLiveSessions.size > 256) {
                val iterator = processCreatedLiveSessions.iterator()
                if (!iterator.hasNext()) break
                iterator.next()
                iterator.remove()
            }
        }
        activeEpoch = epoch
        activeId = id
        id
    }

    /**
     * H14-02: clear-all-data revokes the active session BEFORE advancing the data epoch.
     * Must not acquire the barrier (called under dataWriteLock); only takes the tracker lock.
     */
    fun invalidateForDataClear() {
        synchronized(lock) {
            activeId = null
            activeEpoch = 0L
            revocationCounter++
        }
    }

    /**
     * Finalizes the active session. Empty sessions (no instruction/task and no recording) are
     * discarded. Returns the saved session, or null when there was nothing to keep or when the
     * session's data generation was revoked by clear-all-data.
     */
    fun finish(cancelReason: String? = null, cancelled: Boolean = false): LiveSessionRecord? {
        val handle = synchronized(lock) {
            val current = activeId ?: return null
            activeId = null
            ActiveHandle(current, activeEpoch, revocationCounter).also { activeEpoch = 0L }
        }
        beforeFinishSaveHook?.invoke()
        val persist = {
            var result: FinishResult? = null
            synchronized(lock) {
                if (revocationCounter != handle.revocation) return@synchronized
                val session = db.getLiveSession(handle.id) ?: return@synchronized
                val tasks = db.listTasksBySession(handle.id)
                val segments = db.listSegmentsBySession(handle.id)
                if (tasks.isEmpty() && segments.isEmpty()) {
                    db.deleteLiveSession(handle.id)
                    return@synchronized
                }
                val finished = session.copy(
                    status = resolveFinalStatus(tasks, cancelled),
                    endedAt = clock(),
                    cancelReason = if (cancelled) cancelReason else null,
                    title = session.title?.takeIf { it.isNotBlank() }
                        ?: provisionalLiveTitle(session.source, tasks),
                )
                db.saveLiveSession(finished)
                result = FinishResult(finished, tasks)
            }
            result
        }
        val barrier = dataBarrier
        val finishResult = if (barrier != null) {
            barrier.withDataEpoch(handle.epoch) { persist() }
        } else {
            persist()
        } ?: return null
        runCatching { onFinished(finishResult.finished, finishResult.tasks) }
        return finishResult.finished
    }

    companion object {
        const val SOURCE_PHONE = "phone"
        const val SOURCE_WEB = "web"
        private val processCreatedLock = Any()
        private val processCreatedLiveSessions = LinkedHashSet<String>()

        /** M19-04: session ids created by the current process (excluded from orphan recovery). */
        fun processCreatedSessionIds(): Set<String> = synchronized(processCreatedLock) {
            processCreatedLiveSessions.toSet()
        }

        fun resolveFinalStatus(tasks: List<TaskRecord>, cancelled: Boolean): TaskStatus {
            if (cancelled) return TaskStatus.CANCELLED
            val statuses = tasks.map { it.status }
            if (statuses.isEmpty()) return TaskStatus.SUCCEEDED
            if (statuses.any { it == TaskStatus.RUNNING || it == TaskStatus.QUEUED }) return TaskStatus.CANCELLED
            val hasSuccess = statuses.any { it == TaskStatus.SUCCEEDED || it == TaskStatus.DONE_UNVERIFIED }
            return when {
                hasSuccess && statuses.any { it == TaskStatus.DONE_UNVERIFIED } -> TaskStatus.DONE_UNVERIFIED
                hasSuccess -> TaskStatus.SUCCEEDED
                statuses.any { it == TaskStatus.FAILED } -> TaskStatus.FAILED
                statuses.any { it == TaskStatus.NEEDS_USER } -> TaskStatus.NEEDS_USER
                statuses.all { it == TaskStatus.CANCELLED } -> TaskStatus.CANCELLED
                else -> TaskStatus.FAILED
            }
        }
    }
}
