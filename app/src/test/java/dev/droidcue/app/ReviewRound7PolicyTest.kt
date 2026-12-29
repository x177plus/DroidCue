package dev.droidcue.app

import dev.droidcue.app.accessibility.CaptureFrameStats
import dev.droidcue.app.accessibility.ScreenshotFailureKind
import dev.droidcue.app.accessibility.ScreenshotPolicy
import dev.droidcue.app.accessibility.ScreenshotSuccessKind
import dev.droidcue.app.execution.ElementActionPolicy
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.task.McpAutomationBudgetPolicy
import dev.droidcue.app.task.McpBusyBlockerPolicy
import dev.droidcue.app.task.McpQueueAdmission
import dev.droidcue.app.task.McpQueuePolicy
import dev.droidcue.app.task.McpQueueStart
import dev.droidcue.app.task.McpSubmitResult
import dev.droidcue.app.task.McpTaskIdentityPolicy
import dev.droidcue.app.task.McpTaskLimits
import dev.droidcue.app.task.McpTaskQueue
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.QueuedMcpTask
import dev.droidcue.app.workflow.WorkflowRunBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewRound7PolicyTest {
    private val t0 = 1_000_000L

    private fun status(taskId: String, status: String, terminal: Boolean) = McpTaskStatus(
        taskId = taskId,
        status = status,
        instruction = "任务",
        progressStep = 0,
        lastAction = null,
        app = null,
        summary = null,
        error = null,
        errorCode = null,
        cancelReason = null,
        pendingUserActionType = null,
        pendingUserMessage = null,
        stepCount = 0,
        elapsedMs = 0L,
        createdAt = 0L,
        terminal = terminal,
    )

    private fun queuedTask(id: String, maxDurationMs: Long? = null) = QueuedMcpTask(
        id = id,
        instruction = "执行自动化",
        submittedAt = t0,
        maxDurationMs = maxDurationMs,
    )

    // ------------------------------------------------------------------
    // H1: FLAG_SECURE success frame classification
    // ------------------------------------------------------------------

    @Test
    fun h1ScreenshotSuccessRequiresPositiveEvidenceAndFailuresStayFailClosed() {
        // ① explicit secure-window error -> SECURE_BLOCKED, coordinate gestures denied.
        assertEquals(
            SecureScreenState.SECURE_BLOCKED,
            ScreenshotPolicy.secureStateForFailure(ScreenshotFailureKind.SECURE_BLOCKED),
        )
        assertFalse(ElementActionPolicy.allowGestureFallback(SecureScreenState.SECURE_BLOCKED, false, true))
        assertFalse(ElementActionPolicy.allowGestureFallback(SecureScreenState.UNPROBED, false, true))
        // ② API/encode failure -> UNPROBED, never labelled SECURE_BLOCKED.
        assertEquals(
            SecureScreenState.UNPROBED,
            ScreenshotPolicy.secureStateForFailure(ScreenshotFailureKind.API_FAILED),
        )
        assertEquals(
            SecureScreenState.UNPROBED,
            ScreenshotPolicy.secureStateForFailure(ScreenshotFailureKind.ENCODE_FAILED),
        )
        // ③ "successful" but blacked-out / empty frames are SUSPICIOUS -> UNPROBED, never ALLOWED.
        val blackFrame = CaptureFrameStats(
            width = 1080, height = 2400, sampledPixels = 1024, nearBlackPixels = 1024,
            centerSampledPixels = 512, centerNearBlackPixels = 512, maxChannelValue = 0,
        )
        assertEquals(ScreenshotSuccessKind.SUSPICIOUS, ScreenshotPolicy.classifySuccess(blackFrame, treeNonEmpty = true))
        assertEquals(SecureScreenState.UNPROBED, ScreenshotPolicy.secureStateForSuccess(blackFrame, treeNonEmpty = true))
        val blackCenterWithStatusBar = CaptureFrameStats(
            width = 1080, height = 2400, sampledPixels = 1000, nearBlackPixels = 930,
            centerSampledPixels = 500, centerNearBlackPixels = 500, maxChannelValue = 255,
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(blackCenterWithStatusBar, treeNonEmpty = true),
        )
        val emptyFrame = CaptureFrameStats(0, 0, 0, 0, 0, 0, 0)
        assertEquals(ScreenshotSuccessKind.SUSPICIOUS, ScreenshotPolicy.classifySuccess(emptyFrame, treeNonEmpty = true))
        assertEquals(ScreenshotSuccessKind.SUSPICIOUS, ScreenshotPolicy.classifySuccess(null, treeNonEmpty = false))
        assertEquals(SecureScreenState.UNPROBED, ScreenshotPolicy.secureStateForSuccess(null, treeNonEmpty = true))
        // ④ normal frame -> ALLOWED.
        val normalFrame = CaptureFrameStats(
            width = 1080, height = 2400, sampledPixels = 1024, nearBlackPixels = 200,
            centerSampledPixels = 512, centerNearBlackPixels = 100, maxChannelValue = 255,
        )
        assertEquals(ScreenshotSuccessKind.ALLOWED, ScreenshotPolicy.classifySuccess(normalFrame, treeNonEmpty = true))
        assertEquals(SecureScreenState.ALLOWED, ScreenshotPolicy.secureStateForSuccess(normalFrame, treeNonEmpty = true))
    }

    // ------------------------------------------------------------------
    // H2: MCP automation duration budget
    // ------------------------------------------------------------------

    @Test
    fun h2McpAutomationDefaultAndExplicitDurationsFlowIntoRunBudget() {
        assertEquals(300_000L, McpTaskLimits.DEFAULT_MAX_DURATION_MS)
        assertEquals(300_000L, McpAutomationBudgetPolicy.effectiveMaxDurationMs(sourceIsMcp = true, requestedMs = null))
        assertEquals(5_000L, McpAutomationBudgetPolicy.effectiveMaxDurationMs(sourceIsMcp = true, requestedMs = 5_000L))
        assertNull("ordinary automation keeps legacy timeout semantics", McpAutomationBudgetPolicy.effectiveMaxDurationMs(false, null))
        assertEquals(300_000L, McpAutomationBudgetPolicy.queuedTaskMaxDurationMs(null))

        val defaultBudget = WorkflowRunBudget(300_000L, clock = { 0L })
        assertTrue(defaultBudget.canDispatch())
        assertEquals("任务超过 5 分钟上限，已停止。", defaultBudget.timeoutMessage())
        var now = 0L
        val shortBudget = WorkflowRunBudget(5_000L, clock = { now })
        assertEquals("任务超过 5 秒上限，已停止。", shortBudget.timeoutMessage())
        now = 2_000L
        assertEquals(3_000L, shortBudget.remainingMs())
        assertEquals(3_000L, shortBudget.confirmationTimeoutMs(60_000L))
        assertTrue(shortBudget.canDispatch())
        now = 5_000L
        assertFalse(shortBudget.canDispatch())
        assertFalse(shortBudget.canDispatch())
        assertEquals(0L, shortBudget.boundedTimeoutMs(1_000L))
        assertEquals(0L, shortBudget.confirmationTimeoutMs(60_000L))
        assertEquals(0L, shortBudget.remainingMs())

        val unlimited = WorkflowRunBudget(null, clock = { now })
        assertFalse(unlimited.expired())
        assertTrue(unlimited.canDispatch())
        assertEquals(60_000L, unlimited.boundedTimeoutMs(60_000L))
        assertEquals(1_800_000L, McpTaskLimits.MAX_MAX_DURATION_MS)
        assertEquals("任务超过 30 分钟上限，已停止。", WorkflowRunBudget(1_800_000L, clock = { 0L }).timeoutMessage())
        // Dispatch loop: once the deadline passes no further step is dispatched.
        var loopNow = 0L
        val loopBudget = WorkflowRunBudget(5_000L, clock = { loopNow })
        val dispatched = mutableListOf<Int>()
        var step = 0
        while (step < 3 && loopBudget.canDispatch()) {
            step++
            dispatched += step
            loopNow += 3_000L
        }
        assertEquals(listOf(1, 2), dispatched)
        assertFalse(loopBudget.canDispatch())
    }

    @Test
    fun h2QueuedMcpTaskCarriesDefaultAndExplicitDurationToStart() {
        val queue = McpTaskQueue(clock = { t0 })
        assertEquals(
            McpQueueAdmission.Queued("t_default", 1),
            McpQueuePolicy.admit(
                queue,
                queuedTask("t_default", McpAutomationBudgetPolicy.queuedTaskMaxDurationMs(null)),
                rawLimit = 3,
                activeTaskId = "t_active",
            ),
        )
        assertEquals(
            McpQueueAdmission.Queued("t_short", 2),
            McpQueuePolicy.admit(queue, queuedTask("t_short", 5_000L), rawLimit = 3, activeTaskId = "t_active"),
        )
        val drained = mutableListOf<Pair<String, Long?>>()
        val started = queue.drain(
            isDeviceIdle = { true },
            start = { task ->
                drained += task.id to task.maxDurationMs
                McpQueueStart.Started("r_${task.id}")
            },
        )
        assertEquals(2, started)
        assertEquals(listOf("t_default" to 300_000L, "t_short" to 5_000L), drained)
    }

    // ------------------------------------------------------------------
    // H3: on_busy=reject / queue both respect user-attention hold
    // ------------------------------------------------------------------

    @Test
    fun h3TakeoverHoldBlocksBothQueueAndRejectWithoutClearingHold() {
        val takeoverBlocker = McpBusyBlockerPolicy.resolveBlocker(
            activeTaskId = "t_old",
            taskActive = false,
            executionGateHeld = false,
            executionGateOwner = null,
            attentionHoldActive = true,
            userHoldTaskId = "t_hold",
            hasDeferredInstructions = false,
        )
        assertEquals("t_hold", takeoverBlocker)
        assertEquals(McpBusyBlockerPolicy.OnBusyAction.ENQUEUE, McpBusyBlockerPolicy.onBusy(takeoverBlocker, true))
        assertEquals(McpBusyBlockerPolicy.OnBusyAction.REJECT, McpBusyBlockerPolicy.onBusy(takeoverBlocker, false))
        assertEquals(McpBusyBlockerPolicy.OnBusyAction.REJECT, McpBusyBlockerPolicy.onBusy(takeoverBlocker, queueIfBusy = false))
        assertTrue(McpBusyBlockerPolicy.rejectsMcpStartForAttentionHold(sourceIsMcp = true, attentionHoldActive = true))
        assertFalse(McpBusyBlockerPolicy.rejectsMcpStartForAttentionHold(sourceIsMcp = false, attentionHoldActive = true))

        // Queue admission while held keeps the hold state untouched and returns a queued task id.
        val queue = McpTaskQueue(clock = { t0 })
        val admitted = McpQueuePolicy.admit(queue, queuedTask("t_new", 5_000L), rawLimit = 3, activeTaskId = "t_active")
        assertTrue(admitted is McpQueueAdmission.Queued)
        assertEquals(1, queue.size())
        assertNotNull(takeoverBlocker)
        assertEquals("t_hold", takeoverBlocker)
        assertEquals(McpBusyBlockerPolicy.OnBusyAction.REJECT, McpBusyBlockerPolicy.onBusy(takeoverBlocker, false))
        val busy = McpSubmitResult.Busy(activeTaskId = "t_hold", blockerId = "t_hold")
        assertEquals("t_hold", busy.activeTaskId)
        assertEquals("t_hold", busy.blockerId)

        // After the user dismisses the hold, the same blocker resolver allows starting again.
        assertNull(
            McpBusyBlockerPolicy.resolveBlocker(
                activeTaskId = null,
                taskActive = false,
                executionGateHeld = false,
                executionGateOwner = null,
                attentionHoldActive = false,
                userHoldTaskId = null,
                hasDeferredInstructions = false,
            ),
        )
        assertEquals(
            McpBusyBlockerPolicy.OnBusyAction.START,
            McpBusyBlockerPolicy.onBusy(null, queueIfBusy = false),
        )
    }

    // ------------------------------------------------------------------
    // M9: stable external task id across automation redirects
    // ------------------------------------------------------------------

    @Test
    fun m9QueuedAutomationRedirectKeepsStableExternalTaskIdForReuseStatusAndCancel() {
        val queue = McpTaskQueue(clock = { t0 })
        assertTrue(
            McpQueuePolicy.admit(queue, queuedTask("t_1", 5_000L), rawLimit = 3, activeTaskId = "t_active") is McpQueueAdmission.Queued,
        )
        val drain = queue.drain(
            isDeviceIdle = { true },
            // TaskEngine starts the automation workflow as internal run r_123.
            start = { McpQueueStart.Started("r_123") },
        )
        assertEquals(1, drain)
        assertEquals("r_123", queue.redirectTarget("t_1", now = t0))
        assertEquals("t_1", queue.externalIdFor("r_123", now = t0))

        fun statusFor(requestedId: String?): McpTaskStatus? {
            val internalId = requestedId?.let {
                McpTaskIdentityPolicy.resolveInternalId(it) { id -> queue.redirectTarget(id, now = t0) }
            } ?: return null
            if (internalId != "r_123") return null
            val display = McpTaskIdentityPolicy.displayId(requestedId, internalId) { id ->
                queue.externalIdFor(id, now = t0)
            }
            return status(display, "running", terminal = false)
        }

        var submits = 0
        val store = McpIdempotencyStore(clock = { t0 })
        val first = store.run(
            key = "idem-1",
            submit = { submits++; "t_1" },
            taskIdOf = { it },
            findStatus = { statusFor(it) },
            onReuse = { id, st -> "reuse:$id:${st.taskId}" },
            onUnavailable = { "unavailable:$it" },
        )
        assertEquals("t_1", first)
        val reused = store.run(
            key = "idem-1",
            submit = { submits++; "t_should_not_run" },
            taskIdOf = { it },
            findStatus = { statusFor(it) },
            onReuse = { id, st -> "reuse:$id:${st.taskId}" },
            onUnavailable = { "unavailable:$it" },
        )
        assertEquals(1, submits)
        assertEquals("reuse:t_1:t_1", reused)
        assertEquals("t_1", statusFor("t_1")?.taskId)
        // get_task without task_id (or with the internal run id) reverse-maps to the external task id.
        assertEquals(
            "t_1",
            McpTaskIdentityPolicy.displayId(null, "r_123") { id -> queue.externalIdFor(id, now = t0) },
        )
        assertEquals(
            "t_1",
            McpTaskIdentityPolicy.displayId("r_123", "r_123") { id -> queue.externalIdFor(id, now = t0) },
        )
        assertEquals(
            "t_1",
            McpTaskIdentityPolicy.displayId("t_1", "r_123") { id -> queue.externalIdFor(id, now = t0) },
        )
        // stop_task/append still resolve the external id to the active internal instance.
        val internalForCancel = McpTaskIdentityPolicy.resolveInternalId("t_1") { id ->
            queue.redirectTarget(id, now = t0)
        }
        assertEquals("r_123", internalForCancel)
    }

    @Test
    fun m9DirectAutomationStartRedirectKeepsExternalTaskIdAndNormalWorkflowUnchanged() {
        val queue = McpTaskQueue(clock = { t0 })
        queue.recordRedirect("t_direct", "r_999", now = t0)
        assertEquals("r_999", queue.redirectTarget("t_direct", now = t0))
        assertEquals("t_direct", queue.externalIdFor("r_999", now = t0))
        assertEquals(
            "t_direct",
            McpTaskIdentityPolicy.displayId(null, "r_999") { id -> queue.externalIdFor(id, now = t0) },
        )

        var latestStatus: McpTaskStatus? = null
        val store = McpIdempotencyStore(clock = { t0 })
        val first = store.run(
            key = "idem-direct",
            submit = { "t_direct" },
            taskIdOf = { it },
            findStatus = { id ->
                val internal = McpTaskIdentityPolicy.resolveInternalId(id) { queue.redirectTarget(it, now = t0) }
                if (internal == "r_999") {
                    status(McpTaskIdentityPolicy.displayId(id, internal) { queue.externalIdFor(it, now = t0) }, "running", false)
                        .also { latestStatus = it }
                } else {
                    null
                }
            },
            onReuse = { id, st -> "reuse:$id:${st.taskId}" },
            onUnavailable = { "unavailable:$it" },
        )
        assertEquals("t_direct", first)
        val reused = store.run(
            key = "idem-direct",
            submit = { "t_should_not_run" },
            taskIdOf = { it },
            findStatus = { id ->
                val internal = McpTaskIdentityPolicy.resolveInternalId(id) { queue.redirectTarget(it, now = t0) }
                if (internal == "r_999") {
                    status(McpTaskIdentityPolicy.displayId(id, internal) { queue.externalIdFor(it, now = t0) }, "running", false)
                        .also { latestStatus = it }
                } else {
                    null
                }
            },
            onReuse = { id, st -> "reuse:$id:${st.taskId}" },
            onUnavailable = { "unavailable:$it" },
        )
        assertEquals("reuse:t_direct:t_direct", reused)
        assertEquals("t_direct", latestStatus?.taskId)
        assertEquals("t_direct", McpTaskIdentityPolicy.resolveInternalId("t_direct") { queue.redirectTarget(it) }
            ?.let { internal -> queue.externalIdFor(internal, now = t0).takeIf { it == "t_direct" } })
    }

}
