package dev.droidcue.app

import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureFrameStats
import dev.droidcue.app.accessibility.ContentAreaRatio
import dev.droidcue.app.accessibility.ScreenshotContentPolicy
import dev.droidcue.app.accessibility.ScreenshotPolicy
import dev.droidcue.app.accessibility.ScreenshotSuccessKind
import dev.droidcue.app.accessibility.ScreenshotWindowInfo
import dev.droidcue.app.accessibility.ScreenshotWindowPolicy
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.ExternalToolOutcome
import dev.droidcue.app.agent.FastCommands
import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.agent.PlanAction
import dev.droidcue.app.agent.TextPlanner
import dev.droidcue.app.agent.blockedAgentOutcome
import dev.droidcue.app.data.AppDatabaseSchema
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.ManualRepeatSpec
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.ActionDispatchPolicy
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.DispatchDenyResultPolicy
import dev.droidcue.app.execution.ElementActionPolicy
import dev.droidcue.app.mcp.InMemoryMcpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyPersistence
import dev.droidcue.app.mcp.McpIdempotencyPersistenceException
import dev.droidcue.app.mcp.McpIdempotencyRecord
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.perception.OcrDeadlineGate
import dev.droidcue.app.perception.OcrDeadlineTracker
import dev.droidcue.app.realtime.LiveActionExecutor
import dev.droidcue.app.realtime.LiveBatchTracker
import dev.droidcue.app.realtime.LiveExecutionResult
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveTakeOverPolicy
import dev.droidcue.app.realtime.LiveTakeOverState
import dev.droidcue.app.realtime.LiveToolBridge
import dev.droidcue.app.realtime.LiveToolContext
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.realtime.toLiveExecutionResult
import dev.droidcue.app.safety.AuditTargetPolicy as SafetyAuditTargetPolicy
import dev.droidcue.app.safety.FieldScanState
import dev.droidcue.app.safety.LiveBlock
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.task.ActiveTaskState
import dev.droidcue.app.task.AutomationFinalizeCoordinator
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.McpQueueAdmission
import dev.droidcue.app.task.McpQueueStart
import dev.droidcue.app.task.McpQueueState
import dev.droidcue.app.task.McpTaskAliasStore
import dev.droidcue.app.task.McpTaskQueue
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.QueuedMcpTask
import dev.droidcue.app.task.TaskAttentionHoldGate
import dev.droidcue.app.task.TaskCancellationController
import dev.droidcue.app.task.TaskInstanceBinding
import dev.droidcue.app.task.TaskStartAdmission
import dev.droidcue.app.workflow.ActiveRunState
import dev.droidcue.app.workflow.WorkflowConfirmationPlan
import dev.droidcue.app.workflow.WorkflowFallbackPolicy
import dev.droidcue.app.workflow.WorkflowRunClock
import dev.droidcue.app.workflow.WorkflowWaitDeadlinePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ReviewRound9RegressionTest {
    private val t0 = 1_000_000L

    // ------------------------------------------------------------------
    // H-01
    // ------------------------------------------------------------------

    private fun stats(
        sampled: Int,
        dark: Int,
        centerSampled: Int = 500,
        centerDark: Int = 500,
        contentSampled: Int = 0,
        contentDark: Int = 0,
        pureBlack: Int = 0,
        contentPureBlack: Int = 0,
        centerPureBlack: Int = 0,
        edgeBright: Int = 0,
        maxChannel: Int = 255,
        interiorBright: Int = 0,
        contentMaxChannel: Int = 0,
        interiorHighBright: Int = 0,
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
        pureBlackPixels = pureBlack,
        contentPureBlackPixels = contentPureBlack,
        centerPureBlackPixels = centerPureBlack,
        contentEdgeBrightPixels = edgeBright,
        contentInteriorBrightPixels = interiorBright,
        contentInteriorHighBrightPixels = interiorHighBright,
        contentMaxChannelValue = contentMaxChannel,
    )

    @Test
    fun h01JointRatiosFixBlackoutCounterexamplesAndAllowSparseTrueBlackTheme() {
        // Counterexample: whole 89%, content 87.78%, center 100%, single window + non-empty tree.
        val jointCounterexample = stats(
            sampled = 1000, dark = 890,
            centerSampled = 500, centerDark = 500,
            contentSampled = 900, contentDark = 790,
            pureBlack = 890, contentPureBlack = 790, centerPureBlack = 500, edgeBright = 110,
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(jointCounterexample, treeNonEmpty = true, multiWindow = false),
        )
        // Content-area-only rule must not hide a bright system bar masking a dark whole frame.
        val brightBarsDarkContent = stats(
            sampled = 1000, dark = 700,
            centerSampled = 500, centerDark = 500,
            contentSampled = 900, contentDark = 890,
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(brightBarsDarkContent, treeNonEmpty = true),
        )
        // Multi-window dark-area 69% + all-black center is now caught (threshold blind spot).
        val multiDark69 = stats(sampled = 1000, dark = 690, centerSampled = 500, centerDark = 500)
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(multiDark69, treeNonEmpty = true, multiWindow = true),
        )
        assertEquals(
            ScreenshotSuccessKind.ALLOWED,
            ScreenshotPolicy.classifySuccess(multiDark69, treeNonEmpty = true, multiWindow = false),
        )
        // Normal OLED dark page: exact pure-black background + sparse INTERIOR content text/icons
        // + pure-black center + content-area sampled brightness.
        val sparseTrueBlack = stats(
            sampled = 1000, dark = 980,
            centerSampled = 500, centerDark = 500,
            contentSampled = 1000, contentDark = 980,
            pureBlack = 960, contentPureBlack = 960, centerPureBlack = 500,
            edgeBright = 5, interiorBright = 15, contentMaxChannel = 255,
            interiorHighBright = 15,
        )
        assertEquals(
            ScreenshotSuccessKind.ALLOWED,
            ScreenshotPolicy.classifySuccess(sparseTrueBlack, treeNonEmpty = true, multiWindow = false),
        )
        assertEquals(
            SecureScreenState.ALLOWED,
            ScreenshotPolicy.secureStateForSuccess(sparseTrueBlack, treeNonEmpty = true),
        )
        // H-01 edge-only bright pixels can NEVER prove screenshot capability: the reported
        // sparse-blackout sample (99% pure black, 100% black center, 1.1% edge bright, whole-frame
        // maxChannel=255) must stay non-ALLOWED.
        val sparseBlackoutSample = stats(
            sampled = 1000, dark = 990,
            centerSampled = 400, centerDark = 400,
            contentSampled = 900, contentDark = 890,
            pureBlack = 990, contentPureBlack = 890, centerPureBlack = 400,
            edgeBright = 10, interiorBright = 0, contentMaxChannel = 255,
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(sparseBlackoutSample, treeNonEmpty = true, multiWindow = false),
        )
        // Edge-only bright content fails closed even when the rest of the frame looks theme-like.
        val edgeOnly = sparseTrueBlack.copy(
            contentEdgeBrightPixels = 20,
            contentInteriorBrightPixels = 0,
            contentInteriorHighBrightPixels = 0,
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(edgeOnly, treeNonEmpty = true),
        )
        // System-bar white dot + small gray content edges (whole-frame maxChannel=255) cannot pass:
        // content-area brightness is low and there is no interior evidence.
        val systemBarDotGrayEdges = stats(
            sampled = 1000, dark = 990,
            centerSampled = 400, centerDark = 400,
            contentSampled = 900, contentDark = 890,
            pureBlack = 990, contentPureBlack = 890, centerPureBlack = 400,
            edgeBright = 10, maxChannel = 255, interiorBright = 0, contentMaxChannel = 80,
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(systemBarDotGrayEdges, treeNonEmpty = true),
        )
        // Whole-frame maxChannel=255 must not substitute for content-area brightness evidence.
        val brightOutsideContent = sparseTrueBlack.copy(maxChannelValue = 255, contentMaxChannelValue = 90)
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(brightOutsideContent, treeNonEmpty = true),
        )
        // Interior bright content ratio below the lower bound fails closed.
        val tooLittleInterior = stats(
            sampled = 2000, dark = 1980,
            centerSampled = 1000, centerDark = 1000,
            contentSampled = 1000, contentDark = 990,
            pureBlack = 1980, contentPureBlack = 990, centerPureBlack = 1000,
            edgeBright = 6, interiorBright = 4, contentMaxChannel = 255,
            interiorHighBright = 4,
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(tooLittleInterior, treeNonEmpty = true),
        )
        // Empty tree ALWAYS forces UNPROBED, for both normal-looking non-black and black frames.
        val normalNonBlack = stats(
            sampled = 1000, dark = 100,
            centerSampled = 500, centerDark = 50,
            contentSampled = 900, contentDark = 80,
            interiorBright = 120, contentMaxChannel = 255,
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(normalNonBlack, treeNonEmpty = false),
        )
        assertEquals(
            SecureScreenState.UNPROBED,
            ScreenshotPolicy.secureStateForSuccess(normalNonBlack, treeNonEmpty = false),
        )
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(
                stats(sampled = 1000, dark = 1000, centerSampled = 500, centerDark = 500, contentSampled = 900, contentDark = 900),
                treeNonEmpty = false,
            ),
        )
        assertFalse(ElementActionPolicy.allowGestureFallback(SecureScreenState.UNPROBED, false, true))
        // All pure-black frame remains suspicious.
        assertEquals(
            ScreenshotSuccessKind.SUSPICIOUS,
            ScreenshotPolicy.classifySuccess(stats(sampled = 1000, dark = 1000), treeNonEmpty = true),
        )
        // Non-ALLOWED states still reject coordinate gesture gates.
        listOf(
            ScreenshotPolicy.secureStateForSuccess(jointCounterexample, true),
            ScreenshotPolicy.secureStateForSuccess(multiDark69, true, multiWindow = true),
            SecureScreenState.SECURE_BLOCKED,
        ).forEach { state ->
            assertFalse(ElementActionPolicy.allowGestureFallback(state, false, true))
        }

        // Window instance counting: same-package split-screen counts; system UI/IME/overlay do not.
        val singleAppWithSystemUi = listOf(
            ScreenshotWindowInfo("com.example.app", ScreenshotWindowPolicy.TYPE_APPLICATION),
            ScreenshotWindowInfo("com.android.systemui", ScreenshotWindowPolicy.TYPE_SYSTEM),
            ScreenshotWindowInfo("com.android.systemui", ScreenshotWindowPolicy.TYPE_APPLICATION),
            ScreenshotWindowInfo("com.google.android.inputmethod.latin", ScreenshotWindowPolicy.TYPE_INPUT_METHOD),
            ScreenshotWindowInfo("dev.droidcue.app", ScreenshotWindowPolicy.TYPE_ACCESSIBILITY_OVERLAY),
        )
        assertEquals(1, ScreenshotWindowPolicy.appWindowCount(singleAppWithSystemUi))
        assertFalse(ScreenshotWindowPolicy.isMultiWindow(singleAppWithSystemUi))
        val samePackageSplit = listOf(
            ScreenshotWindowInfo("com.example.app", ScreenshotWindowPolicy.TYPE_APPLICATION),
            ScreenshotWindowInfo("com.example.app", ScreenshotWindowPolicy.TYPE_APPLICATION),
            ScreenshotWindowInfo("com.android.systemui", ScreenshotWindowPolicy.TYPE_SYSTEM),
        )
        assertEquals(2, ScreenshotWindowPolicy.appWindowCount(samePackageSplit))
        assertTrue(ScreenshotWindowPolicy.isMultiWindow(samePackageSplit))
        assertTrue(
            ScreenshotWindowPolicy.isMultiWindow(
                listOf(
                    ScreenshotWindowInfo("com.example.a", ScreenshotWindowPolicy.TYPE_APPLICATION),
                    ScreenshotWindowInfo("com.example.b", ScreenshotWindowPolicy.TYPE_APPLICATION),
                ),
            ),
        )

        // Real system-bar insets feed the content band; fallback remains conservative.
        assertEquals(ContentAreaRatio(80f / 2400f, 120f / 2400f), ScreenshotContentPolicy.ratioFromInsets(80, 120, 2400))
        assertEquals(ScreenshotContentPolicy.FALLBACK, ScreenshotContentPolicy.ratioFromInsets(null, null, 2400))
        val clamped = ScreenshotContentPolicy.ratioFromInsets(4000, 4000, 2400)
        assertEquals(0.12f, clamped.topInsetRatio, 0.0001f)
        assertEquals(0.15f, clamped.bottomInsetRatio, 0.0001f)
    }

    // ------------------------------------------------------------------
    // H-02
    // ------------------------------------------------------------------

    @Test
    fun h02SingleRunClockOriginKeepsTaskAndRepairDeadlinesAligned() {
        val reads = AtomicInteger(0)
        val skewClock: () -> Long = {
            val call = reads.getAndIncrement()
            1_000L + call // consecutive reads differ by 1ms
        }
        val started = WorkflowRunClock.begin(skewClock, maxDurationMs = 6_000L)
        assertEquals("run-start clock must be read exactly once", 1, reads.get())
        assertEquals(1_000L, started.startedAtElapsedMs)
        assertEquals(7_000L, started.budget.deadlineElapsedMs)
        val policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 120_000L)
        val repairDeadline = WorkflowFallbackPolicy.repairDeadlineElapsedMs(
            runStartedElapsedMs = started.startedAtElapsedMs,
            policy = policy,
            taskMaxDurationMs = started.budget.maxDurationMs,
        )
        assertEquals("repair must derive from the same start sample", 7_000L, repairDeadline)
        // At 7002ms both same-origin deadlines tie -> task timeout wins (never ai_repair_timeout).
        val tied = WorkflowFallbackPolicy.resolveDeadlineOutcome(
            nowElapsedMs = 7_002L,
            taskDeadlineElapsedMs = started.budget.deadlineElapsedMs,
            taskTimeoutMessage = "任务超过 1 分上限，已停止。",
            blockDeadlineElapsedMs = null,
            blockTimeoutCode = "repeat_timeout",
            blockTimeoutMessage = "重复块超时",
            repairDeadlineElapsedMs = repairDeadline,
            repairTimeoutMessage = "AI 修复超过剩余时长上限，已停止",
        )
        assertEquals("timeout", tied?.code)
        // Truly earlier repair deadline still resolves as ai_repair_timeout.
        val earlierRepair = WorkflowFallbackPolicy.resolveDeadlineOutcome(
            nowElapsedMs = 7_002L,
            taskDeadlineElapsedMs = 12_000L,
            taskTimeoutMessage = "任务超时",
            blockDeadlineElapsedMs = null,
            blockTimeoutCode = "repeat_timeout",
            blockTimeoutMessage = "重复块超时",
            repairDeadlineElapsedMs = 7_000L,
            repairTimeoutMessage = "AI 修复超时",
        )
        assertEquals("ai_repair_timeout", earlierRepair?.code)
    }

    @Test
    fun h02LocalWaitDeadlineParticipatesInAbsoluteDeadlineAndLateFoundIsRejected() = runBlocking {
        // Local timeout (1500ms) is earlier than outer deadline (5000ms) -> earliest wins.
        assertEquals(
            2_500L,
            WorkflowWaitDeadlinePolicy.effectiveDeadline(
                nowElapsedMs = 1_000L,
                timeoutMs = 1_500L,
                outerDeadlineElapsedMs = 5_000L,
            ),
        )
        // Outer deadline (1200ms) is earlier than local timeout -> outer wins.
        assertEquals(
            1_200L,
            WorkflowWaitDeadlinePolicy.effectiveDeadline(
                nowElapsedMs = 1_000L,
                timeoutMs = 1_500L,
                outerDeadlineElapsedMs = 1_200L,
            ),
        )
        // A late Found after local/outer deadline must not be accepted.
        assertTrue(WorkflowWaitDeadlinePolicy.foundAllowed(2_499L, 2_500L, outerExpired = false))
        assertFalse(WorkflowWaitDeadlinePolicy.foundAllowed(2_500L, 2_500L, outerExpired = false))
        assertFalse(WorkflowWaitDeadlinePolicy.foundAllowed(2_000L, 2_500L, outerExpired = true))

        // OCR deadline gate + pipeline checkpoints: pre-expired never starts; crossing during a
        // stage stops subsequent boxes and discards late results.
        var now = 0L
        val gate = OcrDeadlineGate { now }
        val mutex = Mutex()
        var blocks = 0
        now = 100L
        assertNull(gate.withDeadline(100L, mutex) { blocks++; "late" })
        assertEquals(0, blocks)
        now = 0L
        val tracker = OcrDeadlineTracker(deadlineElapsedMs = 100L) { now }
        assertTrue(tracker.active())
        now = 100L
        assertTrue(tracker.expired())
        assertNull(gate.withDeadline(100L, mutex) { blocks++; "late" })
        assertEquals(0, blocks)
        now = 0L
        val late = gate.withDeadline(50L, mutex) {
            blocks++
            now = 60L
            "late-result"
        }
        assertNull(late)
        assertEquals(1, blocks)
    }

    // ------------------------------------------------------------------
    // M-03 / M-04 / N-M03
    // ------------------------------------------------------------------

    @Test
    fun m03SharedCompoundInputVerbsIncludeFillToAndFillInto() {
        listOf(
            "点击右上角搜索框把‘你好’填到输入框",
            "点击右上角搜索框把‘你好’填进输入框",
            "点击右上角搜索框填到",
        ).forEach { instruction ->
            assertNull("must not degrade to single tap: $instruction", FastCommands.match(instruction))
            assertFalse("must not take single vision tap: $instruction", FastCommands.looksVisualTapOnly(instruction))
        }
        assertNull(FastCommands.match("点击输入框填到"))
        assertNull(FastCommands.match("点击输入框填进"))
        // Shared verb set still recognizes reverse object + fill-to literal authorization.
        assertEquals(
            setOf("你好"),
            TextPlanner.authorizedInputLiterals("点击右上角搜索框把‘你好’填到输入框"),
        )
        assertEquals(
            setOf("hi"),
            TextPlanner.authorizedInputLiterals("把‘hi’填进输入框"),
        )
        val parsed = TextPlanner.parse(
            """{"steps":[{"action":"tap","target":"右上角搜索框"},{"action":"type","text":"你好"}]}""",
            instruction = "点击右上角搜索框把‘你好’填到输入框",
        )
        assertNotNull(parsed)
        assertFalse(parsed!!.needsVision)
        assertEquals("你好", parsed.steps[1].text)
    }

    @Test
    fun m04NestedQuotedPlaceholderCannotBypassAuthorizationAndOnlyAuthorizedLiteralRewrites() {
        // Bypass attempt: model returns ““内容”” where 内容 is the control name, not authorized input.
        val bypass = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"““内容””"}]}""",
            instruction = "点击‘内容’输入‘你好’",
        )
        assertNotNull(bypass)
        assertTrue("nested quotes must not hide placeholder 内容", bypass!!.needsVision)
        assertTrue(bypass.steps.isEmpty())

        // Authorized literal with nested model quotes rewrites the actual PlannedStep text.
        val authorizedNested = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"““你好””"}]}""",
            instruction = "点击‘内容’输入‘你好’",
        )
        assertNotNull(authorizedNested)
        assertFalse(authorizedNested!!.needsVision)
        assertEquals(PlanAction.TYPE, authorizedNested.steps.single().action)
        assertEquals("你好", authorizedNested.steps.single().text)

        // 输入‘内容’ -> actual 内容 (model-added nested quotes stripped, authorized literal used).
        val content = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"““内容””"}]}""",
            instruction = "输入‘内容’",
        )
        assertNotNull(content)
        assertFalse(content!!.needsVision)
        assertEquals("内容", content.steps.single().text)

        // Explicit 输入““内容”” -> 内容 with explicit inner quotes preserved.
        val explicitQuotes = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"内容"}]}""",
            instruction = "输入““内容””",
        )
        assertNotNull(explicitQuotes)
        assertFalse(explicitQuotes!!.needsVision)
        assertEquals("“内容”", explicitQuotes.steps.single().text)
        val explicitQuotesExact = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"““内容””"}]}""",
            instruction = "输入““内容””",
        )
        assertNotNull(explicitQuotesExact)
        assertFalse(explicitQuotesExact!!.needsVision)
        assertEquals("“内容”", explicitQuotesExact.steps.single().text)

        // Explicit 输入「"内容"」 preserves the ASCII quote literal.
        val asciiQuotes = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"内容"}]}""",
            instruction = "输入「\"内容\"」",
        )
        assertNotNull(asciiQuotes)
        assertFalse(asciiQuotes!!.needsVision)
        assertEquals("\"内容\"", asciiQuotes.steps.single().text)

        // 输入‘标准答案是8’ remains a normal literal type.
        val answer = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"标准答案是8"}]}""",
            instruction = "输入‘标准答案是8’",
        )
        assertNotNull(answer)
        assertFalse(answer!!.needsVision)
        assertEquals("标准答案是8", answer.steps.single().text)
    }

    // ------------------------------------------------------------------
    // M-01
    // ------------------------------------------------------------------

    private fun confirmationRequest(
        timeoutMs: Long = 60_000L,
        deadlineAtMs: Long? = null,
        taskId: String = "",
    ) = ConfirmationRequest(
        title = "确认",
        targetApp = "设置",
        action = "删除",
        objectText = "文件",
        riskLabel = "删除",
        riskNote = "确认",
        timeoutMs = timeoutMs,
        deadlineAtMs = deadlineAtMs,
        taskId = taskId,
    )

    @Test
    fun m01ConfirmationManagerRecomputesAfterInstallDelayAndRejectsExpiredApproval() = runBlocking {
        var now = 0L
        val manager = ConfirmationManager { now }
        val request = confirmationRequest(timeoutMs = 60_000L, deadlineAtMs = 300L)
        // Initial pre-check passes; a delay before the install lock consumes most/all budget.
        manager.beforeInstallHook = { now = 250L }
        val started = System.nanoTime()
        assertEquals(ConfirmationChoice.TIMEOUT, manager.request(request))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("install recomputation must cap wait to remaining 50ms, elapsed=$elapsedMs", elapsedMs < 250L)
        assertNull(manager.pending.value)
        manager.beforeInstallHook = { now = 400L }
        assertEquals(ConfirmationChoice.TIMEOUT, manager.request(request))
        assertNull(manager.pending.value)
        manager.beforeInstallHook = null

        // Delay inside cancelCheck after install must recompute before waiting and timeout promptly.
        now = 0L
        val cancelDelayRequest = confirmationRequest(timeoutMs = 60_000L, deadlineAtMs = 200L)
        val cancelDelayStarted = System.nanoTime()
        val cancelDelayChoice = manager.request(cancelDelayRequest) {
            now = 300L
            false
        }
        val cancelDelayMs = (System.nanoTime() - cancelDelayStarted) / 1_000_000L
        assertEquals(ConfirmationChoice.TIMEOUT, cancelDelayChoice)
        assertTrue("cancelCheck delay must not extend wait, elapsed=$cancelDelayMs", cancelDelayMs < 200L)
        assertNull(manager.pending.value)

        // Approval after activeDeadlineAt is rejected and closes as TIMEOUT.
        now = 0L
        val approvalRequest = confirmationRequest(timeoutMs = 60_000L, deadlineAtMs = 100L, taskId = "t_1")
        val waiter = async(Dispatchers.Default) { manager.request(approvalRequest) }
        waitUntil(2_000L) { manager.pending.value?.taskId == "t_1" }
        val pending = manager.pending.value!!
        now = 150L
        assertFalse("expired approval must be rejected", manager.approve(instanceId = pending.instanceId))
        assertEquals(ConfirmationChoice.TIMEOUT, waiter.await())
        assertNull(manager.pending.value)

        // Post-repair confirmation plan includes the repair deadline (1s left, not a fresh 60s).
        val plan = WorkflowFallbackPolicy.confirmationPlan(
            nowElapsedMs = 1_000L,
            requestedTimeoutMs = 60_000L,
            taskDeadlineElapsedMs = 70_000L,
            blockDeadlineElapsedMs = null,
            postRepairDeadlineElapsedMs = 2_000L,
        )
        assertEquals(WorkflowConfirmationPlan(timeoutMs = 1_000L, deadlineElapsedMs = 2_000L), plan)
        val taskEarlier = WorkflowFallbackPolicy.confirmationPlan(
            nowElapsedMs = 1_000L,
            requestedTimeoutMs = 60_000L,
            taskDeadlineElapsedMs = 1_500L,
            blockDeadlineElapsedMs = 1_800L,
            postRepairDeadlineElapsedMs = 2_000L,
        )
        assertEquals(WorkflowConfirmationPlan(timeoutMs = 500L, deadlineElapsedMs = 1_500L), taskEarlier)
    }

    // ------------------------------------------------------------------
    // M-07
    // ------------------------------------------------------------------

    @Test
    fun m07UnresolvedAgentLaunchAuditTargetIsUnknownAndVerifiedOnlyWhenInstalled() = runBlocking {
        val entries = listOf(
            LaunchAppPolicy.Entry("com.tencent.mm", "微信"),
            LaunchAppPolicy.Entry("com.taobao.taobao", "淘宝"),
        )
        val unresolved = LaunchAppPolicy.resolve(
            buildJsonObject { put("package", "com.tencent.mm.TOPSECRET") },
            entries,
        ) as LaunchAppPolicy.TargetResolution.Resolved
        // Safety target keeps raw value for protection rules, audit target is unverified.
        assertEquals("com.tencent.mm.TOPSECRET", unresolved.packageName)
        assertNull(unresolved.auditPackage)
        val auditTarget = SafetyAuditTargetPolicy.verifiedOrUnknown(unresolved.auditPackage)
        assertEquals("unknown", auditTarget)
        val stored = SafetyAuditTargetPolicy.forStorage("launch_app", auditTarget)
        assertEquals("unknown", stored)
        assertFalse(stored.contains("TOPSECRET"))
        // Verified installed package keeps canonical spelling as audit target.
        val verified = LaunchAppPolicy.resolve(
            buildJsonObject { put("package", "COM.TENCENT.MM") },
            entries,
        ) as LaunchAppPolicy.TargetResolution.Resolved
        assertEquals("com.tencent.mm", verified.auditPackage)
        assertEquals("com.tencent.mm", SafetyAuditTargetPolicy.verifiedOrUnknown(verified.auditPackage))

        // Live list-exception bypass closed: exact protected package without system verification is
        // audited/attributed as unknown, while a verified package keeps com.tencent.mm.
        val audits = mutableListOf<String>()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = object : LiveActionExecutor {
                override suspend fun execute(
                    call: RealtimeToolCall,
                    context: LiveToolContext,
                    approvedByUser: Boolean,
                ) = LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
            audit = { _, _, _, target -> audits += target },
        )
        val rawOutcome = bridge.handle(
            RealtimeToolCall("c1", "launch_app", buildJsonObject { put("package", "com.tencent.mm") }),
            LiveToolContext(settings = AppSettings()),
        )
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, rawOutcome.status)
        assertEquals("unknown", rawOutcome.blockedPackageName)
        assertEquals("unknown", audits.last())
        val verifiedBridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = object : LiveActionExecutor {
                override suspend fun execute(
                    call: RealtimeToolCall,
                    context: LiveToolContext,
                    approvedByUser: Boolean,
                ) = LiveExecutionResult(true, LiveToolOutcome.STATUS_OK, "ok")
            },
            launchAppPackageVerifier = { pkg -> LaunchAppPolicy.verifiedPackage(pkg, entries) },
            audit = { _, _, _, target -> audits += target },
        )
        val verifiedOutcome = verifiedBridge.handle(
            RealtimeToolCall("c2", "launch_app", buildJsonObject { put("package", "COM.TENCENT.MM") }),
            LiveToolContext(settings = AppSettings()),
        )
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, verifiedOutcome.status)
        assertEquals("com.tencent.mm", verifiedOutcome.blockedPackageName)
        assertEquals("com.tencent.mm", audits.last())
    }

    // ------------------------------------------------------------------
    // M-08
    // ------------------------------------------------------------------

    @Test
    fun m08DispatchDenyCarriesFirstHitPackageEvenWhenProtectedAppDisappears() {
        val denyDecision = ActionDispatchPolicy.evaluate(
            DispatchCheckState(
                activePackage = "com.tencent.mm",
                windowPackages = listOf("com.tencent.mm"),
                expectedPackage = "com.android.settings",
            ),
        ) as dev.droidcue.app.execution.DispatchDecision.Deny
        assertEquals(DispatchDenyKind.PROTECTED_APP, denyDecision.kind)
        assertEquals("com.tencent.mm", denyDecision.packageName)
        // Conversion happens later after WeChat disappeared (current foreground is now settings):
        // there is no live re-query, so attribution stays the originally hit package.
        val converted = DispatchDenyResultPolicy.toActionResult(denyDecision)
        assertTrue(converted is ActionResult.Blocked)
        assertEquals("com.tencent.mm", (converted as ActionResult.Blocked).packageName)
        val outcome = blockedAgentOutcome(converted, fallbackTargetPackage = "com.android.settings")
        assertTrue(outcome is AgentOutcome.Failed)
        assertEquals("com.tencent.mm", (outcome as AgentOutcome.Failed).blockedPackageName)
        // Unknown package never falls back to the action target package.
        val sensitiveUnknown = ActionDispatchPolicy.evaluate(
            DispatchCheckState(activePackage = "", sensitiveState = FieldScanState.UNKNOWN),
        ) as dev.droidcue.app.execution.DispatchDecision.Deny
        val blockedUnknown = DispatchDenyResultPolicy.toActionResult(sensitiveUnknown) as ActionResult.Blocked
        assertEquals("", blockedUnknown.packageName)
        val unknownOutcome = blockedAgentOutcome(blockedUnknown, fallbackTargetPackage = "com.android.settings")
        assertEquals("unknown", (unknownOutcome as AgentOutcome.NeedsUser).blockedPackageName)
    }

    // ------------------------------------------------------------------
    // N3-H01 / M-09
    // ------------------------------------------------------------------

    private class FailingAliasStore(
        var failSave: Boolean = false,
    ) : McpTaskAliasStore {
        var saveCalls = 0
        var deleteCalls = 0
        private val delegate = dev.droidcue.app.task.InMemoryMcpTaskAliasStore()

        override fun saveAlias(externalId: String, internalId: String, updatedAt: Long) {
            saveCalls++
            if (failSave) throw IOException("alias store failure")
            delegate.saveAlias(externalId, internalId, updatedAt)
        }

        override fun resolveInternalId(externalId: String): String? = delegate.resolveInternalId(externalId)
        override fun resolveExternalId(internalId: String): String? = delegate.resolveExternalId(internalId)
        override fun deleteAlias(externalId: String) {
            deleteCalls++
            delegate.deleteAlias(externalId)
        }
        override fun clear() = delegate.clear()
    }

    private class FailingIdempotencyPersistence(
        private val delegate: InMemoryMcpIdempotencyPersistence = InMemoryMcpIdempotencyPersistence(),
    ) : McpIdempotencyPersistence {
        var failSave = false
        var failDelete = false
        var saveCalls = 0
        val records: List<McpIdempotencyRecord> get() = delegate.loadAll()
        override fun loadAll(): List<McpIdempotencyRecord> = delegate.loadAll()
        override fun save(record: McpIdempotencyRecord) {
            saveCalls++
            if (failSave) throw IOException("idempotency save failure")
            delegate.save(record)
        }
        override fun delete(key: String) {
            if (failDelete) throw IOException("idempotency delete failure")
            delegate.delete(key)
        }
        override fun clear() = delegate.clear()
    }

    private fun taskRecord(id: String = "r_1", status: TaskStatus = TaskStatus.RUNNING) = TaskRecord(
        id = id,
        source = TaskSource.MCP.wire,
        instruction = "自动化",
        status = status,
        createdAt = t0,
        startedAt = t0,
    )

    @Test
    fun n3h01AdmissionPersistsAliasTaskAndIdempotencyBeforeAnySideEffectAndRollsBackFailure() {
        val events = mutableListOf<String>()
        var sideEffectStarted = false
        val tasks = mutableMapOf<String, TaskRecord>()
        val aliases = mutableMapOf<String, String>()
        var boundInternal: String? = null
        var failAt: String? = null
        fun write(step: String, action: () -> Unit) {
            events += step
            if (failAt == step) throw IOException("$step failed")
            action()
        }
        val admission = TaskStartAdmission(
            saveTask = { rec ->
                write("task") { tasks[rec.id] = rec }
            },
            deleteTask = { id ->
                events += "rollback:task"
                tasks.remove(id)
            },
            saveAlias = { ext, internal, _ ->
                write("alias") { aliases[ext] = internal }
            },
            deleteAlias = { ext ->
                events += "rollback:alias"
                aliases.remove(ext)
            },
            bindIdempotency = { _, _, internal ->
                write("idempotency") { boundInternal = internal }
                true
            },
            clearIdempotency = { _, _, _ ->
                events += "rollback:idempotency"
                boundInternal = null
            },
        )
        // Alias failure -> no task/idempotency write, no side effect.
        failAt = "alias"
        assertThrowsIo {
            admission.admit(taskRecord(), "t_ext", "r_1", "key", t0)
        }
        assertFalse(sideEffectStarted)
        assertTrue(tasks.isEmpty())
        assertNull(boundInternal)
        assertTrue(aliases.isEmpty())

        // Task persistence failure after alias -> alias rolled back.
        events.clear(); failAt = "task"
        assertThrowsIo {
            admission.admit(taskRecord(), "t_ext", "r_1", "key", t0)
        }
        assertTrue(tasks.isEmpty())
        assertTrue(aliases.isEmpty())
        assertNull(boundInternal)
        assertEquals(listOf("alias", "task", "rollback:alias"), events)

        // Idempotency failure after alias/task -> both rolled back.
        events.clear(); failAt = "idempotency"
        assertThrowsIo {
            admission.admit(taskRecord(), "t_ext", "r_1", "key", t0)
        }
        assertTrue(tasks.isEmpty())
        assertTrue(aliases.isEmpty())
        assertNull(boundInternal)
        assertEquals(listOf("alias", "task", "idempotency", "rollback:task", "rollback:alias"), events)

        // Success writes in strict order and only then the workflow side effect may start.
        events.clear(); failAt = null
        val receipt = admission.admit(taskRecord(), "t_ext", "r_1", "key", t0)
        assertEquals(listOf("alias", "task", "idempotency"), events)
        assertNotNull(tasks["r_1"])
        assertEquals("r_1", aliases["t_ext"])
        assertEquals("r_1", boundInternal)
        sideEffectStarted = true
        assertTrue(sideEffectStarted)
        admission.rollback(receipt)
        assertTrue(tasks.isEmpty())
        assertTrue(aliases.isEmpty())
        assertNull(boundInternal)
    }

    @Test
    fun n3h01QueueDrainFailureMarksHeadTerminalAndNeverRequeuesOrRepeatsSideEffects() {
        val aliasStore = FailingAliasStore()
        val queue = McpTaskQueue(aliasStore = aliasStore, clock = { t0 })
        assertEquals(1, queue.enqueue(QueuedMcpTask(id = "t_q1", instruction = "自动化", submittedAt = t0), limit = 3))
        val sideEffects = AtomicInteger(0)
        val admission = TaskStartAdmission(
            saveTask = { rec -> throw IOException("task save failed") },
            deleteTask = {},
            saveAlias = { ext, int, now -> aliasStore.saveAlias(ext, int, now) },
            deleteAlias = { ext -> aliasStore.deleteAlias(ext) },
            bindIdempotency = { _, _, _ -> true },
            clearIdempotency = { _, _, _ -> },
        )
        var attempts = 0
        val started = queue.drain(
            isDeviceIdle = { true },
            start = { queued ->
                attempts++
                try {
                    admission.admit(taskRecord("r_run"), queued.id, "r_run", "idem", t0)
                    sideEffects.incrementAndGet()
                    McpQueueStart.Started("r_run")
                } catch (e: Throwable) {
                    McpQueueStart.Error(e.message ?: "failed")
                }
            },
        )
        assertEquals(0, started)
        assertEquals(1, attempts)
        assertEquals(0, sideEffects.get())
        assertTrue(queue.isEmpty())
        val terminal = queue.stateFor("t_q1", now = t0 + 1_000L)
        assertTrue(terminal is McpQueueState.Terminal)
        assertEquals("failed", (terminal as McpQueueState.Terminal).terminal.outcome.name.lowercase())
        // Next idle drain never re-executes the failed/started head.
        val second = queue.drain(isDeviceIdle = { true }, start = { attempts++; sideEffects.incrementAndGet(); McpQueueStart.Started("r_x") })
        assertEquals(0, second)
        assertEquals(1, attempts)
        assertEquals(0, sideEffects.get())

        // Alias persistence failure before workflow start: side effect never runs; queue removes head.
        val aliasFailStore = FailingAliasStore(failSave = true)
        val queue2 = McpTaskQueue(aliasStore = aliasFailStore, clock = { t0 })
        assertEquals(1, queue2.enqueue(QueuedMcpTask(id = "t_q2", instruction = "自动化", submittedAt = t0), limit = 3))
        val admissionWithAlias = TaskStartAdmission(
            saveTask = { rec -> tasksSaved += rec.id },
            deleteTask = { tasksSaved.remove(it) },
            saveAlias = { ext, int, now -> aliasFailStore.saveAlias(ext, int, now) },
            deleteAlias = { ext -> aliasFailStore.deleteAlias(ext) },
            bindIdempotency = { _, _, _ -> true },
            clearIdempotency = { _, _, _ -> },
        )
        var sideEffects2 = 0
        val started2 = queue2.drain(
            isDeviceIdle = { true },
            start = { queued ->
                try {
                    admissionWithAlias.admit(taskRecord("r_two"), queued.id, "r_two", "idem2", t0)
                    sideEffects2++
                    McpQueueStart.Started("r_two")
                } catch (e: Throwable) {
                    McpQueueStart.Error(e.message ?: "failed")
                }
            },
        )
        assertEquals(0, started2)
        assertEquals(0, sideEffects2)
        assertTrue(queue2.isEmpty())
        assertEquals(1, aliasFailStore.saveCalls)
        assertEquals(0, tasksSaved.size)
        val second2 = queue2.drain(isDeviceIdle = { true }, start = { sideEffects2++; McpQueueStart.Started("r_x") })
        assertEquals(0, second2)
        assertEquals(0, sideEffects2)
    }

    private val tasksSaved = mutableSetOf<String>()

    private fun assertThrowsIo(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected IOException")
        } catch (_: IOException) {
        }
    }

    @Test
    fun m09IdempotencyPersistsAcrossRestartAtomicOccupancyAndRollsBackWriteFailure() {
        val persistence = InMemoryMcpIdempotencyPersistence()
        val generated = AtomicInteger(0)
        val store1 = McpIdempotencyStore(
            clock = { t0 },
            persistence = persistence,
            idGenerator = { "t_reserved_${generated.incrementAndGet()}" },
        )
        val submits = AtomicInteger(0)
        var boundInternalId: String? = null
        val first = store1.runReserved(
            key = "idem-key",
            submit = { preferred ->
                assertNotNull(preferred)
                submits.incrementAndGet()
                // Production TaskEngine admission binds internal run id BEFORE side effects.
                assertTrue(store1.bindInternalId("idem-key", preferred!!, "r_internal_1"))
                boundInternalId = preferred
                "result:$preferred"
            },
            taskIdOf = { it.substringAfter(":") },
            findStatus = { null },
            onReuse = { taskId, _ -> "reuse:$taskId" },
            onUnavailable = { taskId -> "unavailable:$taskId" },
        )
        assertEquals("result:t_reserved_1", first)
        assertEquals(1, submits.get())
        val persisted = persistence.loadAll().single()
        assertEquals("idem-key", persisted.key)
        assertEquals("t_reserved_1", persisted.taskId)
        assertEquals("r_internal_1", persisted.internalId)
        assertEquals(t0 + 24 * 3600_000L, persisted.expiresAt)

        // Simulated process restart: new store loads same persistence; same key must reuse or report
        // unavailable, never call submit again.
        val store2 = McpIdempotencyStore(
            clock = { t0 + 60_000L },
            persistence = persistence,
            idGenerator = { error("must not allocate on reuse") },
        )
        var restartedStatus: McpTaskStatus? = null
        val reused = store2.runReserved(
            key = "idem-key",
            submit = { submits.incrementAndGet(); "should-not-run" },
            taskIdOf = { it },
            findStatus = { taskId ->
                if (taskId == "t_reserved_1") McpTaskStatus(
                    taskId = taskId, status = "succeeded", instruction = "自动化",
                    progressStep = 1, lastAction = null, app = null, summary = "ok",
                    error = null, errorCode = null, cancelReason = null,
                    pendingUserActionType = null, pendingUserMessage = null,
                    stepCount = 1, elapsedMs = 10, createdAt = t0, terminal = true,
                ).also { restartedStatus = it } else null
            },
            onReuse = { taskId, _ -> "reuse:$taskId" },
            onUnavailable = { taskId -> "unavailable:$taskId" },
        )
        assertEquals("reuse:t_reserved_1", reused)
        assertEquals("succeeded", restartedStatus?.status)
        assertEquals(1, submits.get())

        // Restart with cached terminal persisted -> reuse original terminal, never re-submit.
        val store3 = McpIdempotencyStore(clock = { t0 + 120_000L }, persistence = persistence)
        val cachedReuse = store3.runReserved(
            key = "idem-key",
            submit = { submits.incrementAndGet(); "should-not-run" },
            taskIdOf = { it },
            findStatus = { null },
            onReuse = { taskId, _ -> "reuse:$taskId" },
            onUnavailable = { taskId -> "unavailable:$taskId" },
        )
        assertEquals("reuse:t_reserved_1", cachedReuse)
        assertEquals(1, submits.get())

        // Restart where status is unavailable and no terminal was cached -> explicit unavailable.
        val noStatusPersistence = InMemoryMcpIdempotencyPersistence()
        noStatusPersistence.save(
            McpIdempotencyRecord(
                key = "unavailable-key",
                taskId = "t_unavailable",
                internalId = "r_unavailable",
                createdAt = t0,
                expiresAt = t0 + 24 * 3600_000L,
            ),
        )
        val store4 = McpIdempotencyStore(clock = { t0 + 120_000L }, persistence = noStatusPersistence)
        val unavailable = store4.runReserved(
            key = "unavailable-key",
            submit = { submits.incrementAndGet(); "should-not-run" },
            taskIdOf = { it },
            findStatus = { null },
            onReuse = { taskId, _ -> "reuse:$taskId" },
            onUnavailable = { taskId -> "unavailable:$taskId" },
        )
        assertEquals("unavailable:t_unavailable", unavailable)
        assertEquals(1, submits.get())

        // Occupancy save failure before submit: throws explicit persistence failure and never submits.
        val failingPersistence = FailingIdempotencyPersistence()
        val failureStore = McpIdempotencyStore(
            clock = { t0 },
            persistence = failingPersistence,
            idGenerator = { "t_fail_${generated.incrementAndGet()}" },
        )
        failingPersistence.failSave = true
        var failureSubmits = 0
        try {
            failureStore.runReserved(
                key = "fail-key",
                submit = { failureSubmits++; "bad" },
                taskIdOf = { it },
                findStatus = { null },
                onReuse = { _, _ -> "reuse" },
                onUnavailable = { "unavailable" },
            )
            throw AssertionError("expected persistence failure")
        } catch (_: McpIdempotencyPersistenceException) {
        }
        assertEquals(0, failureSubmits)

        // Binding internalId failure rolls back admission AND releases the reserved occupancy so a
        // clean retry can execute once without duplicate side effects.
        failingPersistence.failSave = false
        val bindFailureStore = McpIdempotencyStore(
            clock = { t0 },
            persistence = failingPersistence,
            idGenerator = { "t_bind_${generated.incrementAndGet()}" },
        )
        val tasks = mutableSetOf<String>()
        val aliases = mutableMapOf<String, String>()
        var sideEffects = 0
        var bindAttempts = 0
        val admission = TaskStartAdmission(
            saveTask = { rec -> tasks += rec.id },
            deleteTask = { tasks.remove(it) },
            saveAlias = { ext, int, _ -> aliases[ext] = int },
            deleteAlias = { aliases.remove(it) },
            bindIdempotency = { key, taskId, internalId ->
                // First admission write succeeds; force the next (binding) persistence save to fail.
                bindAttempts++
                if (bindAttempts == 1) failingPersistence.failSave = true
                bindFailureStore.bindInternalId(key, taskId, internalId)
            },
            clearIdempotency = { key, taskId, internalId ->
                bindFailureStore.clearInternalId(key, taskId, internalId)
            },
        )
        var retrySubmits = 0
        try {
            bindFailureStore.runReserved(
                key = "bind-key",
                submit = { preferred ->
                    retrySubmits++
                    admission.admit(taskRecord("r_bind"), preferred, "r_bind", "bind-key", t0)
                    sideEffects++
                    preferred!!
                },
                taskIdOf = { it },
                findStatus = { null },
                onReuse = { _, _ -> "reuse" },
                onUnavailable = { "unavailable" },
            )
            throw AssertionError("expected bind failure")
        } catch (_: McpIdempotencyPersistenceException) {
        }
        assertEquals(0, sideEffects)
        assertTrue(tasks.isEmpty())
        assertTrue(aliases.isEmpty())
        failingPersistence.failSave = false
        val retried = bindFailureStore.runReserved(
            key = "bind-key",
            submit = { preferred ->
                retrySubmits++
                admission.admit(taskRecord("r_bind"), preferred, "r_bind", "bind-key", t0)
                sideEffects++
                preferred!!
            },
            taskIdOf = { it },
            findStatus = { null },
            onReuse = { _, _ -> "reuse" },
            onUnavailable = { "unavailable" },
        )
        assertTrue(retried.startsWith("t_bind_"))
        assertEquals(2, retrySubmits) // first failed pre-side-effect attempt + one successful retry
        assertEquals(1, sideEffects)
        assertEquals(1, tasks.size)
        assertEquals(1, aliases.size)
        // 24h expiry frees the key and removes persisted record.
        val expiredStore = McpIdempotencyStore(
            clock = { t0 + 24 * 3600_000L + 1 },
            persistence = persistence,
            idGenerator = { "t_expired" },
        )
        var expiredSubmits = 0
        val expiredResult = expiredStore.runReserved(
            key = "idem-key",
            submit = { expiredSubmits++; "t_new" },
            taskIdOf = { it },
            findStatus = { null },
            onReuse = { taskId, _ -> "reuse:$taskId" },
            onUnavailable = { "unavailable:$it" },
        )
        assertEquals("t_new", expiredResult)
        assertEquals(1, expiredSubmits)

        // SQLite migration SQL (schema v10) is verifiable in JVM without Android SQLite runtime.
        assertEquals(10, AppDatabaseSchema.VERSION)
        val migration = AppDatabaseSchema.migrationSql(oldVersion = 6)
        assertEquals(4, migration.size)
        val ddl = migration.joinToString("\n")
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS mcp_idempotency"))
        listOf(
            "idem_key", "task_id", "internal_id", "created_at", "expires_at",
            "terminal_status", "terminal_json",
        ).forEach {
            assertTrue("missing column $it in $ddl", ddl.contains(it))
        }
        assertTrue(ddl.contains("idx_mcp_idempotency_task"))
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS task_compensations"))
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS app_metadata"))
        val v7Migration = AppDatabaseSchema.migrationSql(oldVersion = 7)
        assertEquals(3, v7Migration.size)
        assertTrue(v7Migration.joinToString("\n").contains("ALTER TABLE mcp_idempotency ADD COLUMN terminal_json"))
        assertTrue(v7Migration.joinToString("\n").contains("task_compensations"))
        assertTrue(v7Migration.joinToString("\n").contains("app_metadata"))
        val v8Migration = AppDatabaseSchema.migrationSql(oldVersion = 8)
        assertEquals(3, v8Migration.size)
        val v9Migration = AppDatabaseSchema.migrationSql(oldVersion = 9)
        assertEquals(1, v9Migration.size)
        assertTrue(v9Migration.joinToString("\n").contains("app_metadata"))
        assertTrue(AppDatabaseSchema.migrationSql(oldVersion = 10).isEmpty())
    }

    // ------------------------------------------------------------------
    // N3-H02
    // ------------------------------------------------------------------

    private fun liveSnapshot(packageName: String, pageText: String = "") = LiveScreenSnapshot(
        snapshotId = "A1",
        packageName = packageName,
        fingerprint = "fp",
        hasSensitiveField = false,
        secureBlocked = false,
        summary = "[界面快照] snapshot_id=A1 前台=$packageName $pageText",
    )

    @Test
    fun n3h02SelfScreenChooserTakeOverKeepsBlockingWithoutPackageUntilUserLeaves() = runBlocking {
        // Full chain: self screen (no snapshot) -> open_url -> chooser take_over block (package may
        // be blank/unknown) -> batch tracker -> takeOver begins -> chooser frame stays paused ->
        // user leaves chooser to receiver.
        val takeOverExecutor = object : LiveActionExecutor {
            override suspend fun execute(
                call: RealtimeToolCall,
                context: LiveToolContext,
                approvedByUser: Boolean,
            ): LiveExecutionResult {
                // Mirrors AgentLiveActionExecutor -> toLiveExecutionResult conversion when the
                // service returns ActionResult.TakeOver for a multi-receiver chooser.
                return toLiveExecutionResult(
                    ExternalToolOutcome(
                        ok = false,
                        status = LiveToolOutcome.STATUS_TAKE_OVER,
                        message = "存在多个可接收该链接的应用，已交给用户从系统选择器选择打开方式，自动操作已暂停",
                        blockedPackageName = "unknown",
                        dispatchedObserved = true,
                    ),
                    freshSnapshot = null,
                    selfFresh = false,
                )
            }
        }
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = takeOverExecutor,
            audit = { _, _, _, _ -> },
        )
        val outcome = bridge.handle(
            RealtimeToolCall("c1", "open_url", buildJsonObject { put("url", "https://example.com/page") }),
            LiveToolContext(settings = AppSettings(), snapshot = null, blockedCode = null),
        )
        assertEquals(LiveToolOutcome.STATUS_TAKE_OVER, outcome.status)
        assertFalse(outcome.ok)
        val block = outcome.block
        assertNotNull("take_over must carry an immutable LiveBlock", block)
        assertEquals(LiveToolOutcome.STATUS_TAKE_OVER, block!!.code)
        assertEquals(LiveBlock.UNKNOWN_PACKAGE, block.packageName)

        val tracker = LiveBatchTracker(selfPackage = "com.x177plus.droidcue")
        val observation = tracker.observe(outcome)
        assertEquals(LiveToolOutcome.STATUS_TAKE_OVER, observation.block?.code)
        assertEquals(LiveBlock.UNKNOWN_PACKAGE, observation.block?.packageName)

        val takeOver = LiveTakeOverState()
        takeOver.beginFromBlock(observation.block!!, now = 0L)
        assertTrue("take-over must activate even with unknown source package", takeOver.active)
        assertTrue(LiveTakeOverPolicy.blocksToolDispatch(takeOver.active))
        // Next frames: chooser visible -> still paused regardless of chooser package.
        val stillPaused = takeOver.observe(
            packageName = "android",
            windowPackages = listOf("android"),
            chooserUiHint = true,
            now = 100L,
        )
        assertTrue(stillPaused)
        assertTrue(takeOver.active)
        // Blank/unknown frame cannot clear a no-package block.
        assertTrue(takeOver.observe("", emptyList(), chooserUiHint = false, now = 200L))
        // Before the chooser was ever observed, an unrelated package keeps automation paused (fail closed).
        val unknownBase = LiveTakeOverState()
        unknownBase.begin("", now = 0L, receiverCandidates = listOf("com.example.browser"))
        assertTrue(unknownBase.observe("com.example.random", emptyList(), chooserUiHint = false, now = 50L))
        assertTrue(unknownBase.active)
        // After chooser was seen, selecting a known receiver candidate resumes automation.
        assertTrue(unknownBase.observe("android", listOf("android"), chooserUiHint = true, now = 100L))
        assertTrue("no-candidate receiver must stay paused (H5-06)", unknownBase.observe("com.example.other", listOf("com.example.other"), chooserUiHint = false, now = 150L))
        assertFalse(unknownBase.observe("com.example.browser", listOf("com.example.browser"), chooserUiHint = false, now = 200L))
        assertFalse(unknownBase.active)

        // H5-06 corrected contract: returning to a non-candidate source app after chooser stays
        // paused; only a frozen receiver candidate (or explicit release) resumes automation.
        val knownBase = LiveTakeOverState()
        knownBase.begin("com.example.origin", now = 0L, receiverCandidates = listOf("com.example.receiver"))
        assertTrue(knownBase.observe("android", listOf("android"), chooserUiHint = true, now = 50L))
        assertTrue(
            "non-candidate source must stay paused after chooser",
            knownBase.observe("com.example.origin", listOf("com.example.origin"), chooserUiHint = false, now = 100L),
        )
        assertTrue(knownBase.active)
        assertFalse(knownBase.observe("com.example.receiver", listOf("com.example.receiver"), chooserUiHint = false, now = 150L))
        assertFalse(knownBase.active)

        // No-package blocked context is respected by the bridge (never skipped as blank).
        val blockedContext = LiveToolContext(
            settings = AppSettings(),
            snapshot = null,
            blockedCode = LiveToolOutcome.STATUS_TAKE_OVER,
            blockedMessage = "等待选择器",
            blockedPackageName = "",
            block = LiveBlock(LiveToolOutcome.STATUS_TAKE_OVER, "等待选择器", ""),
        )
        val blockedOutcome = bridge.handle(
            RealtimeToolCall("c2", "tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 1) }),
            blockedContext,
        )
        assertFalse(blockedOutcome.ok)
        assertEquals(LiveToolOutcome.STATUS_TAKE_OVER, blockedOutcome.status)
        assertNotNull(blockedOutcome.block)

        // Empty package in the executor result still creates a take_over block via the bridge fallback.
        val emptyPackageOutcome = bridge.handle(
            RealtimeToolCall("c3", "open_url", buildJsonObject { put("url", "https://example.com/page") }),
            LiveToolContext(settings = AppSettings(), snapshot = null),
        )
        assertEquals(LiveToolOutcome.STATUS_TAKE_OVER, emptyPackageOutcome.status)
        val blankBlock = LiveBlock(LiveToolOutcome.STATUS_TAKE_OVER, "等待选择器", "")
        val blankTakeOver = LiveTakeOverState()
        blankTakeOver.beginFromBlock(blankBlock, now = 0L)
        assertTrue(blankTakeOver.active)
        assertTrue(blankTakeOver.observe("android", listOf("android"), chooserUiHint = true, now = 10L))
        // H5-06: unknown source with no receiver candidates never releases by ordinary package alone.
        assertTrue(blankTakeOver.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 20L, windowReadOk = true))
        assertFalse(blankTakeOver.observe("com.example.receiver", listOf("com.example.receiver"), false, now = 20L, windowReadOk = true, explicitRelease = true))
    }

    // ------------------------------------------------------------------
    // N-M01 / N3-M01 / N-M02 / N3-M02
    // ------------------------------------------------------------------

    @Test
    fun nm01AutomationTerminalRecordPersistsAfterDismissAndNeverTouchesNewerTask() {
        val workflow = WorkflowDefinition(id = "wf_1", name = "流程A", steps = listOf(WorkflowStep(type = "tap", label = "点击")))
        val step = TaskStepData(seq = 1, actor = "workflow", actionSummary = "点击", result = "success", elapsedMs = 12)
        val initial = TaskRecord(
            id = "rA", source = TaskSource.AUTOMATION.wire, instruction = "流程A",
            status = TaskStatus.RUNNING, createdAt = 10L, startedAt = 10L,
            workflowId = "wf_1", workflowVersion = 1, handling = "workflow",
        )
        val voice = listOf(VoiceLine("append", "append"))

        // 1) Dismissed between terminal publish and finalize: terminal record still persisted.
        run {
            val binding = TaskInstanceBinding()
            val hold = TaskAttentionHoldGate()
            var current: ActiveTaskState? = ActiveTaskState(
                id = "rA", instruction = "流程A", source = TaskSource.AUTOMATION,
                status = TaskStatus.NEEDS_USER, workflowId = "wf_1",
            )
            var record: TaskRecord? = initial
            val saved = mutableListOf<TaskRecord>()
            var drains = 0
            val finalizer = AutomationFinalizeCoordinator(
                binding = binding,
                attentionHold = hold,
                currentState = { current },
                updateCurrent = { current = it },
                updateRecord = { record = it },
                snapshotVoiceLines = { listOf(VoiceLine("live", "append")) },
                clearDeferredInstructions = {},
                saveTask = { saved += it },
                requestDrain = { drains++ },
            )
            binding.start("rA") {}
            // User dismisses the terminal UI before onFinished arrives.
            current = null
            hold.dismiss("rA")
            binding.finish("rA") {}
            val run = ActiveRunState(
                id = "rA", workflowId = "wf_1", workflowName = "流程A", workflowVersion = 1,
                triggerType = "instruction", manual = ManualRepeatSpec(),
                status = TaskStatus.NEEDS_USER, progress = "需要你处理", steps = listOf(step),
                resultSummary = "需要接管", error = "需要接管", errorCode = "needs_user",
                finishedAt = 99L,
            )
            finalizer.finish(
                run = run, workflow = workflow, instruction = "流程A",
                source = TaskSource.MCP, clientName = "mcp", sessionId = "s1",
                initialRecord = initial, runVoiceLines = voice,
            )
            val savedRec = saved.single()
            assertEquals("rA", savedRec.id)
            assertEquals(TaskStatus.NEEDS_USER, savedRec.status)
            assertEquals("needs_user", savedRec.errorCode)
            assertEquals(99L, savedRec.finishedAt)
            assertEquals(listOf(step), savedRec.steps)
            assertEquals(voice, savedRec.voiceTranscripts)
            assertEquals("workflow", savedRec.handling)
            assertNull(current)
            assertFalse("dismissed run must not re-arm hold", hold.isPaused())
            assertNull(hold.heldTaskId())
            assertEquals(1, drains)
        }

        // 2) Stale old callback after B started: saves A terminal record only; never touches B.
        run {
            val binding = TaskInstanceBinding()
            val hold = TaskAttentionHoldGate()
            var current: ActiveTaskState = ActiveTaskState(
                id = "rB", instruction = "任务B", source = TaskSource.MCP, status = TaskStatus.RUNNING,
            )
            var record: TaskRecord? = TaskRecord(id = "rB", source = TaskSource.MCP.wire, instruction = "任务B")
            val saved = mutableListOf<TaskRecord>()
            var clearedDeferred = 0
            var drains = 0
            val finalizer = AutomationFinalizeCoordinator(
                binding = binding,
                attentionHold = hold,
                currentState = { current },
                updateCurrent = { current = it },
                updateRecord = { record = it },
                snapshotVoiceLines = { listOf(VoiceLine("B-line", "instruction")) },
                clearDeferredInstructions = { clearedDeferred++ },
                saveTask = { saved += it },
                requestDrain = { drains++ },
            )
            binding.start("rB") {}
            val runA = ActiveRunState(
                id = "rA", workflowId = "wf_1", workflowName = "流程A", workflowVersion = 1,
                triggerType = "instruction", manual = ManualRepeatSpec(),
                status = TaskStatus.NEEDS_USER, progress = "需要你处理", steps = listOf(step),
                error = "A failed", errorCode = "needs_user", finishedAt = 50L,
            )
            finalizer.finish(
                run = runA, workflow = workflow, instruction = "流程A",
                source = TaskSource.MCP, clientName = "mcp", sessionId = null,
                initialRecord = initial, runVoiceLines = voice,
            )
            val savedRec = saved.single()
            assertEquals("rA", savedRec.id)
            assertEquals(TaskStatus.NEEDS_USER, savedRec.status)
            assertEquals(listOf(step), savedRec.steps)
            assertEquals(50L, savedRec.finishedAt)
            assertEquals("rB", current.id)
            assertEquals("rB", record?.id)
            assertEquals("rB", binding.activeTaskId())
            assertEquals(0, clearedDeferred)
            assertFalse("old A hold must not block B", hold.isPaused())
            assertEquals(1, drains)
        }

        // 3) Owned failure (hold not required) still clears deferred instructions and installs no hold.
        run {
            val binding = TaskInstanceBinding()
            val hold = TaskAttentionHoldGate()
            var current: ActiveTaskState? = ActiveTaskState(
                id = "rA", instruction = "流程A", source = TaskSource.AUTOMATION, status = TaskStatus.RUNNING,
            )
            var record: TaskRecord? = initial
            val saved = mutableListOf<TaskRecord>()
            var clearedDeferred = 0
            val finalizer = AutomationFinalizeCoordinator(
                binding = binding,
                attentionHold = hold,
                currentState = { current },
                updateCurrent = { current = it },
                updateRecord = { record = it },
                snapshotVoiceLines = { listOf(VoiceLine("live", "append")) },
                clearDeferredInstructions = { clearedDeferred++ },
                saveTask = { saved += it },
                requestDrain = {},
            )
            binding.start("rA") {}
            val failedRun = ActiveRunState(
                id = "rA", workflowId = "wf_1", workflowName = "流程A", workflowVersion = 1,
                triggerType = "instruction", manual = ManualRepeatSpec(),
                status = TaskStatus.FAILED, progress = "执行失败", steps = listOf(step),
                error = "boom", errorCode = "internal_error", finishedAt = 60L,
            )
            finalizer.finish(
                run = failedRun, workflow = workflow, instruction = "流程A",
                source = TaskSource.AUTOMATION, clientName = null, sessionId = null,
                initialRecord = initial, runVoiceLines = voice,
            )
            assertEquals(TaskStatus.FAILED, saved.single().status)
            assertEquals("boom", saved.single().error)
            assertEquals("rA", current?.id)
            assertEquals(TaskStatus.FAILED, current?.status)
            assertEquals("rA", record?.id)
            assertEquals(1, clearedDeferred)
            assertFalse(hold.isPaused())
        }
    }

    @Test
    fun n3m01NewInstanceInvalidatesOldTerminalToken() {
        val gate = TaskAttentionHoldGate()
        val oldToken = gate.beginTerminal("rA")
        // B starts and clears/invalidates old tokens.
        gate.clearHold()
        assertFalse(gate.installHold(oldToken, requiresHold = true))
        assertFalse(gate.isPaused())
        assertNull(gate.heldTaskId())
        val token2 = gate.beginTerminal("rB")
        gate.invalidateTerminalTokens()
        assertFalse(gate.installHold(token2, requiresHold = true))
        assertFalse(gate.isPaused())
        val token3 = gate.beginTerminal("rC")
        assertTrue(gate.installHold(token3, requiresHold = true))
        assertTrue(gate.isPaused())
        assertEquals("rC", gate.heldTaskId())
    }

    @Test
    fun nm02AppendAfterFinishLockIsRejectedAndAcceptedAppendIsIncludedInSnapshot() {
        val binding = TaskInstanceBinding()
        binding.start("rA") {}
        assertEquals(
            true,
            binding.commitAppend("rA") {
                binding.appendExtra("rA", "first-append")
                true
            },
        )
        val finishEntered = CountDownLatch(1)
        val releaseFinish = CountDownLatch(1)
        var snapshotLine: String? = null
        val finisher = Thread {
            binding.finish("rA") {
                finishEntered.countDown()
                if (!releaseFinish.await(5, TimeUnit.SECONDS)) error("finish timeout")
                snapshotLine = binding.consumeExtra("rA")
                Unit
            }
        }
        finisher.start()
        assertTrue(finishEntered.await(5, TimeUnit.SECONDS))
        val appendResult = AtomicReference<Boolean?>()
        val lateAppender = Thread {
            appendResult.set(
                binding.commitAppend("rA") {
                    binding.appendExtra("rA", "late-append")
                    true
                },
            )
        }
        lateAppender.start()
        Thread.sleep(80)
        assertTrue("append must wait for the finalizer's instance lock", lateAppender.isAlive)
        releaseFinish.countDown()
        finisher.join(5_000)
        lateAppender.join(5_000)
        assertEquals("first-append", snapshotLine)
        // commitAppend returns null once the instance finished; TaskEngine maps null to accepted=false.
        assertNull(appendResult.get())
        assertNull(binding.activeTaskId())
        assertNull(binding.consumeExtra("rA"))
    }

    @Test
    fun n3m02CancelByTaskIdFreezesJobAndConfirmationAndNeverCancelsSuccessorB() = runBlocking {
        val binding = TaskInstanceBinding()
        val manager = ConfirmationManager()
        var current: ActiveTaskState? = ActiveTaskState(
            id = "t_A", instruction = "任务A", source = TaskSource.MCP, status = TaskStatus.RUNNING,
        )
        val jobA = Job()
        val jobB = Job()
        val aThread = Thread {
            runBlocking {
                manager.request(
                    confirmationRequest(timeoutMs = 60_000L, taskId = "t_A"),
                    cancelCheck = { false },
                )
            }
        }
        aThread.start()
        waitUntil(2_000L) { manager.pending.value?.taskId == "t_A" }
        val aPendingInstance = manager.pending.value!!.instanceId
        binding.start("t_A") {}
        binding.attachJob("t_A", jobA)

        var bChoice: ConfirmationChoice? = null
        var bThread: Thread? = null
        var workflowCancelExpected: String? = null
        var jobCancelCalls = 0
        var serviceUpdatedId: String? = null
        val controller = TaskCancellationController(
            binding = binding,
            confirmationManager = manager,
            currentState = { current },
            markCancelling = { cur, source ->
                current = cur.copy(progress = "正在终止…", cancelReason = source)
            },
            cancelJob = { job ->
                jobCancelCalls++
                job?.cancel()
            },
            cancelWorkflow = { expectedId, _ ->
                workflowCancelExpected = expectedId
            },
            onServiceUpdate = { expectedId, _ -> serviceUpdatedId = expectedId },
        )
        controller.afterValidationHook = {
            // Interleave: A finishes, queue starts B (new job + new confirmation request).
            binding.finish("t_A") {}
            current = ActiveTaskState(
                id = "t_B", instruction = "任务B", source = TaskSource.MCP, status = TaskStatus.RUNNING,
            )
            binding.start("t_B") {}
            binding.attachJob("t_B", jobB)
            bThread = Thread {
                runBlocking {
                    bChoice = manager.request(
                        confirmationRequest(timeoutMs = 60_000L, taskId = "t_B"),
                        cancelCheck = { false },
                    )
                }
            }.also { it.start() }
            waitUntil(2_000L) { manager.pending.value?.taskId == "t_B" }
        }
        assertTrue(controller.cancelExact("t_A", "mcp_stop"))
        assertEquals(1, jobCancelCalls)
        assertEquals("cancel update must stay bound to exact A instance", "t_A", serviceUpdatedId)
        assertTrue(jobA.isCancelled)
        assertTrue("B job must stay active", jobB.isActive)
        assertNull(workflowCancelExpected)
        // B's confirmation remains pending and approvable; A was superseded by B installation.
        val bPending = manager.pending.value
        assertNotNull(bPending)
        assertEquals("t_B", bPending?.taskId)
        assertTrue(bPending!!.instanceId != aPendingInstance)
        assertTrue(manager.approve(instanceId = bPending.instanceId))
        bThread?.join(5_000)
        aThread.join(5_000)
        assertEquals(ConfirmationChoice.APPROVED, bChoice)
        // B's state/record/job untouched by stale A cancellation markers.
        assertEquals("t_B", current?.id)
        assertEquals("t_B", binding.activeTaskId())
        assertEquals(jobB, binding.jobFor("t_B"))
        assertTrue(jobB.isActive)

        // Workflow cancellation path passes the expected run id to WorkflowRunner.cancel.
        val wfBinding = TaskInstanceBinding()
        val wfCurrent = ActiveTaskState(
            id = "r_A",
            instruction = "流程A",
            source = TaskSource.MCP,
            status = TaskStatus.RUNNING,
            workflowId = "wf_1",
        )
        var wfCurrentVar: ActiveTaskState = wfCurrent
        val wfController = TaskCancellationController(
            binding = wfBinding,
            confirmationManager = manager,
            currentState = { wfCurrentVar },
            markCancelling = { cur, source -> wfCurrentVar = cur.copy(cancelReason = source) },
            cancelJob = { throw AssertionError("workflow cancel must not cancel TaskEngine job") },
            cancelWorkflow = { expectedId, _ -> workflowCancelExpected = expectedId },
            onServiceUpdate = { _, _ -> },
        )
        wfBinding.start("r_A") {}
        assertTrue(wfController.cancelExact("r_A", "mcp_stop"))
        assertEquals("r_A", workflowCancelExpected)
        // Different expected id is rejected without touching anything.
        assertFalse(wfController.cancelExact("r_other", "mcp_stop"))
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms")
    }
}
