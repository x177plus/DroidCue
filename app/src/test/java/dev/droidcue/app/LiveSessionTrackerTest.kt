package dev.droidcue.app

import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.task.LiveSessionTracker
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveSessionTrackerTest {
    private fun task(id: String, status: TaskStatus) = TaskRecord(
        id = id,
        source = "voice",
        instruction = "指令",
        status = status,
        startedAt = 1_000,
        finishedAt = 1_500,
    )

    @Test
    fun cancelledSessionAlwaysEndsCancelled() {
        val tasks = listOf(task("t1", TaskStatus.SUCCEEDED), task("t2", TaskStatus.RUNNING))
        assertEquals(TaskStatus.CANCELLED, LiveSessionTracker.resolveFinalStatus(tasks, cancelled = true))
    }

    @Test
    fun finalStatusAggregatesChildTasks() {
        assertEquals(TaskStatus.SUCCEEDED, LiveSessionTracker.resolveFinalStatus(emptyList(), cancelled = false))
        assertEquals(
            TaskStatus.DONE_UNVERIFIED,
            LiveSessionTracker.resolveFinalStatus(
                listOf(task("t1", TaskStatus.SUCCEEDED), task("t2", TaskStatus.DONE_UNVERIFIED)),
                cancelled = false,
            ),
        )
        assertEquals(
            TaskStatus.SUCCEEDED,
            LiveSessionTracker.resolveFinalStatus(listOf(task("t1", TaskStatus.SUCCEEDED)), cancelled = false),
        )
        assertEquals(
            TaskStatus.FAILED,
            LiveSessionTracker.resolveFinalStatus(listOf(task("t1", TaskStatus.FAILED)), cancelled = false),
        )
        assertEquals(
            TaskStatus.NEEDS_USER,
            LiveSessionTracker.resolveFinalStatus(listOf(task("t1", TaskStatus.NEEDS_USER)), cancelled = false),
        )
        assertEquals(
            TaskStatus.CANCELLED,
            LiveSessionTracker.resolveFinalStatus(listOf(task("t1", TaskStatus.CANCELLED)), cancelled = false),
        )
    }
}
