package dev.droidcue.app.task

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * Cooperative pause gate for the single active task.
 *
 * Pause is honored only at safe boundaries (before model calls, before dispatching an action tool,
 * between wait slices); a gesture/input already handed to the accessibility service is never cut
 * off mid-dispatch. While paused the task keeps its active state and execution lock; only
 * [resume] wakes the waiting coroutine, while cancellation/data-clear calls [wake] so the owner
 * observes its own cancel flag right after the gate returns.
 *
 * [clock] must be the same monotonic millisecond clock domain used by the task budget so paused
 * durations can shift the budget deadline without changing the raw elapsed clock used elsewhere.
 */
class TaskPauseGate(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private var paused = false
    private var pausedAtMs = 0L
    private var accumulatedPausedMs = 0L
    private var gate: CompletableDeferred<Unit>? = null

    val isPaused: Boolean
        get() = synchronized(lock) { paused }

    /** Total paused time in [clock] milliseconds as of [now]. */
    fun pausedMs(now: Long = clock()): Long = synchronized(lock) {
        accumulatedPausedMs + if (paused) (now - pausedAtMs).coerceAtLeast(0L) else 0L
    }

    /** Pauses the gate. Returns true when this call transitioned it to paused. */
    fun pause(): Boolean = synchronized(lock) {
        if (paused) return@synchronized false
        paused = true
        pausedAtMs = clock()
        gate = CompletableDeferred()
        true
    }

    /** Resumes a paused gate and wakes waiters. Returns true when this call transitioned it. */
    fun resume(): Boolean {
        val waiter = synchronized(lock) {
            if (!paused) return false
            accumulatedPausedMs += (clock() - pausedAtMs).coerceAtLeast(0L)
            paused = false
            pausedAtMs = 0L
            gate.also { gate = null }
        }
        waiter?.complete(Unit)
        return true
    }

    /** Wakes a suspended waiter without resuming (cancellation / data clear / terminal cleanup). */
    fun wake() {
        val waiter = synchronized(lock) {
            val current = gate
            gate = null
            paused = false
            pausedAtMs = 0L
            current
        }
        waiter?.complete(Unit)
    }

    /** Resets all accumulated pause state for a new task instance. */
    fun reset() {
        val waiter = synchronized(lock) {
            val current = gate
            gate = null
            paused = false
            pausedAtMs = 0L
            accumulatedPausedMs = 0L
            current
        }
        waiter?.complete(Unit)
    }

    /** Suspends while paused. Returns immediately when not paused or after wake/resume. */
    suspend fun awaitResumed() {
        while (true) {
            val waiter = synchronized(lock) { if (paused) gate else null } ?: return
            waiter.await()
        }
    }

    /** Current pause waiter, or null when not paused. Completes on resume/wake/reset. */
    fun pauseWaiter(): Deferred<Unit>? = synchronized(lock) { if (paused) gate else null }
}
