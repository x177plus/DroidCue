package dev.droidcue.app

import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.task.McpQueueAdmission
import dev.droidcue.app.task.McpQueuePolicy
import dev.droidcue.app.task.McpQueueStart
import dev.droidcue.app.task.McpQueueState
import dev.droidcue.app.task.McpQueueStatusMapper
import dev.droidcue.app.task.McpTaskQueue
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.QueuedMcpTask
import dev.droidcue.app.task.QueuedMcpTaskOutcome
import dev.droidcue.app.task.awaitMcpTaskStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpTaskQueueTest {
    private val t0 = 1_000_000L

    private fun task(id: String, submittedAt: Long = t0, maxDurationMs: Long? = null) =
        QueuedMcpTask(
            id = id,
            instruction = "任务 $id",
            clientName = "client-$id",
            submittedAt = submittedAt,
            maxDurationMs = maxDurationMs,
        )

    private fun admit(
        queue: McpTaskQueue,
        task: QueuedMcpTask,
        limit: Int = 3,
        activeTaskId: String = "t_active",
    ): McpQueueAdmission = McpQueuePolicy.admit(queue, task, limit, activeTaskId)

    @Test
    fun defaultLimitIsThreeAndZeroDisablesQueueing() {
        assertEquals(3, AppSettings().mcpQueueLimit)
        assertEquals(3, McpQueuePolicy.effectiveLimit(AppSettings().mcpQueueLimit))
        assertEquals(0, McpQueuePolicy.effectiveLimit(0))
        assertEquals(10, McpQueuePolicy.effectiveLimit(10))
        assertEquals(10, McpQueuePolicy.effectiveLimit(99))
        assertEquals(0, McpQueuePolicy.effectiveLimit(-5))

        val queue = McpTaskQueue(clock = { t0 })
        val rejected = admit(queue, task("t_1"), limit = 0)
        assertTrue(rejected is McpQueueAdmission.Busy)
        assertEquals(0, queue.size())
    }

    @Test
    fun enqueueFillsToLimitAndRejectsWhenFull() {
        val queue = McpTaskQueue(clock = { t0 })
        assertEquals(McpQueueAdmission.Queued("t_1", 1), admit(queue, task("t_1"), limit = 2))
        assertEquals(McpQueueAdmission.Queued("t_2", 2), admit(queue, task("t_2"), limit = 2))
        val full = admit(queue, task("t_3"), limit = 2)
        assertEquals(McpQueueAdmission.QueueFull(2), full)
        assertEquals(listOf("t_1", "t_2"), queue.snapshot().map { it.id })
        assertEquals(2, queue.size())
    }

    @Test
    fun queuedMcpTaskCarriesPerTaskMaxDurationThroughAdmissionAndDrain() {
        val queue = McpTaskQueue(clock = { t0 })
        val explicit = task("t_1", maxDurationMs = 120_000L)
        assertEquals(McpQueueAdmission.Queued("t_1", 1), admit(queue, explicit, limit = 3))
        assertEquals(120_000L, queue.snapshot().single().maxDurationMs)
        assertEquals(120_000L, queue.stateFor("t_1", now = t0)?.let {
            (it as McpQueueState.Queued).task.maxDurationMs
        })
        var drainedMaxDuration: Long? = -1L
        val count = queue.drain(
            isDeviceIdle = { true },
            start = { entry ->
                drainedMaxDuration = entry.maxDurationMs
                McpQueueStart.Started(entry.id)
            },
        )
        assertEquals(1, count)
        assertEquals(120_000L, drainedMaxDuration)
        assertTrue(queue.isEmpty())
    }

    @Test
    fun fifoOrderAndDrainStartsHeadOnlyWhileIdle() {
        val queue = McpTaskQueue(clock = { t0 })
        listOf("t_1", "t_2", "t_3").forEach { assertEquals(true, admit(queue, task(it), limit = 3) is McpQueueAdmission.Queued) }

        var idle = true
        val started = mutableListOf<String>()
        val first = queue.drain(
            isDeviceIdle = { idle },
            start = { entry ->
                started += entry.id
                idle = false // simulated task now owns the device lock
                McpQueueStart.Started(entry.id)
            },
        )
        assertEquals(1, first)
        assertEquals(listOf("t_1"), started)
        assertEquals(listOf("t_2", "t_3"), queue.snapshot().map { it.id })

        // While busy every drain attempt leaves the head untouched.
        val busyDrain = queue.drain(
            isDeviceIdle = { idle },
            start = { started += it.id; McpQueueStart.Started(it.id) },
        )
        assertEquals(0, busyDrain)
        assertEquals(listOf("t_1"), started)
        assertEquals(listOf("t_2", "t_3"), queue.snapshot().map { it.id })

        idle = true
        val second = queue.drain(
            isDeviceIdle = { idle },
            start = { entry ->
                started += entry.id
                idle = false
                McpQueueStart.Started(entry.id)
            },
        )
        assertEquals(1, second)
        assertEquals(listOf("t_1", "t_2"), started)
        assertEquals(listOf("t_3"), queue.snapshot().map { it.id })
    }

    @Test
    fun busyStartKeepsHeadAndWaitsNextEvent() {
        val queue = McpTaskQueue(clock = { t0 })
        admit(queue, task("t_1"), limit = 3)
        admit(queue, task("t_2"), limit = 3)

        var idle = true
        var allowStart = false
        val attempts = mutableListOf<String>()
        val started = mutableListOf<String>()

        val first = queue.drain(
            isDeviceIdle = { idle },
            start = { entry ->
                attempts += entry.id
                if (!allowStart) McpQueueStart.Busy("t_other") else {
                    started += entry.id
                    idle = false
                    McpQueueStart.Started(entry.id)
                }
            },
        )
        assertEquals(0, first)
        assertEquals(listOf("t_1"), attempts)
        assertEquals(listOf("t_1", "t_2"), queue.snapshot().map { it.id })

        idle = true
        allowStart = true
        val second = queue.drain(
            isDeviceIdle = { idle },
            start = { entry ->
                attempts += entry.id
                started += entry.id
                idle = false
                McpQueueStart.Started(entry.id)
            },
        )
        assertEquals(1, second)
        assertEquals(listOf("t_1", "t_1"), attempts)
        assertEquals(listOf("t_1"), started)
        assertEquals(listOf("t_2"), queue.snapshot().map { it.id })

        idle = true
        val third = queue.drain(
            isDeviceIdle = { idle },
            start = { entry ->
                attempts += entry.id
                started += entry.id
                idle = false
                McpQueueStart.Started(entry.id)
            },
        )
        assertEquals(1, third)
        assertEquals(listOf("t_1", "t_1", "t_2"), attempts)
        assertEquals(listOf("t_1", "t_2"), started)
        assertTrue(queue.isEmpty())
    }

    @Test
    fun cancelQueuedReturnsCancelledStateAndNeverStarts() {
        val queue = McpTaskQueue(clock = { t0 })
        admit(queue, task("t_1"), limit = 3)
        admit(queue, task("t_2"), limit = 3)

        assertTrue(queue.cancelQueued("t_1", "mcp_stop", "MCP 远程终止", now = t0 + 5_000L))
        assertFalse(queue.cancelQueued("t_1", "mcp_stop", "MCP 远程终止", now = t0 + 5_000L))

        val state = queue.stateFor("t_1", now = t0 + 6_000L)
        assertTrue(state is McpQueueState.Terminal)
        val terminal = (state as McpQueueState.Terminal).terminal
        assertEquals(QueuedMcpTaskOutcome.CANCELLED, terminal.outcome)
        assertEquals("mcp_stop", terminal.cancelReason)

        val status = McpQueueStatusMapper.toStatus(state, now = t0 + 6_000L)
        assertEquals("cancelled", status.status)
        assertTrue(status.terminal)
        assertEquals("mcp_stop", status.cancelReason)
        assertEquals("MCP 远程终止", status.summary)
        assertEquals(5_000L, status.elapsedMs)

        val started = mutableListOf<String>()
        val count = queue.drain(
            isDeviceIdle = { true },
            start = { entry ->
                started += entry.id
                McpQueueStart.Started(entry.id)
            },
        )
        assertEquals(1, count)
        assertEquals(listOf("t_2"), started)
        assertEquals(0, queue.size())
        assertEquals("t_1", (queue.stateFor("t_1", now = t0 + 6_000L) as McpQueueState.Terminal).terminal.task.id)
    }

    @Test
    fun startErrorSkipsHeadRecordsFailureAndContinues() {
        val queue = McpTaskQueue(clock = { t0 })
        admit(queue, task("t_1"), limit = 3)
        admit(queue, task("t_2"), limit = 3)

        val attempts = mutableListOf<String>()
        val started = mutableListOf<String>()
        val count = queue.drain(
            isDeviceIdle = { true },
            start = { entry ->
                attempts += entry.id
                if (entry.id == "t_1") {
                    McpQueueStart.Error("自动化「流程A」还是草案")
                } else {
                    started += entry.id
                    McpQueueStart.Started(entry.id)
                }
            },
        )
        assertEquals(1, count)
        assertEquals(listOf("t_1", "t_2"), attempts)
        assertEquals(listOf("t_2"), started)
        assertTrue(queue.isEmpty())

        val failedState = queue.stateFor("t_1", now = t0 + 1_000L)
        assertTrue(failedState is McpQueueState.Terminal)
        val failed = McpQueueStatusMapper.toStatus(failedState!!, now = t0 + 1_000L)
        assertEquals("failed", failed.status)
        assertTrue(failed.terminal)
        assertEquals("start_failed", failed.errorCode)
        assertEquals("自动化「流程A」还是草案", failed.error)
        assertEquals("自动化「流程A」还是草案", failed.summary)
    }

    @Test
    fun drainRedirectsQueuedIdWhenAutomationStartsWithRunId() {
        val queue = McpTaskQueue(clock = { t0 })
        admit(queue, task("t_1"), limit = 3)
        val count = queue.drain(
            isDeviceIdle = { true },
            start = { McpQueueStart.Started("r_123") },
        )
        assertEquals(1, count)
        assertTrue(queue.isEmpty())
        assertNull(queue.stateFor("t_1", now = t0))
        assertEquals("r_123", queue.redirectTarget("t_1", now = t0))
    }

    @Test
    fun statusForQueuedSnapshotTracksPositionAndElapsed() {
        val queue = McpTaskQueue(clock = { t0 })
        admit(queue, task("t_1"), limit = 3)
        admit(queue, task("t_2"), limit = 3)

        val state = queue.stateFor("t_2", now = t0 + 2_500L)
        assertTrue(state is McpQueueState.Queued)
        val status = McpQueueStatusMapper.toStatus(state!!, now = t0 + 2_500L)
        assertEquals("t_2", status.taskId)
        assertEquals("queued", status.status)
        assertEquals("任务 t_2", status.instruction)
        assertEquals(0, status.progressStep)
        assertEquals("排队中（第 2 位）", status.lastAction)
        assertEquals(t0, status.createdAt)
        assertEquals(2_500L, status.elapsedMs)
        assertFalse(status.terminal)

        queue.cancelQueued("t_1", "mcp_stop", "MCP 远程终止", now = t0 + 3_000L)
        val shifted = McpQueueStatusMapper.toStatus(queue.stateFor("t_2", now = t0 + 3_500L)!!, now = t0 + 3_500L)
        assertEquals("排队中（第 1 位）", shifted.lastAction)
    }

    @Test
    fun terminalHistoryIsBoundedAndExpires() {
        var now = t0
        val queue = McpTaskQueue(terminalTtlMs = 1_000L, terminalCapacity = 2, clock = { now })
        admit(queue, task("t_1"), limit = 3)
        admit(queue, task("t_2"), limit = 3)
        admit(queue, task("t_3"), limit = 3)
        assertTrue(queue.cancelQueued("t_1", "mcp_stop", "终止", now = t0))
        assertTrue(queue.cancelQueued("t_2", "mcp_stop", "终止", now = t0 + 100L))
        assertTrue(queue.cancelQueued("t_3", "mcp_stop", "终止", now = t0 + 200L))

        // Capacity evicts the oldest terminal record.
        assertNull(queue.stateFor("t_1", now = t0 + 300L))
        assertNotNull(queue.stateFor("t_2", now = t0 + 300L))
        assertNotNull(queue.stateFor("t_3", now = t0 + 300L))

        // TTL expires records finished more than 1s ago.
        assertNull(queue.stateFor("t_2", now = t0 + 1_101L))
        assertNotNull(queue.stateFor("t_3", now = t0 + 1_200L))
        assertNull(queue.stateFor("t_3", now = t0 + 1_201L))
    }

    @Test
    fun awaitStatusPollsQueuedUntilDeadline() = runBlocking {
        var now = 0L
        var polls = 0
        val queued = McpQueueStatusMapper.toStatus(
            McpQueueState.Queued(task("t_1", submittedAt = 0), 1),
            now = 0,
        )
        val result = awaitMcpTaskStatus(
            taskId = "t_1",
            waitSeconds = 1,
            currentTaskId = { null },
            latestStoredTaskId = { null },
            statusFor = { polls++; queued },
            clock = { now },
            sleep = { now += 500L },
        )
        assertEquals("queued", result?.status)
        assertFalse(result!!.terminal)
        assertTrue("queued is not terminal and must keep polling: polls=$polls", polls >= 3)
        assertEquals(1_000L, now)
    }

    @Test
    fun awaitStatusStopsWhenTaskBecomesTerminal() = runBlocking {
        var now = 0L
        var polls = 0
        val queued = McpQueueStatusMapper.toStatus(
            McpQueueState.Queued(task("t_1", submittedAt = 0), 1),
            now = 0,
        )
        val done = McpTaskStatus(
            taskId = "t_1",
            status = "succeeded",
            instruction = "任务 t_1",
            progressStep = 1,
            lastAction = "完成",
            app = null,
            summary = "已完成",
            error = null,
            errorCode = null,
            cancelReason = null,
            pendingUserActionType = null,
            pendingUserMessage = null,
            stepCount = 1,
            elapsedMs = 200L,
            createdAt = 0L,
            terminal = true,
        )
        val result = awaitMcpTaskStatus(
            taskId = "t_1",
            waitSeconds = 30,
            currentTaskId = { null },
            latestStoredTaskId = { null },
            statusFor = { polls++; if (polls == 1) queued else done },
            clock = { now },
            sleep = { now += 200L },
        )
        assertEquals("succeeded", result?.status)
        assertTrue(result!!.terminal)
        assertEquals(2, polls)
        assertEquals(200L, now)
    }

    @Test
    fun awaitStatusWithZeroWaitReturnsQueuedImmediatelyAndResolvesDefaultTaskId() = runBlocking {
        var slept = false
        val queued = McpQueueStatusMapper.toStatus(
            McpQueueState.Queued(task("t_1", submittedAt = 0), 1),
            now = 0,
        )
        var askedId: String? = null
        val result = awaitMcpTaskStatus(
            taskId = null,
            waitSeconds = 0,
            currentTaskId = { "t_current" },
            latestStoredTaskId = { "t_stored" },
            statusFor = { askedId = it; queued },
            clock = { 0L },
            sleep = { slept = true },
        )
        assertEquals("queued", result?.status)
        assertEquals("t_current", askedId)
        assertFalse(slept)
    }
}
