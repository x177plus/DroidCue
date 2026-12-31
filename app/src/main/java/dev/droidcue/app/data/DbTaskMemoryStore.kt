package dev.droidcue.app.data

import dev.droidcue.app.agent.TaskMemoryCard
import dev.droidcue.app.agent.TaskMemoryPolicy
import dev.droidcue.app.agent.TaskMemoryStore
import dev.droidcue.app.task.DataClearBarrier
import dev.droidcue.app.task.EpochWriteOutcome

/**
 * P2: database-backed task memory store (one card per normalized instruction key).
 *
 * Writes are gated by TaskEngine's clear-all-data barrier (dataClearEpoch + dataWriteLock) when
 * attached, so a task admitted before clear-all-data can never re-insert or touch a stale memory
 * card after the clear committed. Matching reads only lightweight row metadata and loads the full
 * payload for the already-matched card.
 */
class DbTaskMemoryStore(
    private val db: AppDatabase,
    @Volatile private var barrier: DataClearBarrier? = null,
) : TaskMemoryStore {
    /** Late wiring: TaskEngine is created after AgentEngine in AppContainer. */
    fun attachBarrier(barrier: DataClearBarrier) {
        this.barrier = barrier
    }

    override suspend fun findMatch(instruction: String, now: Long, packageName: String?): TaskMemoryCard? {
        var candidates = db.listTaskMemorySummaries(now).map { summary ->
            TaskMemoryCard(
                id = summary.id,
                taskKey = "",
                instruction = summary.instruction,
                packageName = summary.packageName,
                expiresAt = summary.expiresAt,
                updatedAt = summary.updatedAt,
                lastUsedAt = summary.lastUsedAt,
                useCount = summary.useCount,
            )
        }
        while (candidates.isNotEmpty()) {
            val best = TaskMemoryPolicy.bestMatch(instruction, candidates, now, packageName) ?: return null
            candidates = candidates.filterNot { it.id == best.id }
            val full = db.getTaskMemory(best.id) ?: continue
            if (full.steps.isNotEmpty() && TaskMemoryPolicy.matches(instruction, full, now, packageName)) {
                return full
            }
        }
        return null
    }

    override suspend fun save(card: TaskMemoryCard, dataEpoch: Long?) {
        writeGuarded(dataEpoch) { db.saveTaskMemory(card) }
    }

    override suspend fun markUsed(id: String, now: Long, dataEpoch: Long?) {
        writeGuarded(dataEpoch) { db.touchTaskMemory(id, now) }
    }

    /**
     * Runs [block] under the clear-all-data write barrier while the captured generation is still
     * current. STALE / UNAVAILABLE / interrupted waits drop the write (old generation discarded);
     * a provisional RETRY waits for the clear transaction to settle and re-evaluates.
     */
    private fun writeGuarded(epoch: Long?, block: () -> Unit) {
        val currentBarrier = barrier
        if (currentBarrier == null) {
            block()
            return
        }
        val captured = epoch ?: currentBarrier.currentDataEpoch()
        var retries = 0
        while (true) {
            when (currentBarrier.writeWorkflowEpoch(captured, block)) {
                EpochWriteOutcome.WRITTEN,
                EpochWriteOutcome.STALE,
                EpochWriteOutcome.UNAVAILABLE -> return
                EpochWriteOutcome.RETRY -> {
                    if (retries >= 2 || !currentBarrier.awaitDataClearSettled()) return
                    retries++
                }
            }
        }
    }
}
