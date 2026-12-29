package dev.droidcue.app

import android.graphics.Rect
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureFrameStats
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.LiveFrameSafetyState
import dev.droidcue.app.accessibility.ScreenshotPolicy
import dev.droidcue.app.accessibility.ScreenshotSuccessKind
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.ExternalToolOutcome
import dev.droidcue.app.agent.FastCommandKind
import dev.droidcue.app.agent.FastCommands
import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.agent.PlanAction
import dev.droidcue.app.agent.TextPlanner
import dev.droidcue.app.agent.WorkflowAiRepairRunner
import dev.droidcue.app.agent.WorkflowRepairCallbacks
import dev.droidcue.app.agent.WorkflowRepairOutcome
import dev.droidcue.app.agent.WorkflowRepairRequest
import dev.droidcue.app.agent.WorkflowRepairVerification
import dev.droidcue.app.agent.blockedAgentOutcome
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.data.Selector
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.ElementActionPolicy
import dev.droidcue.app.execution.ForegroundRestorePolicy
import dev.droidcue.app.execution.NavigationDispatchCoordinator
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.perception.OcrDeadlineGate
import dev.droidcue.app.perception.RecognizedText
import dev.droidcue.app.perception.SnapshotOcrEnricher
import dev.droidcue.app.perception.TextRecognizer
import dev.droidcue.app.realtime.LiveActionExecutor
import dev.droidcue.app.realtime.LiveBatchTracker
import dev.droidcue.app.realtime.LiveExecutionResult
import dev.droidcue.app.realtime.LiveFrameGuard
import dev.droidcue.app.realtime.LiveLog
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveToolBridge
import dev.droidcue.app.realtime.LiveToolContext
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.realtime.toLiveExecutionResult
import dev.droidcue.app.safety.LiveBlock
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.InMemoryMcpTaskAliasStore
import dev.droidcue.app.task.McpTaskIdentityPolicy
import dev.droidcue.app.task.McpTaskQueue
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.QueuedMcpTask
import dev.droidcue.app.task.TaskAttentionHoldGate
import dev.droidcue.app.task.TaskInstanceBinding
import dev.droidcue.app.workflow.WorkflowFallbackResolution
import dev.droidcue.app.workflow.WorkflowFallbackSession
import dev.droidcue.app.workflow.WorkflowFallbackState
import dev.droidcue.app.workflow.WorkflowFallbackPolicy
import dev.droidcue.app.workflow.WorkflowStartAdmission
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ReviewRound8RegressionTest {
    private val t0 = 1_000_000L

    private fun frameStats(
        sampled: Int,
        dark: Int,
        centerSampled: Int = 500,
        centerDark: Int = 0,
        contentSampled: Int = 0,
        contentDark: Int = 0,
        maxChannel: Int = 255,
    ) = CaptureFrameStats(
        width = 1080,
        height = 2400,
        sampledPixels = sampled,
        nearBlackPixels = dark,
        centerSampledPixels = centerSampled,
        centerNearBlackPixels = centerDark,
        maxChannelValue = maxChannel,
        contentSampledPixels = contentSampled,
        contentNearBlackPixels = contentDark,
    )

    // ------------------------------------------------------------------
    // H-01
    // ------------------------------------------------------------------

    @Test
    fun h01ScreenshotCenterRatioRejectsSecureBlackoutWhileNormalDarkThemeStaysAllowed() {
        // Center has 1 bright sample (499/500) with 93% dark screen -> not allowed.
        val oneBrightCenter = frameStats(1000, 930, 500, 499)
        assertEquals(ScreenshotSuccessKind.SUSPICIOUS, ScreenshotPolicy.classifySuccess(oneBrightCenter, true))
        // Multiple bright center samples (480/500 = 96%) still near-all-black center -> not allowed.
        val severalBrightCenter = frameStats(1000, 930, 500, 480)
        assertEquals(ScreenshotSuccessKind.SUSPICIOUS, ScreenshotPolicy.classifySuccess(severalBrightCenter, true))
        // 89-93% dark whole frame + near-all-black center -> never ALLOWED.
        listOf(890, 900, 910, 920, 930).forEach { dark ->
            assertEquals(
                "dark=$dark",
                ScreenshotSuccessKind.SUSPICIOUS,
                ScreenshotPolicy.classifySuccess(frameStats(1000, dark, 500, 500), treeNonEmpty = true),
            )
            assertEquals(
                "dark=$dark center=499",
                ScreenshotSuccessKind.SUSPICIOUS,
                ScreenshotPolicy.classifySuccess(frameStats(1000, dark, 500, 499), treeNonEmpty = false),
            )
        }
        // Content-area stats excluding system bars can be darker than whole frame (bright status bar).
        val statusBarBright = frameStats(
            1000, 890, centerSampled = 500, centerDark = 500,
            contentSampled = 900, contentDark = 900,
        )
        assertEquals(ScreenshotSuccessKind.SUSPICIOUS, ScreenshotPolicy.classifySuccess(statusBarBright, true))
        // Multi-window blacked-out secure window beside a normal one.
        val multiWindow = frameStats(1000, 700, 500, 460) // center 92%, whole 70%
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(multiWindow, treeNonEmpty = true, multiWindow = true),
        )
        assertEquals(
            ScreenshotSuccessKind.ALLOWED,
            ScreenshotPolicy.classifySuccess(multiWindow, treeNonEmpty = true, multiWindow = false),
        )
        // Normal dark theme with white text/icons stays ALLOWED.
        val darkTheme = frameStats(1000, 820, 500, 350, maxChannel = 255)
        assertEquals(ScreenshotSuccessKind.ALLOWED, ScreenshotPolicy.classifySuccess(darkTheme, true))
        val sparseDarkTheme = frameStats(1000, 900, 500, 420, maxChannel = 255)
        assertEquals(ScreenshotSuccessKind.ALLOWED, ScreenshotPolicy.classifySuccess(sparseDarkTheme, true))
        // Every non-ALLOWED state still fails coordinate gesture gates.
        assertEquals(
            SecureScreenState.UNPROBED,
            ScreenshotPolicy.secureStateForSuccess(oneBrightCenter, true),
        )
        assertEquals(
            SecureScreenState.UNPROBED,
            ScreenshotPolicy.secureStateForSuccess(multiWindow, true, multiWindow = true),
        )
        listOf(
            ScreenshotPolicy.secureStateForSuccess(oneBrightCenter, true),
            ScreenshotPolicy.secureStateForSuccess(null, true),
            SecureScreenState.SECURE_BLOCKED,
        ).forEach { state ->
            assertFalse(ElementActionPolicy.allowGestureFallback(state, false, true))
        }
        // Screenshot wait is clipped to the absolute deadline.
        assertEquals(2500L, ScreenshotPolicy.screenshotWaitMs(null, nowElapsedMs = 100L))
        assertEquals(40L, ScreenshotPolicy.screenshotWaitMs(deadlineElapsedMs = 1040L, nowElapsedMs = 1000L))
        assertEquals(0L, ScreenshotPolicy.screenshotWaitMs(deadlineElapsedMs = 1000L, nowElapsedMs = 1000L))
    }

    // ------------------------------------------------------------------
    // H-02
    // ------------------------------------------------------------------

    @Test
    fun h02DeadlineSourceRacePrefersOuterTaskTimeoutOverAiRepairDeadline() {
        val resolved = WorkflowFallbackPolicy.resolveDeadlineOutcome(
            nowElapsedMs = 5_000L,
            taskDeadlineElapsedMs = 5_000L,
            taskTimeoutMessage = "任务超过 5 秒上限，已停止。",
            blockDeadlineElapsedMs = null,
            blockTimeoutCode = "repeat_timeout",
            blockTimeoutMessage = "重复块超时",
            repairDeadlineElapsedMs = 5_000L,
            repairTimeoutMessage = "AI 修复超过剩余时长上限，已停止",
        )
        assertEquals("timeout", resolved?.code)
        assertEquals("任务超过 5 秒上限，已停止。", resolved?.message)
        assertNull(
            WorkflowFallbackPolicy.resolveDeadlineOutcome(
                nowElapsedMs = 4_999L,
                taskDeadlineElapsedMs = 5_000L,
                taskTimeoutMessage = "任务超时",
                blockDeadlineElapsedMs = null,
                blockTimeoutCode = "repeat_timeout",
                blockTimeoutMessage = "重复块超时",
                repairDeadlineElapsedMs = 5_000L,
                repairTimeoutMessage = "AI 修复超时",
            ),
        )
        // Repair's own shorter deadline remains ai_repair_timeout.
        assertEquals(
            "ai_repair_timeout",
            WorkflowFallbackPolicy.resolveDeadlineOutcome(
                nowElapsedMs = 120_000L,
                taskDeadlineElapsedMs = 300_000L,
                taskTimeoutMessage = "任务超时",
                blockDeadlineElapsedMs = null,
                blockTimeoutCode = "repeat_timeout",
                blockTimeoutMessage = "重复块超时",
                repairDeadlineElapsedMs = 120_000L,
                repairTimeoutMessage = "AI 修复超时",
            )?.code,
        )
        // Earliest block deadline wins over later task/repair deadlines.
        assertEquals(
            "repeat_timeout",
            WorkflowFallbackPolicy.resolveDeadlineOutcome(
                nowElapsedMs = 1_000L,
                taskDeadlineElapsedMs = 5_000L,
                taskTimeoutMessage = "任务超时",
                blockDeadlineElapsedMs = 1_000L,
                blockTimeoutCode = "repeat_timeout",
                blockTimeoutMessage = "重复块超时",
                repairDeadlineElapsedMs = 5_000L,
                repairTimeoutMessage = "AI 修复超时",
            )?.code,
        )
    }

    @Test
    fun h02FallbackSessionUsesEarliestDeadlineSourceAtEndOfRepair() = runBlocking {
        class AdvancingRunner(
            private val advanceTo: Long,
            private val outcome: WorkflowRepairOutcome,
            private val setNow: (Long) -> Unit,
        ) : WorkflowAiRepairRunner {
            var calls = 0
            override suspend fun repair(
                request: WorkflowRepairRequest,
                callbacks: WorkflowRepairCallbacks,
            ): WorkflowRepairOutcome {
                calls++
                setNow(advanceTo)
                return outcome
            }
        }
        val step = WorkflowStep(type = "tap", label = "点击设置", target = Selector(text = "设置"))
        val workflow = WorkflowDefinition(
            id = "wf",
            name = "wf",
            steps = listOf(step),
            policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 120_000L),
        )
        fun session(now: () -> Long, runner: WorkflowAiRepairRunner, records: MutableList<dev.droidcue.app.data.TaskStepData>) =
            WorkflowFallbackSession(
                runner = runner,
                state = WorkflowFallbackState(),
                recordStep = { records += it },
                updateProgress = {},
                audit = { _, _, _, _, _ -> },
                isCancelled = { false },
                awaitConfirmation = { ConfirmationChoice.APPROVED },
                verify = { _, _, _, _, _, _ -> WorkflowRepairVerification(true, "ok") },
                clock = now,
            )

        // Race A: MCP task budget 1000ms ties with repair deadline at t=1000; repair ends repaired
        // but total budget is exhausted -> terminal code must be timeout, not ai_repair_timeout.
        var nowA = 0L
        val recordsA = mutableListOf<dev.droidcue.app.data.TaskStepData>()
        val runnerA = AdvancingRunner(1_000L, WorkflowRepairOutcome.Repaired("done", "ok", 1)) { nowA = it }
        val resA = session({ nowA }, runnerA, recordsA).handleFailure(
            workflow = workflow,
            step = step,
            path = "1",
            failureCode = "element_not_found",
            failureMessage = "缺失",
            elapsedMs = 200,
            deviceLocked = false,
            autoUnlockFlow = false,
            deadlineElapsedMs = 1_000L,
            deadlineResolver = { at ->
                WorkflowFallbackPolicy.resolveDeadlineOutcome(
                    nowElapsedMs = at,
                    taskDeadlineElapsedMs = 1_000L,
                    taskTimeoutMessage = "任务超过 1 秒上限，已停止。",
                    blockDeadlineElapsedMs = null,
                    blockTimeoutCode = "repeat_timeout",
                    blockTimeoutMessage = "重复块超时",
                    repairDeadlineElapsedMs = 1_000L,
                    repairTimeoutMessage = "AI 修复超过剩余时长上限，已停止",
                )
            },
        )
        assertEquals(1, runnerA.calls)
        val failedA = resA as WorkflowFallbackResolution.Failed
        assertEquals("timeout", failedA.code)
        assertEquals("timeout", recordsA.last().postcheck?.let { if (it.contains("timeout")) "timeout" else it })
        assertTrue(recordsA.last().error!!.contains("timeout"))

        // Race B: repair's own deadline 1000ms is earlier than task budget 5000ms -> ai_repair_timeout.
        var nowB = 0L
        val recordsB = mutableListOf<dev.droidcue.app.data.TaskStepData>()
        val runnerB = AdvancingRunner(1_000L, WorkflowRepairOutcome.Repaired("done", "ok", 1)) { nowB = it }
        val resB = session({ nowB }, runnerB, recordsB).handleFailure(
            workflow = workflow,
            step = step,
            path = "1",
            failureCode = "element_not_found",
            failureMessage = "缺失",
            elapsedMs = 0,
            deviceLocked = false,
            autoUnlockFlow = false,
            deadlineElapsedMs = 1_000L,
            deadlineResolver = { at ->
                WorkflowFallbackPolicy.resolveDeadlineOutcome(
                    nowElapsedMs = at,
                    taskDeadlineElapsedMs = 5_000L,
                    taskTimeoutMessage = "任务超过 5 秒上限，已停止。",
                    blockDeadlineElapsedMs = null,
                    blockTimeoutCode = "repeat_timeout",
                    blockTimeoutMessage = "重复块超时",
                    repairDeadlineElapsedMs = 1_000L,
                    repairTimeoutMessage = "AI 修复超过剩余时长上限，已停止",
                )
            },
        )
        val failedB = resB as WorkflowFallbackResolution.Failed
        assertEquals("ai_repair_timeout", failedB.code)

        // Race C: trigger-time expiry already at task budget -> no model call, timeout.
        var nowC = 1_000L
        val recordsC = mutableListOf<dev.droidcue.app.data.TaskStepData>()
        val runnerC = AdvancingRunner(1_000L, WorkflowRepairOutcome.Repaired("done", "ok", 1)) { nowC = it }
        val resC = session({ nowC }, runnerC, recordsC).handleFailure(
            workflow = workflow,
            step = step,
            path = "1",
            failureCode = "element_not_found",
            failureMessage = "缺失",
            elapsedMs = 1_000,
            deviceLocked = false,
            autoUnlockFlow = false,
            deadlineElapsedMs = 1_000L,
            deadlineResolver = { at ->
                WorkflowFallbackPolicy.resolveDeadlineOutcome(
                    nowElapsedMs = at,
                    taskDeadlineElapsedMs = 1_000L,
                    taskTimeoutMessage = "任务超过 1 秒上限，已停止。",
                    blockDeadlineElapsedMs = null,
                    blockTimeoutCode = "repeat_timeout",
                    blockTimeoutMessage = "重复块超时",
                    repairDeadlineElapsedMs = 1_000L,
                    repairTimeoutMessage = "AI 修复超时",
                )
            },
        )
        assertEquals(0, runnerC.calls)
        assertEquals("timeout", (resC as WorkflowFallbackResolution.Failed).code)
    }

    @Test
    fun h02OcrDeadlineGateAndEnricherNeverContinueAfterDeadline() = runBlocking {
        var now = 0L
        val gate = OcrDeadlineGate { now }
        val mutex = Mutex()
        var blockCalled = 0
        // Pre-expired: block never runs.
        now = 100L
        assertNull(gate.withDeadline(100L, mutex) { blockCalled++; "x" })
        assertEquals(0, blockCalled)
        // Expires during inference: late result discarded.
        now = 0L
        assertNull(gate.withDeadline(50L, mutex) {
            blockCalled++
            now = 60L
            "late"
        })
        assertEquals(1, blockCalled)
        // Mutex wait is clipped to the remaining deadline.
        now = 0L
        mutex.lock()
        var waitBlockCalled = 0
        val started = System.nanoTime()
        val timedOut = gate.withDeadline(40L, mutex) {
            waitBlockCalled++
            "never"
        }
        val waitedMs = (System.nanoTime() - started) / 1_000_000L
        mutex.unlock()
        assertNull(timedOut)
        assertEquals(0, waitBlockCalled)
        assertTrue("mutex wait must be clipped, waited=$waitedMs", waitedMs < 400L)
        // Normal in-budget run returns the value.
        now = 0L
        assertEquals("ok", gate.withDeadline(1_000L, mutex) { "ok" })

        // SnapshotOcrEnricher: deadline is forwarded to recognizer and late OCR is discarded.
        val screenshot = Base64.getEncoder().encodeToString(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        var clock = 0L
        var calls = 0
        var lastDeadline: Long? = null
        var advanceOnRecognize = 0L
        val recognizer = object : TextRecognizer {
            override val available = true
            override suspend fun recognize(
                imageJpeg: ByteArray,
                width: Int,
                height: Int,
                deadlineElapsedMs: Long?,
            ): List<RecognizedText> {
                calls++
                lastDeadline = deadlineElapsedMs
                clock += advanceOnRecognize
                return listOf(RecognizedText("设置", 1, 1, 10, 10, 0.9f))
            }
        }
        val fakeRect: (Int, Int, Int, Int) -> Rect = { l, t, r, b ->
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = unsafeField.get(null)
            val rect = unsafeClass.getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, Rect::class.java) as Rect
            rect.left = l; rect.top = t; rect.right = r; rect.bottom = b
            rect
        }
        val enricher = SnapshotOcrEnricher(recognizer, { true }, { true }, fakeRect, { clock })
        val snapshot = UiSnapshot(
            id = "A1",
            packageName = "dev.test",
            windowPackages = listOf("dev.test"),
            width = 1080,
            height = 2400,
            rotation = 0,
            timestamp = 1L,
            elements = emptyList(),
            pageText = "",
            fingerprint = "fp",
            busy = false,
            hasSensitiveField = false,
            screenshotBase64 = screenshot,
            screenshotWidth = 460,
            screenshotHeight = 1024,
            secureBlocked = false,
        )
        // Already expired: recognizer never called.
        clock = 100L
        val skipped = enricher.enrich(snapshot, force = true, deadlineElapsedMs = 100L)
        assertFalse(skipped.ocrApplied)
        assertEquals(0, calls)
        // Expires during inference: result is discarded, original snapshot returned.
        clock = 0L
        advanceOnRecognize = 80L
        val late = enricher.enrich(snapshot, force = true, deadlineElapsedMs = 50L)
        assertFalse(late.ocrApplied)
        assertTrue(late.elements.isEmpty())
        assertEquals(1, calls)
        assertEquals(50L, lastDeadline)
        // In-budget OCR still fuses.
        clock = 0L
        advanceOnRecognize = 10L
        val fresh = enricher.enrich(snapshot, force = true, deadlineElapsedMs = 50L)
        assertTrue(fresh.ocrApplied)
        assertTrue(fresh.elements.any { it.source == "ocr" })
    }

    // ------------------------------------------------------------------
    // H-03
    // ------------------------------------------------------------------

    @Test
    fun h03WorkflowAcquiresLockThenRejectsStaleMcpAdmissionAfterTakeoverInterleaving() {
        val gate = ExecutionGate()
        val hold = AtomicBoolean(false)
        val blocker = AtomicReference<String?>(null)
        val pausedAfterPrecheck = CountDownLatch(1)
        val taskBFinished = CountDownLatch(1)
        val result = AtomicReference<WorkflowStartAdmission.Result?>()
        val worker = Thread {
            if (!hold.get()) {
                pausedAfterPrecheck.countDown()
                if (!taskBFinished.await(5, TimeUnit.SECONDS)) return@Thread
                result.set(
                    WorkflowStartAdmission.acquireAndAdmit(gate, "run:rA") {
                        if (hold.get()) blocker.get() else null
                    },
                )
            }
        }
        worker.start()
        assertTrue(pausedAfterPrecheck.await(5, TimeUnit.SECONDS))
        // Task B wins the lock, enters NEEDS_USER / takeover and releases the lock.
        assertTrue(gate.tryAcquire("task:B"))
        hold.set(true)
        blocker.set("t_B")
        gate.release("task:B")
        taskBFinished.countDown()
        worker.join(5_000)
        val outcome = result.get()
        assertTrue(outcome is WorkflowStartAdmission.Result.Busy)
        assertEquals("t_B", (outcome as WorkflowStartAdmission.Result.Busy).blocker)
        assertFalse("runner must release its own lock on admission failure", gate.isHeld())

        // Normal App automation (no admission callback) still acquires cleanly.
        val normal = WorkflowStartAdmission.acquireAndAdmit(gate, "run:rNormal", null)
        assertTrue(normal is WorkflowStartAdmission.Result.Acquired)
        assertEquals("run:rNormal", gate.owner)
        gate.release("run:rNormal")
        // Immediate admission block also rolls back the lock.
        val blocked = WorkflowStartAdmission.acquireAndAdmit(gate, "run:rBlocked") { "t_hold" }
        assertTrue(blocked is WorkflowStartAdmission.Result.Busy)
        assertEquals("t_hold", (blocked as WorkflowStartAdmission.Result.Busy).blocker)
        assertFalse(gate.isHeld())
    }

    // ------------------------------------------------------------------
    // N-H01
    // ------------------------------------------------------------------

    @Test
    fun nh01NavigationDispatchRechecksDeadlineAndCancellationAfterIntentConstructionForAllThreePaths() {
        var now = 0L
        val deadline = 1_000L
        val guard = ActionDispatchGuard(
            isBudgetExpired = { now >= deadline },
            deadlineElapsedMs = deadline,
            budgetMaxDurationMs = 5_000L,
        )
        var appStarts = 0
        var urlStarts = 0
        var chooserStarts = 0
        var lastChooserSource: String? = null
        fun coordinator(
            resolverDelayMs: Long,
            receivers: List<String>,
            buildDelayMs: Long = 0L,
            onBuild: () -> Unit = {},
            guardCheck: (() -> ActionResult?)? = null,
            sourcePackage: String = "com.example.origin",
            activeGuard: ActionDispatchGuard = guard,
        ) = NavigationDispatchCoordinator<String>(
            clock = { now },
            resolveAppIntent = {
                onBuild()
                now += resolverDelayMs + buildDelayMs
                "app-intent"
            },
            resolveReceivers = {
                now += resolverDelayMs
                receivers
            },
            buildUrlIntent = { _, pkg ->
                onBuild()
                now += buildDelayMs
                "url:$pkg"
            },
            buildChooserIntent = { _, safe ->
                onBuild()
                now += buildDelayMs
                "chooser:${safe.joinToString(",")}"
            },
            startIntent = { intent ->
                when {
                    intent.startsWith("app") -> appStarts++
                    intent.startsWith("url") -> urlStarts++
                    intent.startsWith("chooser") -> chooserStarts++
                }
                null
            },
            guardCheck = guardCheck,
            takeOverSourcePackage = { sourcePackage },
            budgetMaxDurationMs = activeGuard.budgetMaxDurationMs,
        )
        // ---- Resolution crosses deadline -> no startActivity on all three paths.
        now = 0L
        val appLate = coordinator(resolverDelayMs = 1_200L, receivers = emptyList()).launchApp("com.example.app", guard)
        assertTrue(appLate is ActionResult.Failure)
        assertTrue((appLate as ActionResult.Failure).cancelled)
        assertEquals(0, appStarts)
        now = 0L
        val urlLate = coordinator(1_200L, listOf("com.example.browser"))
            .openUrl("https://example.com/page", guard)
        assertTrue(urlLate is ActionResult.Failure)
        assertTrue((urlLate as ActionResult.Failure).cancelled)
        assertEquals(0, urlStarts)
        now = 0L
        val chooserLate = coordinator(1_200L, listOf("com.example.a", "com.example.b"))
            .openUrl("https://example.com/page", guard)
        assertTrue(chooserLate is ActionResult.Failure)
        assertTrue((chooserLate as ActionResult.Failure).cancelled)
        assertEquals(0, chooserStarts)

        // ---- Intent/extras construction crosses deadline AFTER the last resolution check ->
        // the final guard catches it and never calls startActivity (N-H01 residual).
        now = 0L
        val appBuildLate = coordinator(100L, emptyList(), buildDelayMs = 950L)
            .launchApp("com.example.app", guard)
        assertTrue(appBuildLate is ActionResult.Failure)
        assertTrue((appBuildLate as ActionResult.Failure).cancelled)
        assertEquals(0, appStarts)
        now = 0L
        val urlBuildLate = coordinator(100L, listOf("com.example.browser"), buildDelayMs = 950L)
            .openUrl("https://example.com/page", guard)
        assertTrue(urlBuildLate is ActionResult.Failure)
        assertTrue((urlBuildLate as ActionResult.Failure).cancelled)
        assertEquals(0, urlStarts)
        now = 0L
        val chooserBuildLate = coordinator(100L, listOf("com.example.a", "com.example.b"), buildDelayMs = 950L)
            .openUrl("https://example.com/page", guard)
        assertTrue(chooserBuildLate is ActionResult.Failure)
        assertTrue((chooserBuildLate as ActionResult.Failure).cancelled)
        assertEquals(0, chooserStarts)

        // ---- Cancellation during Intent/chooser construction -> final guard rejects all paths.
        var cancelled = false
        val cancelGuard = ActionDispatchGuard(isCancelled = { cancelled })
        now = 0L
        val appCancelled = coordinator(
            resolverDelayMs = 10L, receivers = emptyList(),
            onBuild = { cancelled = true }, activeGuard = cancelGuard,
        ).launchApp("com.example.app", cancelGuard)
        assertTrue(appCancelled is ActionResult.Failure)
        assertTrue((appCancelled as ActionResult.Failure).cancelled)
        assertEquals(0, appStarts)
        now = 0L
        cancelled = false
        val urlCancelled = coordinator(
            resolverDelayMs = 10L, receivers = listOf("com.example.browser"),
            onBuild = { cancelled = true }, activeGuard = cancelGuard,
        ).openUrl("https://example.com/page", cancelGuard)
        assertTrue(urlCancelled is ActionResult.Failure)
        assertTrue((urlCancelled as ActionResult.Failure).cancelled)
        assertEquals(0, urlStarts)
        now = 0L
        cancelled = false
        val chooserCancelled = coordinator(
            resolverDelayMs = 10L, receivers = listOf("com.example.a", "com.example.b"),
            onBuild = { cancelled = true }, activeGuard = cancelGuard,
        ).openUrl("https://example.com/page", cancelGuard)
        assertTrue(chooserCancelled is ActionResult.Failure)
        assertTrue((chooserCancelled as ActionResult.Failure).cancelled)
        assertEquals(0, chooserStarts)

        // ---- Complete pre-dispatch guard (protected/sensitive/scene) is re-run after chooser
        // construction; a blocked result prevents startActivity.
        var guardChecks = 0
        now = 0L
        val chooserBlocked = coordinator(
            resolverDelayMs = 10L,
            receivers = listOf("com.example.a", "com.example.b"),
            buildDelayMs = 10L,
            guardCheck = {
                guardChecks++
                ActionResult.Blocked("com.tencent.mm", "protected_app", "微信硬保护")
            },
        ).openUrl("https://example.com/page", guard)
        assertTrue(chooserBlocked is ActionResult.Blocked)
        assertEquals("com.tencent.mm", (chooserBlocked as ActionResult.Blocked).packageName)
        assertEquals(0, chooserStarts)
        // guardCheck runs for resolution-ok path even when build itself is immediate (and repeated
        // in-budget dispatch would still be exactly once).
        assertTrue(guardChecks >= 1)

        // ---- In-budget paths still dispatch exactly once; chooser freezes source package.
        now = 0L
        val appOk = coordinator(100L, emptyList()).launchApp("com.example.app", guard)
        assertTrue(appOk is ActionResult.Success)
        assertEquals(1, appStarts)
        now = 0L
        val urlOk = coordinator(100L, listOf("com.example.browser"))
            .openUrl("https://example.com/page", guard)
        assertTrue(urlOk is ActionResult.Success)
        assertEquals(1, urlStarts)
        now = 0L
        val chooserOk = coordinator(
            100L, listOf("com.example.a", "com.example.b"), sourcePackage = "com.example.origin",
        ).openUrl("https://example.com/page", guard)
        assertTrue(chooserOk is ActionResult.TakeOver)
        assertEquals("com.example.origin", (chooserOk as ActionResult.TakeOver).packageName)
        assertEquals(1, chooserStarts)
        now = 0L
        val chooserUnknown = coordinator(
            100L, listOf("com.example.a", "com.example.b"), sourcePackage = "",
        ).openUrl("https://example.com/page", guard)
        assertTrue(chooserUnknown is ActionResult.TakeOver)
        assertEquals(NavigationDispatchCoordinator.UNKNOWN_SOURCE_PACKAGE, (chooserUnknown as ActionResult.TakeOver).packageName)
        lastChooserSource = chooserUnknown.packageName
        assertEquals("unknown", lastChooserSource)
    }

    // ------------------------------------------------------------------
    // M-01
    // ------------------------------------------------------------------

    @Test
    fun m01ConfirmationManagerRecomputesAbsoluteDeadlineAtInstall() = runBlocking {
        var now = 0L
        val manager = ConfirmationManager { now }
        val request = ConfirmationRequest(
            title = "要删除吗？",
            targetApp = "设置",
            action = "删除",
            objectText = "文件",
            riskLabel = "删除",
            riskNote = "确认",
            timeoutMs = 60_000L,
            deadlineAtMs = 300L,
        )
        // Audit/progress delay of 250ms before install -> only 50ms remains, not a fresh 60s.
        now = 250L
        val started = System.nanoTime()
        val choice = manager.request(request)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(ConfirmationChoice.TIMEOUT, choice)
        assertTrue("must not wait the full relative timeout, elapsed=$elapsedMs", elapsedMs < 250L)
        assertNull(manager.pending.value)
        // Install with no remaining budget returns TIMEOUT immediately.
        now = 400L
        val startedExpired = System.nanoTime()
        assertEquals(ConfirmationChoice.TIMEOUT, manager.request(request))
        val expiredMs = (System.nanoTime() - startedExpired) / 1_000_000L
        assertTrue("expired request must not install/wait, elapsed=$expiredMs", expiredMs < 100L)
        assertNull(manager.pending.value)
        // Live requests keep relative timeout semantics (no deadlineAtMs).
        val liveRequest = request.copy(timeoutMs = 30L, deadlineAtMs = null)
        now = 0L
        val liveStarted = System.nanoTime()
        assertEquals(ConfirmationChoice.TIMEOUT, manager.request(liveRequest))
        val liveElapsed = (System.nanoTime() - liveStarted) / 1_000_000L
        assertTrue("live relative timeout still waits its own timeout, elapsed=$liveElapsed", liveElapsed >= 15L)
        // Foreground restore wait is clipped to the remaining budget.
        assertEquals(40L, ForegroundRestorePolicy.boundedWaitMs(40L))
        assertEquals(2500L, ForegroundRestorePolicy.boundedWaitMs(60_000L))
        assertEquals(1040L, ForegroundRestorePolicy.deadlineMs(nowMs = 1_000L, requestedMs = 2500L, budgetDeadlineMs = 1040L))
        assertEquals(3500L, ForegroundRestorePolicy.deadlineMs(nowMs = 1_000L, requestedMs = 2500L, budgetDeadlineMs = null))
    }

    // ------------------------------------------------------------------
    // M-03 / M-04 / N-M03
    // ------------------------------------------------------------------

    @Test
    fun m03CompoundInputAndQuotedLiteralTapTargetsShareTheSamePredicate() {
        // Quoted literal button name containing an action word stays a local literal tap.
        val literal = FastCommands.match("点击「填写」")
        assertEquals(FastCommandKind.TAP_TEXT, literal?.kind)
        assertEquals("填写", literal?.targetText)
        // Visual-target compound input must never degrade to the single vision tap shortcut.
        assertNull(FastCommands.match("点击右上角搜索框填入‘标准答案是8’"))
        assertNull(FastCommands.matchPlan("点击右上角搜索框填入‘标准答案是8’"))
        assertFalse(FastCommands.looksVisualTapOnly("点击右上角搜索框填入‘标准答案是8’"))
        assertTrue(FastCommands.looksVisualTapOnly("关闭右上角的叉"))
        assertFalse(FastCommands.looksVisualTapOnly("在右上角输入文字"))
        // Previously fixed cases do not regress.
        assertNull(FastCommands.match("点击输入框填入图中的答案"))
        listOf("点击截图", "点击答案解析", "点击设置", "点击WLAN").forEach { instruction ->
            assertEquals("literal tap must stay fast: $instruction", FastCommandKind.TAP_TEXT, FastCommands.match(instruction)?.kind)
            assertFalse(TextPlanner.requiresFullVisualLoop(instruction))
        }
        assertNull(FastCommands.match("点击输入框输入文字"))
    }

    @Test
    fun m04ReverseAuthorizationRequiresExplicitObjectFrontAndPreservesLiteralQuotes() {
        // 点击‘内容’输入‘你好’: only 你好 is an authorized input literal (内容 is a control target).
        assertEquals(setOf("你好"), TextPlanner.authorizedInputLiterals("点击‘内容’输入‘你好’"))
        // Explicit 把/将 object-front authorization remains supported.
        assertEquals(setOf("内容"), TextPlanner.authorizedInputLiterals("把‘内容’填入输入框"))
        assertEquals(setOf("你好"), TextPlanner.authorizedInputLiterals("将‘你好’输入到搜索框"))
        // Model returning the control name as input text is rejected as placeholder/needsVision.
        val rejected = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"内容"}]}""",
            instruction = "点击‘内容’输入‘你好’",
        )
        assertNotNull(rejected)
        assertTrue(rejected!!.needsVision)
        assertTrue(rejected.steps.isEmpty())
        // Model returning the authorized literal is accepted.
        val accepted = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"你好"}]}""",
            instruction = "点击‘内容’输入‘你好’",
        )
        assertNotNull(accepted)
        assertFalse(accepted!!.needsVision)
        assertEquals("你好", accepted.steps.single().text)

        // N-M03: authorized literal match rewrites the real TYPE parameter (no model-added quotes).
        val stripped = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"“内容”"}]}""",
            instruction = "输入‘内容’",
        )
        assertNotNull(stripped)
        assertFalse(stripped!!.needsVision)
        assertEquals(PlanAction.TYPE, stripped.steps.single().action)
        assertEquals("内容", stripped.steps.single().text)

        // User explicitly requested quotes as content: preserve the user's literal quotes.
        val nestedQuotes = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"“内容”"}]}""",
            instruction = "输入““内容””",
        )
        assertNotNull(nestedQuotes)
        assertFalse(nestedQuotes!!.needsVision)
        assertEquals("“内容”", nestedQuotes.steps.single().text)
        val nestedQuotesUnwrappedByModel = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"内容"}]}""",
            instruction = "输入““内容””",
        )
        assertNotNull(nestedQuotesUnwrappedByModel)
        assertFalse(nestedQuotesUnwrappedByModel!!.needsVision)
        assertEquals("“内容”", nestedQuotesUnwrappedByModel.steps.single().text)
        val asciiQuotes = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"内容"}]}""",
            instruction = "输入「\"内容\"」",
        )
        assertNotNull(asciiQuotes)
        assertFalse(asciiQuotes!!.needsVision)
        assertEquals("\"内容\"", asciiQuotes.steps.single().text)
    }

    // ------------------------------------------------------------------
    // M-07
    // ------------------------------------------------------------------

    private class NoopLiveExecutor : LiveActionExecutor {
        val calls = mutableListOf<Pair<RealtimeToolCall, LiveToolContext>>()
        override suspend fun execute(
            call: RealtimeToolCall,
            context: LiveToolContext,
            approvedByUser: Boolean,
        ): LiveExecutionResult {
            calls += call to context
            return LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
        }
    }

    @Test
    fun m07UnresolvedExplicitPackageNeverLeaksRawTextIntoAuditTarget() = runBlocking {
        val audits = mutableListOf<List<String>>()
        val logs = mutableListOf<String>()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = NoopLiveExecutor(),
            audit = { actionType, risk, decision, targetPackage ->
                audits += listOf(actionType, risk, decision, targetPackage)
                logs += LiveLog.auditLine(actionType, risk, decision, targetPackage)
            },
        )
        val outcome = bridge.handle(
            RealtimeToolCall(
                "c1",
                "launch_app",
                buildJsonObject { put("package", "com.tencent.mm.TOPSECRET") },
            ),
            LiveToolContext(settings = AppSettings(), snapshot = snapshot("com.example.screen")),
        )
        assertFalse(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, outcome.status)
        assertEquals("unknown", outcome.blockedPackageName)
        assertEquals("unknown", outcome.block?.packageName)
        assertTrue(audits.isNotEmpty())
        val audit = audits.last()
        assertEquals("blocked_protected_app", audit[2])
        assertEquals("unknown", audit[3])
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.any { it.contains("decision=blocked_protected_app") && it.contains("target=unknown") })
        assertTrue("raw model argument must never reach audit/log: $logs", logs.none { it.contains("TOPSECRET") })
        assertTrue(audits.none { it.any { cell -> cell.contains("TOPSECRET") } })

        // Verified installed package keeps its canonical package in audit attribution.
        val entries = listOf(
            LaunchAppPolicy.Entry("com.tencent.mm", "微信"),
            LaunchAppPolicy.Entry("com.taobao.taobao", "淘宝"),
        )
        assertEquals("com.taobao.taobao", LaunchAppPolicy.verifiedPackage("COM.TAOBAO.TAOBAO", entries))
        assertNull(LaunchAppPolicy.verifiedPackage("com.unknown.SECRET", entries))
        val canonicalAudits = mutableListOf<List<String>>()
        val verifiedBridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = NoopLiveExecutor(),
            launchAppPackageNormalizer = { pkg -> LaunchAppPolicy.normalizePackage(pkg, entries) },
            launchAppPackageVerifier = { pkg -> LaunchAppPolicy.verifiedPackage(pkg, entries) },
            audit = { actionType, risk, decision, targetPackage ->
                canonicalAudits += listOf(actionType, risk, decision, targetPackage)
            },
        )
        val verifiedOutcome = verifiedBridge.handle(
            RealtimeToolCall("c2", "launch_app", buildJsonObject { put("package", "COM.TENCENT.MM") }),
            LiveToolContext(settings = AppSettings(), snapshot = snapshot("com.example.screen")),
        )
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, verifiedOutcome.status)
        assertEquals("com.tencent.mm", verifiedOutcome.blockedPackageName)
        assertEquals("com.tencent.mm", canonicalAudits.last()[3])
        assertTrue(canonicalAudits.last().none { it.contains("COM.TENCENT.MM") })
    }

    // ------------------------------------------------------------------
    // M-08
    // ------------------------------------------------------------------

    private fun snapshot(
        packageName: String = "com.example.app",
        snapshotId: String = "A1",
    ) = LiveScreenSnapshot(
        snapshotId = snapshotId,
        packageName = packageName,
        fingerprint = "fp",
        hasSensitiveField = false,
        secureBlocked = false,
        summary = "[界面快照] snapshot_id=$snapshotId 前台=$packageName",
        elements = emptyList(),
    )

    @Test
    fun m08FrameGuardAttributionUsesActualLiveBlockedPackageNotOldSnapshot() = runBlocking {
        val liveState = LiveFrameSafetyState(
            deviceLocked = false,
            activePackage = "com.tencent.mm",
            windowPackages = listOf("com.tencent.mm"),
            windowChangeVersion = 7L,
            sensitiveFieldDetected = false,
            contentVersion = 9L,
        )
        val block = LiveFrameGuard.block(
            expectedPackage = "com.android.settings",
            expectedWindowVersion = 5L,
            state = liveState,
            expectedContentVersion = 6L,
            selfPackage = "com.x177plus.droidcue",
        )
        assertNotNull(block)
        assertEquals(LiveFrameGuard.REASON_PROTECTED, block!!.code)
        assertEquals("com.tencent.mm", block.packageName)

        val audits = mutableListOf<List<String>>()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = NoopLiveExecutor(),
            audit = { actionType, risk, decision, targetPackage ->
                audits += listOf(actionType, risk, decision, targetPackage)
            },
        )
        val context = LiveToolContext(
            settings = AppSettings(),
            snapshot = snapshot("com.android.settings"),
            blockedCode = block.code,
            blockedMessage = block.message,
            blockedPackageName = block.packageName,
            block = block,
        )
        val outcome = bridge.handle(
            RealtimeToolCall("c1", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 1) }),
            context,
        )
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, outcome.status)
        assertEquals("com.tencent.mm", outcome.blockedPackageName)
        assertEquals(1, audits.size)
        assertEquals("blocked_protected_app", audits.single()[2])
        assertEquals("com.tencent.mm", audits.single()[3])
        assertFalse(audits.single().any { it.contains("com.android.settings") })
    }

    @Test
    fun m08BlockedResultPackagePassesThroughExecutorAndBatchKeepsBlockGrouped() {
        // AgentEngine conversion keeps ActionResult.Blocked.packageName.
        val blocked = blockedAgentOutcome(
            ActionResult.Blocked("com.tencent.mm", "protected_app", "微信硬保护"),
            fallbackTargetPackage = "com.other",
        )
        assertTrue(blocked is AgentOutcome.Failed)
        assertEquals("com.tencent.mm", (blocked as AgentOutcome.Failed).blockedPackageName)
        // Executor result mapping carries the entire immutable block.
        val mapped = toLiveExecutionResult(
            ExternalToolOutcome(
                ok = false,
                status = LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
                message = "微信硬保护",
                screenBlockCode = LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
                screenBlockMessage = "微信硬保护",
                blockedPackageName = "com.tencent.mm",
            ),
            freshSnapshot = null,
            selfFresh = false,
        )
        val mappedBlock = mapped.block
        assertNotNull(mappedBlock)
        assertEquals(LiveBlock(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, "微信硬保护", "com.tencent.mm"), mappedBlock)
        assertEquals("com.tencent.mm", mapped.blockedPackageName)

        // Batch tracker caches the complete block: old block code and package stay grouped and
        // never mix with the newer context package.
        val tracker = LiveBatchTracker(selfPackage = "com.x177plus.droidcue")
        val outcome = LiveToolOutcome(
            callId = "c1",
            name = "tap",
            ok = false,
            status = LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
            message = "微信硬保护",
            screenBlockCode = LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
            screenBlockMessage = "微信硬保护",
            blockedPackageName = "com.tencent.mm",
            block = LiveBlock(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, "微信硬保护", "com.tencent.mm"),
        )
        val observation = tracker.observe(outcome)
        assertEquals(LiveBlock(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, "微信硬保护", "com.tencent.mm"), observation.block)
        val nextContext = tracker.contextFor(
            LiveToolContext(
                settings = AppSettings(),
                snapshot = snapshot("com.other.newer"),
                blockedCode = "stale",
                blockedMessage = "old",
                blockedPackageName = "com.other.newer",
            ),
        )
        assertNull(nextContext.snapshot)
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, nextContext.blockedCode)
        assertEquals("微信硬保护", nextContext.blockedMessage)
        assertEquals("com.tencent.mm", nextContext.blockedPackageName)
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, nextContext.block?.code)
        assertEquals("com.tencent.mm", nextContext.block?.packageName)
    }

    // ------------------------------------------------------------------
    // N-M01
    // ------------------------------------------------------------------

    @Test
    fun nm01DismissBetweenTerminalPublishAndHoldPreventsReArmingPause() {
        val gate = TaskAttentionHoldGate()
        val publishLatch = CountDownLatch(1)
        val dismissedLatch = CountDownLatch(1)
        gate.beforeHoldInstallHook = {
            publishLatch.countDown()
            if (!dismissedLatch.await(5, TimeUnit.SECONDS)) error("dismiss not observed")
        }
        val token = gate.beginTerminal("t_1")
        val holdResult = AtomicReference<Boolean?>()
        val worker = Thread {
            holdResult.set(gate.installHold(token, requiresHold = true))
        }
        worker.start()
        assertTrue(publishLatch.await(5, TimeUnit.SECONDS))
        // User returns and dismisses after the terminal state was published but before hold install.
        assertTrue(gate.dismiss("t_1"))
        dismissedLatch.countDown()
        worker.join(5_000)
        assertEquals(false, holdResult.get())
        assertFalse(gate.isPaused())
        assertNull(gate.heldTaskId())
        assertTrue(gate.isDismissed("t_1"))
        // Re-installing a stale token after dismissal is also refused.
        assertFalse(gate.installHold(token, requiresHold = true))
        assertFalse(gate.isPaused())
        // A different task's hold installs normally and dismiss clears it.
        val token2 = gate.beginTerminal("t_2")
        assertTrue(gate.installHold(token2, requiresHold = true))
        assertTrue(gate.isPaused())
        assertEquals("t_2", gate.heldTaskId())
        assertTrue(gate.dismiss("t_2"))
        assertFalse(gate.isPaused())
    }

    // ------------------------------------------------------------------
    // N-M02
    // ------------------------------------------------------------------

    @Test
    fun nm02AppendIsBoundToTaskInstanceAndRejectedAfterTaskSwitch() {
        val binding = TaskInstanceBinding()
        val state = AtomicReference("A")
        val bExtras = mutableListOf<String>()
        binding.start("rA") { state.set("A") }
        // Same instance append succeeds and is isolated to A.
        assertEquals(true, binding.commitAppend("rA") {
            binding.appendExtra("rA", "append-A")
            true
        })
        assertEquals("append-A", binding.consumeExtra("rA"))
        // Interleaving: while an append for A is about to commit, A finishes and B starts.
        binding.beforeAppendLock = {
            binding.finish("rA") { state.set("finished-A") }
            binding.start("rB") { state.set("B") }
        }
        val rejected = binding.commitAppend("rA") {
            // Must never execute for A after B started.
            state.set("polluted")
            binding.appendExtra("rA", "polluted-B")
            true
        }
        binding.beforeAppendLock = null
        assertNull(rejected)
        assertEquals("B", state.get())
        assertEquals("rB", binding.activeTaskId())
        assertNull(binding.consumeExtra("rB"))
        assertNull(binding.consumeExtra("rA"))
        assertTrue(bExtras.isEmpty())
        // Append accepted for B lands only in B's instance buffer.
        assertEquals(true, binding.commitAppend("rB") {
            binding.appendExtra("rB", "append-B")
            true
        })
        assertEquals("append-B", binding.consumeExtra("rB"))
        assertNull(binding.consumeExtra("rA"))
        // After B finishes, a stale append for B is rejected explicitly.
        binding.finish("rB") { state.set("finished-B") }
        assertNull(binding.commitAppend("rB") { "never" })
    }

    // ------------------------------------------------------------------
    // M-09
    // ------------------------------------------------------------------

    private fun mcpStatus(taskId: String, status: String, terminal: Boolean) = McpTaskStatus(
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

    @Test
    fun m09ExternalTaskAliasPersistsAcrossPruningAndProcessRestartForLookupCancelAndReuse() {
        val sharedStore = InMemoryMcpTaskAliasStore()
        val queue = McpTaskQueue(aliasStore = sharedStore, clock = { t0 })
        // 70 automation redirects exceed the 64-entry in-memory redirect capacity.
        repeat(70) { index ->
            queue.recordRedirect("t_$index", "r_$index", now = t0 + index)
        }
        // First alias still resolves even after capacity pruning and after the memory TTL window.
        val after = t0 + 25 * 3600_000L
        assertEquals("r_0", queue.redirectTarget("t_0", now = after))
        assertEquals("t_0", queue.externalIdFor("r_0", now = after))
        assertEquals("r_69", queue.redirectTarget("t_69", now = after))

        // Simulate process restart: brand-new queue reading the same persistent alias store.
        val restarted = McpTaskQueue(aliasStore = sharedStore, clock = { t0 })
        assertEquals("r_0", restarted.redirectTarget("t_0", now = after))
        assertEquals("t_0", restarted.externalIdFor("r_0", now = after))

        // Simulated DB task rows keyed by internal r_*; lookup resolves external t_* both ways.
        val tasks = mutableMapOf(
            "r_0" to mcpStatus("r_0", "succeeded", terminal = true),
            "r_1" to mcpStatus("r_1", "running", terminal = false),
        )
        fun statusFor(requestedId: String?): McpTaskStatus? {
            val internal = McpTaskIdentityPolicy.resolveInternalId(requestedId) { id ->
                restarted.redirectTarget(id, now = after)
            } ?: return null
            val stored = tasks[internal] ?: return null
            val display = McpTaskIdentityPolicy.displayId(requestedId, internal) { internalId ->
                restarted.externalIdFor(internalId, now = after)
            }
            return stored.copy(taskId = display)
        }
        // Query + idempotent reuse after restart without re-submitting.
        val idem = McpIdempotencyStore(clock = { t0 })
        var submits = 0
        val first = idem.run(
            key = "idem-restart",
            submit = { submits++; "t_0" },
            taskIdOf = { it },
            findStatus = { statusFor(it) },
            onReuse = { id, status -> "reuse:$id:${status.taskId}" },
            onUnavailable = { "unavailable:$it" },
        )
        assertEquals("t_0", first)
        assertEquals(1, submits)
        val reused = idem.run(
            key = "idem-restart",
            submit = { submits++; "t_should_not_run" },
            taskIdOf = { it },
            findStatus = { statusFor(it) },
            onReuse = { id, status -> "reuse:$id:${status.taskId}" },
            onUnavailable = { "unavailable:$it" },
        )
        assertEquals("reuse:t_0:t_0", reused)
        assertEquals(1, submits)
        assertEquals("t_0", statusFor("t_0")?.taskId)
        assertEquals("succeeded", statusFor("r_0")?.status)
        assertEquals("t_0", statusFor("r_0")?.taskId)
        // Cancel resolves the original external alias to the internal row and keeps external id.
        val resolvedInternal = McpTaskIdentityPolicy.resolveInternalId("t_1") { id ->
            restarted.redirectTarget(id, now = after)
        }
        assertEquals("r_1", resolvedInternal)
        tasks["r_1"] = tasks["r_1"]!!.copy(status = "cancelled", cancelReason = "mcp_stop", terminal = true)
        val cancelled = statusFor("t_1")
        assertEquals("t_1", cancelled?.taskId)
        assertEquals("cancelled", cancelled?.status)
        assertEquals("mcp_stop", cancelled?.cancelReason)

        // Drain path persists the redirect too (queued external id -> internal run id).
        val queuedStore = InMemoryMcpTaskAliasStore()
        val queueWithDrain = McpTaskQueue(aliasStore = queuedStore, clock = { t0 })
        queueWithDrain.enqueue(QueuedMcpTask(id = "t_drain", instruction = "自动化", submittedAt = t0), limit = 3)
        assertEquals(
            1,
            queueWithDrain.drain(
                isDeviceIdle = { true },
                start = { queued -> dev.droidcue.app.task.McpQueueStart.Started("r_drain_${queued.id}") },
            ),
        )
        val restartedDrainQueue = McpTaskQueue(aliasStore = queuedStore, clock = { t0 })
        assertEquals("r_drain_t_drain", restartedDrainQueue.redirectTarget("t_drain", now = after))
        assertEquals("t_drain", restartedDrainQueue.externalIdFor("r_drain_t_drain", now = after))
    }
}
