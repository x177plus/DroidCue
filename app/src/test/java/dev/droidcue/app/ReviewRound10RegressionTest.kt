package dev.droidcue.app

import dev.droidcue.app.accessibility.CaptureFrameStats
import dev.droidcue.app.accessibility.ScreenshotPolicy
import dev.droidcue.app.accessibility.ScreenshotSuccessKind
import dev.droidcue.app.agent.PlanAction
import dev.droidcue.app.agent.TextPlanner
import dev.droidcue.app.agent.WorkflowAiRepairRunner
import dev.droidcue.app.agent.WorkflowRepairCallbacks
import dev.droidcue.app.agent.WorkflowRepairOutcome
import dev.droidcue.app.agent.WorkflowRepairRequest
import dev.droidcue.app.agent.WorkflowRepairVerification
import dev.droidcue.app.data.ManualRepeatSpec
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.mcp.InMemoryMcpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyRecord
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.perception.OcrInferenceSession
import dev.droidcue.app.perception.OcrSessionLoader
import dev.droidcue.app.perception.OcrTensorOutput
import dev.droidcue.app.perception.PpOcrPipeline
import dev.droidcue.app.perception.RgbImage
import dev.droidcue.app.realtime.LiveTakeOverState
import dev.droidcue.app.safety.LiveBlock
import dev.droidcue.app.task.ActiveTaskState
import dev.droidcue.app.task.AutomationFinalizeCoordinator
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.McpTaskQueue
import dev.droidcue.app.task.McpQueueStart
import dev.droidcue.app.task.McpQueueState
import dev.droidcue.app.task.QueuedMcpTask
import dev.droidcue.app.task.QueuedMcpTaskOutcome
import dev.droidcue.app.task.TaskAttentionHoldGate
import dev.droidcue.app.task.TaskInstanceBinding
import dev.droidcue.app.workflow.ActiveRunState
import dev.droidcue.app.workflow.WorkflowFallbackPolicy
import dev.droidcue.app.workflow.WorkflowFallbackResolution
import dev.droidcue.app.workflow.WorkflowFallbackSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ReviewRound10RegressionTest {

    // ------------------------------------------------------------------
    // H-02: tied task/block deadline keeps resolved timeout + pendingVerify
    // ------------------------------------------------------------------

    @Test
    fun h02TiedTaskAndBlockDeadlineKeepsResolvedTaskTimeoutAndPendingVerify() = runBlocking {
        var now = 0L
        val step = WorkflowStep(id = "s1", type = "tap", label = "点目标", target = Selector(text = "目标"))
        val workflow = WorkflowDefinition(
            id = "wf_tie",
            name = "并列截止",
            steps = listOf(step),
            policy = WorkflowPolicy(aiFallback = true),
        )
        val runner = object : WorkflowAiRepairRunner {
            override suspend fun repair(
                request: WorkflowRepairRequest,
                callbacks: WorkflowRepairCallbacks,
            ): WorkflowRepairOutcome {
                now = 1_000L
                return WorkflowRepairOutcome.Failed(
                    code = "ai_repair_timeout",
                    message = "AI 修复超时",
                    actionsUsed = 1,
                    pendingSideEffect = true,
                )
            }
        }
        val session = WorkflowFallbackSession(
            runner = runner,
            recordStep = {},
            updateProgress = {},
            audit = { _, _, _, _, _ -> },
            isCancelled = { false },
            awaitConfirmation = { ConfirmationChoice.DENIED },
            verify = { _, _, _, _, _, _ -> WorkflowRepairVerification(true, "ok") },
            clock = { now },
        )
        val resolution = session.handleFailure(
            workflow = workflow,
            step = step,
            path = "1.repeat[1].2",
            failureCode = "element_not_found",
            failureMessage = "缺失",
            elapsedMs = 0,
            deviceLocked = false,
            autoUnlockFlow = false,
            deadlineElapsedMs = 5_000L,
            deadlineCode = "repeat_timeout",
            deadlineMessage = "重复块超时",
            deadlineResolver = { elapsed ->
                WorkflowFallbackPolicy.resolveDeadlineOutcome(
                    nowElapsedMs = elapsed,
                    taskDeadlineElapsedMs = 1_000L,
                    taskTimeoutMessage = "任务超过预算",
                    blockDeadlineElapsedMs = 1_000L,
                    blockTimeoutCode = "repeat_timeout",
                    blockTimeoutMessage = "重复块超时",
                    repairDeadlineElapsedMs = 5_000L,
                    repairTimeoutMessage = "AI 修复超时",
                )
            },
        )
        val failed = resolution as WorkflowFallbackResolution.Failed
        assertEquals("timeout", failed.code)
        assertTrue(failed.message.contains("人工核实"))
        assertTrue(failed.pendingSideEffect)
    }

    // ------------------------------------------------------------------
    // H-02: OCR controllable-delay sessions/loader
    // ------------------------------------------------------------------

    private class FakeOcrSession(
        private val output: OcrTensorOutput? = null,
        private val onBeforeCheckpoint: (() -> Unit)? = null,
        private val onAfterRun: (() -> Unit)? = null,
    ) : OcrInferenceSession {
        var inferenceCalls = 0
            private set
        override val inputName: String = "x"
        override val outputName: String = "y"
        override fun run(input: FloatArray, shape: LongArray, beforeRun: () -> Boolean): OcrTensorOutput? {
            onBeforeCheckpoint?.invoke()
            if (!beforeRun()) return null
            inferenceCalls++
            onAfterRun?.invoke()
            return output
        }
        override fun close() {}
    }

    private fun blankRgb(size: Int = 32): RgbImage = RgbImage(size, size, ByteArray(size * size * 3))

    private fun detOutputWithOneBox(): OcrTensorOutput {
        val size = 32
        val prob = FloatArray(size * size)
        for (y in 8 until 16) for (x in 8 until 16) prob[y * size + x] = 0.9f
        return OcrTensorOutput(longArrayOf(1, 1, size.toLong(), size.toLong()), prob)
    }

    private fun recOutputFor(textIndex: Int = 1): OcrTensorOutput {
        // Shape [1, timeSteps=2, classes=5]; step0 picks textIndex, step1 blank.
        val classes = 5
        val probs = FloatArray(2 * classes)
        probs[0 * classes + textIndex] = 0.95f
        probs[1 * classes + 0] = 0.95f
        return OcrTensorOutput(longArrayOf(1, 2, classes.toLong()), probs)
    }

    @Test
    fun h02OcrSessionLoaderChecksDeadlineBetweenDetectionAndRecognitionInit() {
        var now = 0L
        val loaded = mutableListOf<String>()
        val loader = OcrSessionLoader { path ->
            loaded += path
            if (path == "det") now = 100L
            FakeOcrSession(output = if (path == "det") detOutputWithOneBox() else recOutputFor())
        }
        val pipeline = PpOcrPipeline("det", "rec", loader)
        val result = pipeline.recognizeWithinDeadline(blankRgb(), listOf("a"), deadlineElapsedMs = 100L) { now }
        assertTrue(result.aborted)
        assertEquals("after_detection_session_load", result.abortStage)
        assertEquals(listOf("det"), loaded)
        assertTrue(result.texts.isEmpty())
        pipeline.close()
    }

    @Test
    fun h02OcrDetectionRunCrossingDeadlineAbortsBeforeInferenceAndRecognitionRun() {
        var now = 0L
        val detSession = FakeOcrSession(
            output = detOutputWithOneBox(),
            onBeforeCheckpoint = { now = 100L },
        )
        val recSession = FakeOcrSession(output = recOutputFor())
        val pipeline = PpOcrPipeline("det", "rec", OcrSessionLoader { path ->
            if (path == "det") detSession else recSession
        })
        val result = pipeline.recognizeWithinDeadline(blankRgb(), listOf("a"), deadlineElapsedMs = 100L) { now }
        assertTrue(result.aborted)
        assertEquals("during_detection_run", result.abortStage)
        assertEquals(0, detSession.inferenceCalls)
        assertEquals(0, recSession.inferenceCalls)
        pipeline.close()
    }

    @Test
    fun h02OcrDetectionRunReturningAfterDeadlineDiscardsOutputBeforePostprocess() {
        var now = 0L
        val detSession = FakeOcrSession(
            output = detOutputWithOneBox(),
            onAfterRun = { now = 100L },
        )
        val recSession = FakeOcrSession(output = recOutputFor())
        val pipeline = PpOcrPipeline("det", "rec", OcrSessionLoader { path ->
            if (path == "det") detSession else recSession
        })
        val result = pipeline.recognizeWithinDeadline(blankRgb(), listOf("a"), deadlineElapsedMs = 100L) { now }
        assertTrue(result.aborted)
        assertEquals("during_detection_run", result.abortStage)
        assertEquals(1, detSession.inferenceCalls)
        assertEquals(0, recSession.inferenceCalls)
        pipeline.close()
    }

    @Test
    fun h02OcrPerBoxRecognitionCheckpointCrossingDeadlineNeverRunsInference() {
        var now = 0L
        val detSession = FakeOcrSession(output = detOutputWithOneBox())
        val recSession = FakeOcrSession(
            output = recOutputFor(),
            onBeforeCheckpoint = { now = 100L },
        )
        val pipeline = PpOcrPipeline("det", "rec", OcrSessionLoader { path ->
            if (path == "det") detSession else recSession
        })
        val result = pipeline.recognizeWithinDeadline(blankRgb(), listOf("a"), deadlineElapsedMs = 100L) { now }
        assertTrue("expected boxes to reach recognition, stage=${result.abortStage}", result.aborted)
        assertEquals("after_box", result.abortStage)
        assertEquals(1, detSession.inferenceCalls)
        assertEquals(0, recSession.inferenceCalls)
        pipeline.close()
    }

    @Test
    fun h02OcrRecognitionRunReturningAfterDeadlineDiscardsLateText() {
        var now = 0L
        val detSession = FakeOcrSession(output = detOutputWithOneBox())
        val recSession = FakeOcrSession(
            output = recOutputFor(),
            onAfterRun = { now = 100L },
        )
        val pipeline = PpOcrPipeline("det", "rec", OcrSessionLoader { path ->
            if (path == "det") detSession else recSession
        })
        val result = pipeline.recognizeWithinDeadline(blankRgb(), listOf("a"), deadlineElapsedMs = 100L) { now }
        assertTrue(result.aborted)
        assertEquals("after_box", result.abortStage)
        assertEquals(1, recSession.inferenceCalls)
        assertTrue(result.texts.isEmpty())
        pipeline.close()
    }

    @Test
    fun h02OcrWithinDeadlineStillReturnsRecognizedText() {
        val pipeline = PpOcrPipeline(
            "det", "rec",
            OcrSessionLoader { path ->
                FakeOcrSession(output = if (path == "det") detOutputWithOneBox() else recOutputFor())
            },
        )
        val result = pipeline.recognizeWithinDeadline(blankRgb(), listOf("a", "b", "c", "d"), deadlineElapsedMs = 10_000L) { 0L }
        assertFalse(result.aborted)
        assertEquals("a", result.texts.single().text)
        pipeline.close()
    }

    // ------------------------------------------------------------------
    // M-01 / N4-M02: confirmation pre-check must not supersede valid waiter
    // ------------------------------------------------------------------

    private fun confirmationRequest(timeoutMs: Long = 60_000L, deadlineAtMs: Long? = null, taskId: String = "") =
        ConfirmationRequest(
            title = "确认", targetApp = "设置", action = "删除", objectText = "文件",
            riskLabel = "删除", riskNote = "确认", timeoutMs = timeoutMs,
            deadlineAtMs = deadlineAtMs, taskId = taskId,
        )

    @Test
    fun m01DelayedCancelledRequestNeverSupersedesExistingValidConfirmation() = runBlocking {
        val manager = ConfirmationManager()
        val bChoice = async(Dispatchers.Default) { manager.request(confirmationRequest(taskId = "B")) }
        waitUntil(2_000L) { manager.pending.value?.taskId == "B" }
        val bPending = manager.pending.value!!
        val aResult = manager.request(confirmationRequest(taskId = "A"), cancelCheck = { true })
        assertEquals(ConfirmationChoice.CANCELLED, aResult)
        assertEquals("B pending request must remain installed", bPending.instanceId, manager.pending.value?.instanceId)
        assertTrue(manager.approve(instanceId = bPending.instanceId))
        assertEquals(ConfirmationChoice.APPROVED, bChoice.await())
        assertNull(manager.pending.value)
    }

    @Test
    fun m01ExpiredDelayedRequestNeverSupersedesExistingValidConfirmation() = runBlocking {
        val manager = ConfirmationManager { 1_000L }
        val bChoice = async(Dispatchers.Default) { manager.request(confirmationRequest(taskId = "B")) }
        waitUntil(2_000L) { manager.pending.value?.taskId == "B" }
        val bPending = manager.pending.value!!
        val a = confirmationRequest(taskId = "A", deadlineAtMs = 900L)
        assertEquals(ConfirmationChoice.TIMEOUT, manager.request(a))
        assertEquals(bPending.instanceId, manager.pending.value?.instanceId)
        assertTrue(manager.approve(instanceId = bPending.instanceId))
        assertEquals(ConfirmationChoice.APPROVED, bChoice.await())
    }

    // ------------------------------------------------------------------
    // M-04: ordered authorized literals with colliding normalized values
    // ------------------------------------------------------------------

    @Test
    fun m04CollidingAuthorizedLiteralsBindByInputActionOrderInBothDirections() {
        val first = "第一个输入框输入‘内容’，第二个输入框输入““内容””"
        val reverse = "第一个输入框输入““内容””，第二个输入框输入‘内容’"
        val rawTwoTypes = """{"steps":[{"action":"type","text":"内容"},{"action":"type","text":"内容"}]}"""

        val plan1 = TextPlanner.parse(rawTwoTypes, instruction = first)
        assertNotNull(plan1)
        assertFalse(plan1!!.needsVision)
        assertEquals(listOf("内容", "“内容”"), plan1.steps.map { it.text })
        assertEquals(listOf(PlanAction.TYPE, PlanAction.TYPE), plan1.steps.map { it.action })

        val plan2 = TextPlanner.parse(rawTwoTypes, instruction = reverse)
        assertNotNull(plan2)
        assertFalse(plan2!!.needsVision)
        assertEquals(listOf("“内容”", "内容"), plan2.steps.map { it.text })

        // Ambiguous normalized candidates with mismatched input-step count cannot be bound -> needsVision.
        val ambiguous = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"内容"}]}""",
            instruction = first,
        )
        assertNotNull(ambiguous)
        assertTrue(ambiguous!!.needsVision)
        assertTrue(ambiguous.steps.isEmpty())
    }

    // ------------------------------------------------------------------
    // N4-M02: TTL pruning uses persisted absolute expiresAt
    // ------------------------------------------------------------------

    @Test
    fun n4m02PrunesByIdempotencyExpiresAtNotCreatedAtApproximation() {
        val persistence = InMemoryMcpIdempotencyPersistence()
        persistence.save(
            McpIdempotencyRecord(
                key = "k", taskId = "t_old", createdAt = 0L, expiresAt = 100L,
            )
        )
        var submittedPreferred: String? = null
        val store = McpIdempotencyStore(
            ttlMs = 10_000L,
            clock = { 500L },
            persistence = persistence,
            idGenerator = { "t_new" },
        )
        val result = store.runReserved<String>(
            key = "k",
            submit = { preferred ->
                submittedPreferred = preferred
                preferred ?: "null"
            },
            taskIdOf = { id -> id.takeIf { it == "t_new" } },
            findStatus = { null },
            onReuse = { id, _ -> "reused:$id" },
            onUnavailable = { id -> "unavailable:$id" },
        )
        assertEquals("t_new", result)
        assertEquals("t_new", submittedPreferred)
        assertEquals("t_new", persistence.loadAll().single().taskId)

        // Before expiresAt the persisted record is still honored (no new submit).
        val persistence2 = InMemoryMcpIdempotencyPersistence()
        persistence2.save(
            McpIdempotencyRecord(key = "k2", taskId = "t_existing", createdAt = 0L, expiresAt = 100L)
        )
        var submit2 = false
        val store2 = McpIdempotencyStore(
            ttlMs = 10_000L,
            clock = { 99L },
            persistence = persistence2,
            idGenerator = { "t_new2" },
        )
        val reused = store2.runReserved<String>(
            key = "k2",
            submit = { submit2 = true; "submitted" },
            taskIdOf = { null },
            findStatus = { null },
            onReuse = { id, _ -> "reused:$id" },
            onUnavailable = { id -> "unavailable:$id" },
        )
        assertEquals("unavailable:t_existing", reused)
        assertFalse(submit2)
    }

    // ------------------------------------------------------------------
    // N4-H01: idempotency/queue lock-order invariants
    // ------------------------------------------------------------------

    @Test
    fun n4h01IdempotencyLockIsNotHeldDuringSubmit() {
        val store = McpIdempotencyStore(idGenerator = { "t_pre" })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val submitDone = AtomicBoolean(false)
        val t1 = Thread {
            store.runReserved<String>(
                key = "k",
                submit = { preferred ->
                    entered.countDown()
                    if (!release.await(3, TimeUnit.SECONDS)) error("release timeout")
                    preferred ?: "none"
                },
                taskIdOf = { it },
                findStatus = { null },
                onReuse = { id, _ -> id },
                onUnavailable = { it },
            )
            submitDone.set(true)
        }
        t1.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val bindResult = AtomicReference<Boolean?>(null)
        val t2 = Thread { bindResult.set(store.bindInternalId("k", "t_pre", "r_internal")) }
        t2.start()
        t2.join(2_000)
        assertFalse("bindInternalId must not wait for the idempotency lock across submit", t2.isAlive)
        assertEquals(true, bindResult.get())
        assertFalse(submitDone.get())
        release.countDown()
        t1.join(3_000)
        assertTrue(submitDone.get())
    }

    @Test
    fun n4h01QueueDrainDoesNotHoldQueueMonitorAcrossStart() {
        val queue = McpTaskQueue()
        assertNotNull(queue.enqueue(QueuedMcpTask(id = "t1", instruction = "a", submittedAt = 0L), limit = 3))
        val startEntered = CountDownLatch(1)
        val siblingDone = CountDownLatch(1)
        val siblingError = AtomicReference<Throwable?>(null)
        val sibling = Thread {
            try {
                startEntered.await(2, TimeUnit.SECONDS)
                // Old @Synchronized drain held the queue monitor across start() and blocked this.
                queue.enqueue(QueuedMcpTask(id = "t2", instruction = "b", submittedAt = 0L), limit = 3)
            } catch (t: Throwable) {
                siblingError.set(t)
            } finally {
                siblingDone.countDown()
            }
        }
        sibling.start()
        val started = queue.drain(
            isDeviceIdle = { true },
            start = { task ->
                startEntered.countDown()
                assertTrue("queue monitor must be free during start", siblingDone.await(2, TimeUnit.SECONDS))
                McpQueueStart.Started(task.id)
            },
        )
        assertEquals(2, started)
        assertNull(siblingError.get())
        sibling.join(2_000)
        assertFalse(sibling.isAlive)
    }

    // ------------------------------------------------------------------
    // N3-H02 / N4-M03: take-over finite state machine
    // ------------------------------------------------------------------

    @Test
    fun n4m03TakeOverGraceWindowReleasesOnlyForOrdinaryReceiverAndNeverOnReadFailure() {
        // No chooser ever observed: stays paused during grace, then releases for ordinary receiver.
        val fast = LiveTakeOverState(chooserOpenTimeoutMs = 2_500L)
        fast.begin("unknown", now = 0L, receiverCandidates = listOf("com.example.receiver"))
        assertTrue(fast.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 100L))
        assertTrue(fast.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 2_500L))
        assertTrue("self never releases", fast.observe("dev.droidcue.app", listOf("dev.droidcue.app"), false, now = 9_000L, selfPackage = "dev.droidcue.app"))
        assertTrue("system resolver never releases", fast.observe("android", listOf("android"), false, now = 9_001L))
        assertTrue("unknown marker never releases", fast.observe("unknown", listOf("unknown"), false, now = 9_002L))
        assertTrue("window read failure never releases", fast.observe("com.example.receiver", emptyList(), false, now = 9_003L, windowReadOk = false))
        assertFalse(fast.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 9_004L))
        assertFalse(fast.active)
    }

    @Test
    fun n4m03ChooserCoveringSelfIsObservedViaWindowsAndReleaseNeedsChooserWindowGone() {
        val state = LiveTakeOverState(chooserOpenTimeoutMs = 2_500L)
        state.begin("unknown", now = 0L, receiverCandidates = listOf("com.example.receiver"))
        // Foreground is DroidCue itself, but real window list still contains chooser.
        assertTrue(
            state.observe(
                "dev.droidcue.app",
                listOf("dev.droidcue.app", "android"),
                chooserUiHint = false,
                now = 100L,
                windowReadOk = true,
                selfPackage = "dev.droidcue.app",
            )
        )
        assertTrue(state.hasSeenChooser())
        // Multi-window momentary foreground switch while chooser window remains: keep paused.
        assertTrue(
            state.observe(
                "com.example.other",
                listOf("com.example.other", "android"),
                chooserUiHint = false,
                now = 200L,
                windowReadOk = true,
                selfPackage = "dev.droidcue.app",
            )
        )
        // Window read failure never releases.
        assertTrue(
            state.observe(
                "com.example.receiver",
                emptyList(),
                chooserUiHint = false,
                now = 300L,
                windowReadOk = false,
                selfPackage = "dev.droidcue.app",
            )
        )
        // Chooser window disappeared and ordinary receiver is foreground -> release.
        assertFalse(
            state.observe(
                "com.example.receiver",
                listOf("com.example.receiver"),
                chooserUiHint = false,
                now = 400L,
                windowReadOk = true,
                selfPackage = "dev.droidcue.app",
            )
        )
        assertFalse(state.active)
    }

    @Test
    fun n4m03RepeatedEchoDoesNotResetTakeOverObservationState() {
        val state = LiveTakeOverState(chooserOpenTimeoutMs = 2_500L)
        val block = LiveBlock("take_over", "等待选择器", "unknown", listOf("com.example.receiver"))
        assertTrue(state.beginFromBlock(block, now = 0L))
        assertTrue(state.observe("android", listOf("android"), true, now = 100L))
        assertTrue(state.hasSeenChooser())
        // Echo arriving later must not clear chooserSeen or reset startedAt.
        assertFalse(state.beginFromBlock(block, now = 2_000L))
        assertTrue(state.hasSeenChooser())
        // Chooser gone -> receiver releases immediately because chooser was seen.
        assertFalse(
            state.observe(
                "com.example.receiver",
                listOf("com.example.receiver"),
                false,
                now = 2_100L,
            )
        )
    }

    // ------------------------------------------------------------------
    // N3-M01 / N4-H02 / N4-H03: automation finalize ownership + deferred disposal
    // ------------------------------------------------------------------

    private fun terminalRun(
        id: String,
        status: TaskStatus,
        finishedAt: Long = 99L,
    ) = ActiveRunState(
        id = id,
        workflowId = "wf_1",
        workflowName = "流程",
        workflowVersion = 1,
        triggerType = "instruction",
        manual = ManualRepeatSpec(),
        status = status,
        progress = "结束",
        resultSummary = if (status == TaskStatus.SUCCEEDED) "完成" else null,
        error = if (status == TaskStatus.FAILED || status == TaskStatus.CANCELLED) "boom" else null,
        errorCode = if (status == TaskStatus.FAILED) "failed" else null,
        cancelReason = if (status == TaskStatus.CANCELLED) "cancel" else null,
        finishedAt = finishedAt,
    )

    @Test
    fun n3m01N4h03FailedInstanceDisposesOnlyItsOwnDeferredEvenAfterDismiss() {
        val workflow = WorkflowDefinition(id = "wf_1", name = "流程", steps = listOf(WorkflowStep(type = "tap", label = "点")))
        val initial = TaskRecord(
            id = "rA", source = TaskSource.AUTOMATION.wire, instruction = "流程",
            status = TaskStatus.RUNNING, createdAt = 1L, startedAt = 1L,
            workflowId = "wf_1", workflowVersion = 1, handling = "workflow",
        )
        val binding = TaskInstanceBinding()
        val hold = TaskAttentionHoldGate()
        var current: ActiveTaskState? = ActiveTaskState(
            id = "rB", instruction = "任务B", source = TaskSource.MCP, status = TaskStatus.RUNNING,
        )
        var record: TaskRecord? = TaskRecord(id = "rB", source = TaskSource.MCP.wire, instruction = "任务B")
        val discarded = mutableListOf<String>()
        val saved = mutableListOf<TaskRecord>()
        var drains = 0
        val finalizer = AutomationFinalizeCoordinator(
            binding = binding,
            attentionHold = hold,
            currentState = { current },
            updateCurrent = { current = it },
            updateRecord = { record = it },
            snapshotVoiceLines = { listOf(dev.droidcue.app.data.VoiceLine("B-line", "instruction")) },
            discardDeferredForInstance = { id -> discarded += id },
            saveTask = { saved += it },
            requestDrain = { drains++ },
        )
        binding.start("rB") {}
        // A was failed and already detached at publish; user dismisses its terminal UI before
        // onFinished, and B has started in the meantime.
        val token = hold.beginTerminal("rA")
        hold.dismiss("rA")
        val prePublished = AutomationFinalizeCoordinator.PrePublished(
            owned = true,
            token = token,
            voiceLines = listOf(dev.droidcue.app.data.VoiceLine("A-line", "instruction")),
            dismissedAtPublish = false,
        )
        finalizer.finish(
            run = terminalRun("rA", TaskStatus.FAILED),
            workflow = workflow,
            instruction = "流程",
            source = TaskSource.MCP,
            clientName = "mcp",
            sessionId = null,
            initialRecord = initial,
            runVoiceLines = listOf(dev.droidcue.app.data.VoiceLine("A-line", "instruction")),
            prePublished = prePublished,
        )
        assertEquals(listOf("rA"), discarded)
        assertEquals("rA", saved.single().id)
        assertEquals(TaskStatus.FAILED, saved.single().status)
        assertEquals("rB", current?.id)
        assertEquals("rB", record?.id)
        assertEquals("rB", binding.activeTaskId())
        assertFalse("dismissed failed run must not arm hold", hold.isPaused())
        assertTrue(binding.appendExtra("rB", "B-append"))
        assertEquals(1, drains)
    }

    @Test
    fun n4h02OldInstanceDetachedBeforeNewAutomationFirstStateBinds() {
        val binding = TaskInstanceBinding()
        val hold = TaskAttentionHoldGate()
        val workflow = WorkflowDefinition(id = "wf_1", name = "流程", steps = listOf(WorkflowStep(type = "tap", label = "点")))
        val initialA = TaskRecord(
            id = "rA", source = TaskSource.AUTOMATION.wire, instruction = "流程A",
            status = TaskStatus.RUNNING, createdAt = 1L, startedAt = 1L,
            workflowId = "wf_1", workflowVersion = 1, handling = "workflow",
        )
        // A publishes terminal -> detaches binding (simulating TaskEngine onState terminal).
        binding.start("rA") {}
        val tokenA = hold.beginTerminal("rA")
        binding.finish("rA") {}
        // B starts and binds its own instance/current state.
        var current: ActiveTaskState? = null
        var record: TaskRecord? = null
        var saves = 0
        val finalizer = AutomationFinalizeCoordinator(
            binding = binding,
            attentionHold = hold,
            currentState = { current },
            updateCurrent = { current = it },
            updateRecord = { record = it },
            snapshotVoiceLines = { listOf(dev.droidcue.app.data.VoiceLine("A-line", "instruction")) },
            discardDeferredForInstance = {},
            saveTask = { saves++ },
            requestDrain = {},
        )
        binding.start("rB") {
            current = ActiveTaskState(id = "rB", instruction = "流程B", source = TaskSource.MCP, status = TaskStatus.RUNNING)
            record = TaskRecord(id = "rB", source = TaskSource.MCP.wire, instruction = "流程B")
            // Mirrors TaskEngine onState start for an MCP automation: new instance invalidates A's token.
            hold.invalidateTerminalTokens()
        }
        val prePublished = AutomationFinalizeCoordinator.PrePublished(
            owned = true,
            token = tokenA,
            voiceLines = listOf(dev.droidcue.app.data.VoiceLine("A-line", "instruction")),
            dismissedAtPublish = false,
        )
        finalizer.finish(
            run = terminalRun("rA", TaskStatus.NEEDS_USER, finishedAt = 50L),
            workflow = workflow,
            instruction = "流程A",
            source = TaskSource.AUTOMATION,
            clientName = null,
            sessionId = null,
            initialRecord = initialA,
            runVoiceLines = emptyList(),
            prePublished = prePublished,
        )
        assertEquals(1, saves)
        assertEquals("rB", current?.id)
        assertEquals("rB", record?.id)
        assertEquals("rB", binding.activeTaskId())
        assertTrue(binding.appendExtra("rB", "B-append"))
        assertFalse("old A token must not install hold after B started", hold.isPaused())
    }

    // ------------------------------------------------------------------
    // H5-01: sparse true-black evidence is interior-only
    // ------------------------------------------------------------------

    @Test
    fun h501SparseTrueBlackRequiresInteriorHighBrightEvidence() {
        fun frame(
            edgeBright: Int,
            interiorBright: Int,
            interiorHighBright: Int,
            contentMax: Int,
            contentDark: Int = 1877,
            centerDark: Int = 910,
            contentSampled: Int = 1888,
            sampled: Int = 2048,
            nearBlack: Int = 2037,
            pureBlack: Int = 2037,
            contentPure: Int = 1877,
            centerPure: Int = 910,
        ) = CaptureFrameStats(
            width = 1080,
            height = 2400,
            sampledPixels = sampled,
            nearBlackPixels = nearBlack,
            centerSampledPixels = 920,
            centerNearBlackPixels = centerDark,
            maxChannelValue = 255,
            contentSampledPixels = contentSampled,
            contentNearBlackPixels = contentDark,
            pureBlackPixels = pureBlack,
            contentPureBlackPixels = contentPure,
            centerPureBlackPixels = centerPure,
            contentEdgeBrightPixels = edgeBright,
            contentInteriorBrightPixels = interiorBright,
            contentInteriorHighBrightPixels = interiorHighBright,
            contentMaxChannelValue = contentMax,
        )
        // Exact report counterexample: content 1888/1877, center 920/910, interior 10 bright
        // pixels maxChannel=9, one edge pixel maxChannel=255 -> must be SUSPICIOUS with or without
        // the edge white pixel, and even if a stale stat lifted contentMaxChannel.
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(frame(edgeBright = 1, interiorBright = 10, interiorHighBright = 0, contentMax = 9), treeNonEmpty = true),
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(frame(edgeBright = 0, interiorBright = 10, interiorHighBright = 0, contentMax = 9), treeNonEmpty = true),
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(frame(edgeBright = 1, interiorBright = 10, interiorHighBright = 0, contentMax = 255), treeNonEmpty = true),
        )
        // Real dark-theme positive: interior high-bright text/icon samples and interior max >= 180.
        assertEquals(
            ScreenshotSuccessKind.ALLOWED,
            ScreenshotPolicy.classifySuccess(
                frame(edgeBright = 1, interiorBright = 12, interiorHighBright = 8, contentMax = 255, contentDark = 1876, contentPure = 1876),
                treeNonEmpty = true,
            ),
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(
                frame(edgeBright = 1, interiorBright = 12, interiorHighBright = 8, contentMax = 255, contentDark = 1876, contentPure = 1876),
                treeNonEmpty = false,
            ),
        )
    }

    // ------------------------------------------------------------------
    // H5-06: chooser take-over state machine
    // ------------------------------------------------------------------

    @Test
    fun h506TakeOverRejectsMultiWindowVisibilityGraceAndWindowReadFailure() {
        // Counterexample 1: source still visible behind another app is NOT an identified chooser.
        val state = LiveTakeOverState(chooserOpenTimeoutMs = 2_500L)
        state.begin("com.example.source", now = 0L, receiverCandidates = listOf("com.example.receiver"))
        assertTrue(state.observe("com.example.other", listOf("com.example.source", "com.example.other"), false, now = 100L, windowReadOk = true))
        assertFalse("source-visible suspicion must not count as seen chooser", state.hasSeenChooser())
        assertTrue("repeated identical multi-window observation must not release", state.observe("com.example.other", listOf("com.example.source", "com.example.other"), false, now = 200L, windowReadOk = true))
        assertTrue(state.active)
        assertTrue("non-candidate after grace must stay paused", state.observe("com.example.other", listOf("com.example.other"), false, now = 4_000L, windowReadOk = true))
        assertTrue(state.active)
        assertFalse("real candidate with clean window releases", state.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 4_001L, windowReadOk = true))
        assertFalse(state.active)

        // Counterexample 2: window read failure never updates chooser observation or releases.
        val readFail = LiveTakeOverState(chooserOpenTimeoutMs = 2_500L)
        readFail.begin("com.example.source", now = 0L, receiverCandidates = listOf("com.example.receiver"))
        assertTrue(readFail.observe("android", listOf("android"), false, now = 100L, windowReadOk = true))
        assertTrue(readFail.hasSeenChooser())
        assertTrue(readFail.observe("com.example.receiver", emptyList(), false, now = 200L, windowReadOk = false))
        assertTrue(readFail.active)
        assertTrue(readFail.observe("com.example.receiver", listOf("com.example.receiver", "com.example.source"), false, now = 300L, windowReadOk = true))
        assertTrue("multi-window temporary switch must not release", readFail.active)
        assertFalse(readFail.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 400L, windowReadOk = true))
        assertFalse(readFail.active)

        // Unknown source / no candidate evidence: grace alone never releases.
        val unknown = LiveTakeOverState(chooserOpenTimeoutMs = 2_500L)
        unknown.begin("unknown", now = 0L, receiverCandidates = emptyList())
        assertTrue(unknown.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 9_000L, windowReadOk = true))
        assertTrue(unknown.active)
        assertFalse(unknown.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 9_001L, windowReadOk = true, explicitRelease = true))

        // Identified chooser seen but no candidates: ordinary-looking package still cannot release.
        val noCandidate = LiveTakeOverState(chooserOpenTimeoutMs = 2_500L)
        noCandidate.beginFromBlock(LiveBlock("take_over", "chooser", "unknown"), now = 0L)
        assertTrue(noCandidate.observe("android", listOf("android"), true, now = 100L, windowReadOk = true))
        assertTrue(noCandidate.hasSeenChooser())
        assertTrue(noCandidate.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 200L, windowReadOk = true))
        // H5-06 corrected contract: returning to a known non-candidate source app is NOT an
        // automatic release exception; only a candidate receiver or explicit user release frees it.
        val baseReturn = LiveTakeOverState(chooserOpenTimeoutMs = 2_500L)
        baseReturn.begin("com.example.source", now = 0L, receiverCandidates = listOf("com.example.receiver"))
        assertTrue(baseReturn.observe("android", listOf("android"), true, now = 100L, windowReadOk = true))
        assertTrue(baseReturn.hasSeenChooser())
        assertTrue(
            "non-candidate source app must not auto-release after chooser",
            baseReturn.observe("com.example.source", listOf("com.example.source"), false, now = 200L, windowReadOk = true),
        )
        assertTrue(baseReturn.active)
        assertFalse(
            "explicit user release still works",
            baseReturn.observe("com.example.source", listOf("com.example.source"), false, now = 201L, windowReadOk = true, explicitRelease = true),
        )
        assertFalse(baseReturn.active)
    }

    // ------------------------------------------------------------------
    // M5-01: idempotency reuse queries status outside the store lock
    // ------------------------------------------------------------------

    @Test
    fun m501StatusQueryDuringReuseDoesNotBlockUnrelatedKey() {
        val persistence = InMemoryMcpIdempotencyPersistence()
        persistence.save(
            McpIdempotencyRecord(
                key = "existing", taskId = "t_old", createdAt = 0L, expiresAt = Long.MAX_VALUE / 2,
            )
        )
        val store = McpIdempotencyStore(clock = { 10L }, persistence = persistence)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reuseResult = AtomicReference<String?>()
        val t1 = Thread({
            reuseResult.set(
                store.runReserved<String>(
                    key = "existing",
                    submit = { error("existing key must not submit") },
                    taskIdOf = { "t_old" },
                    findStatus = {
                        entered.countDown()
                        if (!release.await(3, TimeUnit.SECONDS)) error("release timeout")
                        null
                    },
                    onReuse = { id, _ -> "reuse:$id" },
                    onUnavailable = { id -> "unavailable:$id" },
                )
            )
        }, "idem-reuse").apply { isDaemon = true; start() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val unrelated = AtomicReference<String?>()
        val t2 = Thread({
            unrelated.set(
                store.runReserved<String>(
                    key = "other",
                    submit = { preferred -> "submitted:$preferred" },
                    taskIdOf = { value -> value.substringAfter(':') },
                    findStatus = { null },
                    onReuse = { id, _ -> "reuse:$id" },
                    onUnavailable = { id -> "unavailable:$id" },
                )
            )
        }, "idem-other").apply { isDaemon = true; start() }
        t2.join(1_000)
        assertFalse("unrelated idempotency request must not block on another key's status query", t2.isAlive)
        assertTrue(unrelated.get()?.startsWith("submitted:") == true)
        release.countDown()
        t1.join(2_000)
        assertFalse(t1.isAlive)
        assertEquals("unavailable:t_old", reuseResult.get())
    }

    // ------------------------------------------------------------------
    // M5-04: confirmation install race revalidates stateVersion
    // ------------------------------------------------------------------

    @Test
    fun m504CancelledRequestNeverOverwritesConfirmationInstalledAfterPrecheck() = runBlocking {
        val manager = ConfirmationManager()
        val cancelled = AtomicBoolean(false)
        val hookEntered = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val firstHook = AtomicBoolean(true)
        manager.beforeInstallLockHook = {
            // First invocation belongs to request A (B is only started after A reaches the hook).
            if (firstHook.compareAndSet(true, false)) {
                hookEntered.countDown()
                if (!releaseA.await(3, TimeUnit.SECONDS)) error("release A timeout")
            }
        }
        val aResult = AtomicReference<ConfirmationChoice?>()
        val threadA = Thread({
            runBlocking {
                aResult.set(
                    manager.request(
                        confirmationRequest(taskId = "A"),
                        cancelCheck = { cancelled.get() },
                    )
                )
            }
        }, "confirm-A").apply { isDaemon = true; start() }
        assertTrue(hookEntered.await(2, TimeUnit.SECONDS))
        val bChoice = async(Dispatchers.Default) {
            manager.request(confirmationRequest(taskId = "B"))
        }
        waitUntil(2_000L) { manager.pending.value?.taskId == "B" }
        val bPending = manager.pending.value!!
        cancelled.set(true)
        releaseA.countDown()
        threadA.join(2_000)
        assertFalse(threadA.isAlive)
        assertEquals(ConfirmationChoice.CANCELLED, aResult.get())
        assertEquals("B must remain installed", bPending.instanceId, manager.pending.value?.instanceId)
        assertTrue(manager.approve(instanceId = bPending.instanceId))
        assertEquals(ConfirmationChoice.APPROVED, bChoice.await())
    }

    // ------------------------------------------------------------------
    // M5-05: colliding authorized literals bind by control target
    // ------------------------------------------------------------------

    @Test
    fun m505TextPlannerBindsCollidingLiteralsByTargetInBothDirections() {
        val instruction = "标题输入‘内容’，正文输入““内容””"
        val reversedSteps = """{"steps":[{"action":"type","text":"内容","target":"正文"},{"action":"type","text":"内容","target":"标题"}]}"""
        val plan = TextPlanner.parse(reversedSteps, instruction = instruction)
        assertNotNull(plan)
        assertFalse(plan!!.needsVision)
        assertEquals(listOf("正文", "标题"), plan.steps.map { it.target })
        assertEquals(listOf("“内容”", "内容"), plan.steps.map { it.text })

        val sameOrder = """{"steps":[{"action":"type","text":"内容","target":"标题"},{"action":"type","text":"内容","target":"正文"}]}"""
        val plan2 = TextPlanner.parse(sameOrder, instruction = instruction)
        assertNotNull(plan2)
        assertFalse(plan2!!.needsVision)
        assertEquals(listOf("内容", "“内容”"), plan2.steps.map { it.text })

        val swappedInstruction = "正文输入‘内容’，标题输入““内容””"
        val plan3 = TextPlanner.parse(sameOrder, instruction = swappedInstruction)
        assertNotNull(plan3)
        assertFalse(plan3!!.needsVision)
        assertEquals(listOf("“内容”", "内容"), plan3.steps.map { it.text })

        // Conflicting/unmappable model target cannot be blind-bound by position -> needsVision.
        val unmappable = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"内容","target":"备注"},{"action":"type","text":"内容","target":"标题"}]}""",
            instruction = instruction,
        )
        assertNotNull(unmappable)
        assertTrue(unmappable!!.needsVision)
        assertTrue(unmappable.steps.isEmpty())

        val duplicateTarget = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"内容","target":"标题"},{"action":"type","text":"内容","target":"标题"}]}""",
            instruction = instruction,
        )
        assertNotNull(duplicateTarget)
        assertTrue(duplicateTarget!!.needsVision)
    }

    @Test
    fun m505UniqueLiteralCandidatesStillValidateTargetMappingAndReuse() {
        val instruction = "标题输入‘甲’，正文输入‘乙’"
        val correct = """{"steps":[{"action":"type","text":"甲","target":"标题"},{"action":"type","text":"乙","target":"正文"}]}"""
        val correctPlan = TextPlanner.parse(correct, instruction = instruction)
        assertNotNull(correctPlan)
        assertFalse(correctPlan!!.needsVision)
        assertEquals(listOf("标题", "正文"), correctPlan.steps.map { it.target })
        assertEquals(listOf("甲", "乙"), correctPlan.steps.map { it.text })

        // Different literals swapped to the wrong controls must not pass on a unique candidate.
        val swapped = """{"steps":[{"action":"type","text":"甲","target":"正文"},{"action":"type","text":"乙","target":"标题"}]}"""
        val swappedPlan = TextPlanner.parse(swapped, instruction = instruction)
        assertNotNull(swappedPlan)
        assertTrue("target/literal mapping conflict must fail closed", swappedPlan!!.needsVision)
        assertTrue(swappedPlan.steps.isEmpty())

        // Reverse instruction direction: the same model mapping remains valid; the swapped one fails.
        val reversedInstruction = "正文输入‘乙’，标题输入‘甲’"
        val reversedPlan = TextPlanner.parse(correct, instruction = reversedInstruction)
        assertNotNull(reversedPlan)
        assertFalse(reversedPlan!!.needsVision)
        assertEquals(listOf("甲", "乙"), reversedPlan.steps.map { it.text })
        val reversedSwapped = TextPlanner.parse(swapped, instruction = reversedInstruction)
        assertNotNull(reversedSwapped)
        assertTrue("reverse direction conflict must fail closed", reversedSwapped!!.needsVision)

        // Omitting targets while swapping step order conflicts with instruction order.
        val unorderedSwap = """{"steps":[{"action":"type","text":"乙"},{"action":"type","text":"甲"}]}"""
        val unorderedPlan = TextPlanner.parse(unorderedSwap, instruction = instruction)
        assertNotNull(unorderedPlan)
        assertTrue(unorderedPlan!!.needsVision)

        // Same literal for two controls: target mapping still binds both directions and blocks reuse.
        val sameLiteral = "标题输入‘甲’，正文输入‘甲’"
        val sameReversed = """{"steps":[{"action":"type","text":"甲","target":"正文"},{"action":"type","text":"甲","target":"标题"}]}"""
        val samePlan = TextPlanner.parse(sameReversed, instruction = sameLiteral)
        assertNotNull(samePlan)
        assertFalse(samePlan!!.needsVision)
        assertEquals(listOf("正文", "标题"), samePlan.steps.map { it.target })
        val duplicateSame = """{"steps":[{"action":"type","text":"甲","target":"标题"},{"action":"type","text":"甲","target":"标题"}]}"""
        val dupSamePlan = TextPlanner.parse(duplicateSame, instruction = sameLiteral)
        assertNotNull(dupSamePlan)
        assertTrue(dupSamePlan!!.needsVision)

        // Single unique literal consumed twice is rejected.
        val duplicateUnique = """{"steps":[{"action":"type","text":"甲","target":"标题"},{"action":"type","text":"甲","target":"正文"}]}"""
        val dupUniquePlan = TextPlanner.parse(duplicateUnique, instruction = instruction)
        assertNotNull(dupUniquePlan)
        assertTrue(dupUniquePlan!!.needsVision)
    }

    // ------------------------------------------------------------------
    // H5-03/M5-02: queue STARTING state participates in capacity/FIFO
    // ------------------------------------------------------------------

    @Test
    fun m502StartingHeadCountsForCapacityFifoAndCancel() {
        val queue = McpTaskQueue()
        val a = QueuedMcpTask(id = "A", instruction = "a", submittedAt = 1L)
        val b = QueuedMcpTask(id = "B", instruction = "b", submittedAt = 2L)
        assertNotNull(queue.enqueue(a, limit = 2))
        assertNotNull(queue.enqueue(b, limit = 2))
        val first = queue.takeNextForStart { true }!!
        assertEquals("A", first.id)
        assertEquals(2, queue.size())
        val startingState = queue.stateFor("A") as McpQueueState.Queued
        assertTrue(startingState.starting)
        assertEquals(1, startingState.position)
        // L6-01: waiting queue positions include the STARTING occupancy offset.
        val waitingB = queue.stateFor("B") as McpQueueState.Queued
        assertFalse(waitingB.starting)
        assertEquals(2, waitingB.position)
        assertNull("STARTING head still occupies capacity", queue.enqueue(QueuedMcpTask(id = "C", instruction = "c", submittedAt = 3L), limit = 2))
        assertFalse(queue.completeStart(first, McpQueueStart.Busy("busy")))
        assertEquals(2, queue.size())
        assertEquals(listOf("A", "B"), queue.snapshot().map { it.id })

        val second = queue.takeNextForStart { true }!!
        assertEquals("A", second.id)
        assertTrue(queue.cancelQueued("A", "mcp_stop", "cancelled"))
        assertFalse(queue.tryCommitStart("A"))
        assertFalse(queue.completeStart(second, McpQueueStart.Started("A")))
        val terminal = queue.stateFor("A") as McpQueueState.Terminal
        assertEquals(QueuedMcpTaskOutcome.CANCELLED, terminal.terminal.outcome)
        assertEquals("B", queue.head()?.id)
        assertEquals(1, queue.size())
    }

    @Test
    fun h506CleanSingleWindowRequiresNonEmptyListContainingForeground() {
        val state = LiveTakeOverState(chooserOpenTimeoutMs = 2_500L)
        state.begin("com.example.source", now = 0L, receiverCandidates = listOf("com.example.receiver"))
        assertTrue(state.observe("android", listOf("android"), true, now = 100L, windowReadOk = true))
        assertTrue(state.hasSeenChooser())
        // Non-empty read-ok list that does not contain the foreground package is not a clean release.
        assertTrue(state.observe("com.example.receiver", listOf("com.example.other"), true, now = 200L, windowReadOk = true))
        assertTrue(state.active)
        // Empty list with readOk=true is never treated as exclusive foreground evidence.
        assertTrue(state.observe("com.example.receiver", emptyList(), false, now = 300L, windowReadOk = true))
        assertTrue(state.active)
        // Extra non-system window keeps multi-window ambiguity paused.
        assertTrue(
            state.observe(
                "com.example.receiver",
                listOf("com.example.receiver", "com.example.other"),
                false, now = 400L, windowReadOk = true,
            ),
        )
        assertTrue(state.active)
        // Valid complete single-window candidate releases.
        assertFalse(state.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 500L, windowReadOk = true))
        assertFalse(state.active)
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() >= deadline) error("condition timeout after ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }
}
