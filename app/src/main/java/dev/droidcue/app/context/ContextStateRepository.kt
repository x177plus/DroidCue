package dev.droidcue.app.context

import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData

interface ContextStatePersistence {
    fun load(): String?
    fun save(payload: String, updatedAt: Long)
    fun clear()
}

class DbContextStatePersistence(private val db: AppDatabase) : ContextStatePersistence {
    override fun load(): String? = db.loadContextState()?.first
    override fun save(payload: String, updatedAt: Long) = db.saveContextState(payload, updatedAt)
    override fun clear() = db.clearContextState()
}

/**
 * In-memory + single-row DB store for the fused context snapshot.
 * Old data generations and explicit clears invalidate every stored/loaded snapshot.
 */
class ContextStateRepository(
    private val persistence: ContextStatePersistence? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val epochProvider: () -> Long = { 0L },
    private val ttlMs: Long = ContextLimits.TTL_MS,
) {
    private val lock = Any()
    private var memory: ContextState? = null
    private var loaded: Boolean = false

    fun current(now: Long = clock()): ContextState? = synchronized(lock) {
        val epoch = epochProvider()
        val state = loadLocked() ?: return@synchronized null
        if (state.version != ContextLimits.VERSION || state.dataEpoch != epoch) return@synchronized null
        if (!state.isFresh(now, ttlMs)) return@synchronized null
        state
    }

    fun beginTask(
        taskId: String,
        instruction: String,
        source: String,
        sessionId: String?,
        epoch: Long,
        continuation: Boolean,
        intent: ContextIntent?,
        screen: ContextScreenSnapshot?,
        now: Long = clock(),
    ): ContextState? = synchronized(lock) {
        if (epoch != epochProvider()) return@synchronized null
        val previous = loadLocked()?.takeIf {
            it.version == ContextLimits.VERSION && it.dataEpoch == epoch && it.isFresh(now, ttlMs)
        }
        val state = if (continuation && previous != null && previous.isContinuable()) {
            ContextFusion.beginContinuation(
                previous = previous,
                taskId = taskId,
                instruction = instruction,
                source = source,
                sessionId = sessionId,
                epoch = epoch,
                intent = intent,
                now = now,
                screen = screen,
            )
        } else {
            ContextFusion.beginIndependent(
                previous = previous,
                taskId = taskId,
                instruction = instruction,
                source = source,
                sessionId = sessionId,
                epoch = epoch,
                now = now,
                screen = screen,
            )
        }
        persistLocked(state)
        state
    }

    fun fuseStep(
        taskId: String,
        instruction: String,
        source: String,
        sessionId: String?,
        epoch: Long,
        step: TaskStepData,
        screen: ContextScreenSnapshot?,
        now: Long = clock(),
    ): ContextState? = synchronized(lock) {
        if (epoch != epochProvider()) return@synchronized null
        val previous = loadLocked()?.takeIf {
            it.version == ContextLimits.VERSION && it.dataEpoch == epoch
        }
        // A newer task already owns the fused context: a late step of the old task must not
        // overwrite it (the next task's goal/anchors take precedence).
        if (previous != null && previous.taskId.isNotEmpty() && previous.taskId != taskId) {
            return@synchronized previous
        }
        val base = if (previous != null && previous.taskId == taskId) {
            previous
        } else {
            ContextFusion.beginIndependent(
                previous = previous?.takeIf { it.isFresh(now, ttlMs) },
                taskId = taskId,
                instruction = instruction,
                source = source,
                sessionId = sessionId,
                epoch = epoch,
                now = now,
                screen = screen,
            )
        }
        val next = ContextFusion.fuseStep(base, taskId, step, screen, now)
        persistLocked(next)
        next
    }

    fun fuseTerminal(
        taskId: String,
        instruction: String,
        source: String,
        sessionId: String?,
        epoch: Long,
        status: TaskStatus,
        errorCode: String?,
        error: String?,
        pending: String?,
        screen: ContextScreenSnapshot?,
        now: Long = clock(),
    ): ContextState? = synchronized(lock) {
        if (epoch != epochProvider()) return@synchronized null
        val previous = loadLocked()?.takeIf {
            it.version == ContextLimits.VERSION && it.dataEpoch == epoch
        }
        // A newer task already started/published context: a late terminal of the old task must not overwrite it.
        if (previous != null && previous.taskId.isNotEmpty() && previous.taskId != taskId) {
            return@synchronized previous
        }
        val base = if (previous != null && previous.taskId == taskId) {
            previous
        } else {
            ContextFusion.beginIndependent(
                previous = previous?.takeIf { it.isFresh(now, ttlMs) },
                taskId = taskId,
                instruction = instruction,
                source = source,
                sessionId = sessionId,
                epoch = epoch,
                now = now,
                screen = screen,
            )
        }
        val next = ContextFusion.fuseTerminal(
            state = base,
            taskId = taskId,
            status = status,
            errorCode = errorCode,
            error = error,
            pending = pending,
            screen = screen,
            now = now,
        )
        persistLocked(next)
        next
    }

    /** Clear-all-data pre-epoch hook: old-generation snapshots can never be read back. */
    fun invalidateForDataClear() {
        synchronized(lock) {
            memory = null
            loaded = true
        }
    }

    fun clear() {
        synchronized(lock) {
            memory = null
            loaded = true
            runCatching { persistence?.clear() }
        }
    }

    private fun loadLocked(): ContextState? {
        if (!loaded) {
            val store = persistence
            if (store == null) {
                loaded = true
                return memory
            }
            // A throwing load stays retryable: never cache "empty" for a transient storage
            // failure, so a later call can read the persisted context once storage recovers.
            val raw = try {
                store.load()
            } catch (_: Throwable) {
                return memory
            }
            memory = raw?.let { ContextStateCodec.decode(it) }
            loaded = true
        }
        return memory
    }

    private fun persistLocked(state: ContextState) {
        val bounded = ContextStateCodec.bounded(state)
        memory = bounded
        loaded = true
        runCatching { persistence?.save(ContextStateCodec.encode(bounded), bounded.updatedAt) }
    }
}
