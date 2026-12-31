package dev.droidcue.app

import dev.droidcue.app.agent.AgentLoopState
import dev.droidcue.app.agent.AgentTaskBudget
import dev.droidcue.app.context.ContextAction
import dev.droidcue.app.context.ContextActionCodec
import dev.droidcue.app.context.ContextActivePreempt
import dev.droidcue.app.context.ContextFusion
import dev.droidcue.app.context.ContextIdleResult
import dev.droidcue.app.context.ContextInjector
import dev.droidcue.app.context.ContextInstructionResolver
import dev.droidcue.app.context.ContextIntent
import dev.droidcue.app.context.ContextIntentHeuristics
import dev.droidcue.app.context.ContextIntentLabels
import dev.droidcue.app.context.ContextRouteKind
import dev.droidcue.app.context.ContextSanitizer
import dev.droidcue.app.context.ContextState
import dev.droidcue.app.context.ContextStateCodec
import dev.droidcue.app.context.ContextStatePersistence
import dev.droidcue.app.context.ContextStateRepository
import dev.droidcue.app.context.ContextStatus
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.LiveInstructionIntent
import dev.droidcue.app.task.LiveIntentHeuristics
import dev.droidcue.app.task.TaskPauseGate
import dev.droidcue.app.voice.VoiceCommandRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ContextPauseReviewFixPolicyTest {
    private fun contextState(
        goal: String = "点击 A",
        taskId: String = "t1",
        updatedAt: Long = 1_000L,
        epoch: Long = 7L,
    ) = ContextState(
        goal = goal,
        originGoal = goal,
        status = ContextStatus.SUCCEEDED,
        taskId = taskId,
        dataEpoch = epoch,
        updatedAt = updatedAt,
    )

    private fun step(
        tool: String,
        args: String,
        summary: String,
        result: String = "success",
        error: String? = null,
        seq: Int = 1,
    ) = TaskStepData(
        seq = seq,
        actor = "ai",
        actionJson = """{"tool":"$tool","args":$args}""",
        actionSummary = summary,
        targetSummary = "com.example.app",
        precheck = "",
        postcheck = "",
        result = result,
        error = error,
    )

    private fun confirmationRequest(
        timeoutMs: Long = 120L,
        deadlineAtMs: Long? = null,
    ) = ConfirmationRequest(
        title = "确认",
        targetApp = "设置",
        action = "删除",
        objectText = "文件",
        riskLabel = "删除",
        riskNote = "确认",
        timeoutMs = timeoutMs,
        deadlineAtMs = deadlineAtMs,
    )

    @Test
    fun budgetWithoutPauseGateKeepsLegacyClockReadCount() {
        var reads = 0
        val now = 1_000L
        val budget = AgentTaskBudget(
            maxDurationMs = 10_000L,
            maxActions = 30,
            clock = { reads++; now },
            deadlineAtMs = 5_000L,
        )
        assertEquals(1, reads)
        assertEquals(5_000L, budget.deadlineElapsedMs)
        assertEquals("deadlineElapsedMs must not read the clock without a pause gate", 1, reads)
        assertEquals(4_000L, budget.remainingMs())
        assertEquals("remainingMs reads the clock exactly once", 2, reads)
        assertEquals(4_000L, budget.confirmationTimeoutMs(60_000L))
        assertEquals(3, reads)
        assertFalse(budget.expired())
        assertEquals(4, reads)
    }

    @Test
    fun pausedConfirmationFreezesTimeoutAndResumesWithRemainingTime() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(0L)
        val gate = TaskPauseGate { now.get() }
        val manager = ConfirmationManager { now.get() }
        manager.attachPauseGate(gate)
        val waiter = async(Dispatchers.Default) {
            manager.request(confirmationRequest(timeoutMs = 120L, deadlineAtMs = 400L))
        }
        val pending = withTimeout(2_000L) { manager.pending.first { it != null } }!!
        assertTrue(gate.pause())
        now.set(20 * 60 * 1000L)
        Thread.sleep(250L)
        assertTrue("paused confirmation must not time out", manager.hasPending())
        assertEquals(pending.instanceId, manager.pending.value?.instanceId)
        assertEquals("remaining time stays frozen while paused", 120L, manager.remainingMs())
        assertTrue(gate.resume())
        assertEquals("remaining active time continues after resume", 120L, manager.remainingMs())
        assertTrue("approval after a long pause must still succeed", manager.approve(instanceId = pending.instanceId))
        assertEquals(ConfirmationChoice.APPROVED, withTimeout(2_000L) { waiter.await() })
    }

    @Test
    fun pausedConfirmationTimesOutAfterResumeWhenActiveTimeRunsOut() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(0L)
        val gate = TaskPauseGate { now.get() }
        val manager = ConfirmationManager { now.get() }
        manager.attachPauseGate(gate)
        val waiter = async(Dispatchers.Default) { manager.request(confirmationRequest(timeoutMs = 80L)) }
        withTimeout(2_000L) { manager.pending.first { it != null } }
        assertTrue(gate.pause())
        now.set(10 * 60 * 1000L)
        Thread.sleep(150L)
        assertTrue("paused confirmation must remain pending", manager.hasPending())
        assertTrue(gate.resume())
        // Simulate the remaining active time elapsing after resume.
        now.addAndGet(1_000L)
        assertEquals(ConfirmationChoice.TIMEOUT, withTimeout(2_000L) { waiter.await() })
        assertNull(manager.pending.value)
    }

    @Test
    fun sanitizerMasksConnectorSecretsKeywordDigitsAndTypeText() {
        for ((raw, secret) in listOf(
            "密码是hunter2" to "hunter2",
            "password is hunter2" to "hunter2",
            "验证码为1234" to "1234",
            "验证码1234" to "1234",
            "OTP 4321" to "4321",
            "把密码设为hunter2" to "hunter2",
            "把密码设为abc123" to "abc123",
            "密码设成abc123" to "abc123",
            "密码设成X" to "X",
            "设置密码为hunter2" to "hunter2",
            "set password to hunter2" to "hunter2",
            "password is set to hunter2" to "hunter2",
            "密码：hunter2" to "hunter2",
        )) {
            val cleaned = ContextSanitizer.clean(raw, 120)
            assertFalse("secret leaked from $raw: $cleaned", cleaned.contains(secret))
            assertTrue("secret must be masked: $cleaned", cleaned.contains("***"))
        }
        val pinArgs = buildJsonObject { put("text", "1234") }
        assertEquals("***", ContextActionCodec.extractArgs("type", pinArgs)["text"])
        assertEquals("***", ContextSanitizer.redactInputText("1234", null))
        assertEquals("***", ContextSanitizer.redactInputText("hunter2", null, sensitiveContext = true))
        val secretTypeArgs = buildJsonObject { put("text", "hunter2") }
        val brief = ContextActionCodec.briefFromToolCall(
            "type",
            secretTypeArgs,
            actionSummary = "输入密码",
            target = null,
        )
        assertNotNull(brief)
        assertFalse(brief!!.contains("hunter2"))
        assertTrue(brief.contains("***"))
        val targetBrief = ContextActionCodec.briefFromToolCall(
            "type",
            secretTypeArgs,
            target = "验证码输入框",
        )
        assertFalse(targetBrief!!.contains("hunter2"))
        val noTargetTypeArgs = buildJsonObject { put("text", "hunter2") }
        assertEquals("***", ContextActionCodec.extractArgs("type", noTargetTypeArgs)["text"])
        assertEquals("***", ContextActionCodec.extractArgs("type", noTargetTypeArgs, actionSummary = "type")["text"])
        assertEquals("***", ContextActionCodec.extractArgs("type", noTargetTypeArgs, target = "搜索框")["text"])
        val noTargetBrief = ContextActionCodec.briefFromToolCall("type", noTargetTypeArgs, actionSummary = "type")
        assertNotNull(noTargetBrief)
        assertFalse(noTargetBrief!!.contains("hunter2"))
        assertTrue(noTargetBrief.contains("***"))
        assertEquals("***", ContextActionCodec.extractArgs("type", buildJsonObject { put("text", "X") })["text"])
        assertEquals("***", ContextSanitizer.redactTypedText("hunter2", null))
        assertEquals("***", ContextSanitizer.redactInputText("hunter2", null))
        val searchArgs = buildJsonObject { put("text", "天气") }
        assertEquals("天气", ContextActionCodec.extractArgs("type", searchArgs, target = "搜索框")["text"])
    }

    @Test
    fun secretVariantsAndTargetlessTypeTextNeverLeakIntoStateBlockOrLastResult() {
        val instructions = listOf(
            "把密码设为hunter2" to "hunter2",
            "把密码设为abc123" to "abc123",
            "密码设成abc123" to "abc123",
            "set password to hunter2" to "hunter2",
        )
        for ((instruction, secret) in instructions) {
            var stored: String? = null
            val persistence = object : ContextStatePersistence {
                override fun load(): String? = stored
                override fun save(payload: String, updatedAt: Long) {
                    stored = payload
                }
                override fun clear() {
                    stored = null
                }
            }
            var now = 1_000L
            val repo = ContextStateRepository(persistence = persistence, clock = { now }, epochProvider = { 7L })
            val begin = repo.beginTask("t_variant", instruction, "app", null, 7L, false, null, null, now)!!
            assertFalse("goal leaked $secret from $instruction: ${begin.goal}", begin.goal.contains(secret))
            assertFalse("originGoal leaked $secret from $instruction: ${begin.originGoal}", begin.originGoal.contains(secret))
            assertTrue("goal must contain mask: ${begin.goal}", begin.goal.contains("***"))
            assertFalse("db payload leaked $secret from $instruction", stored.orEmpty().contains(secret))
        }

        var stored: String? = null
        val persistence = object : ContextStatePersistence {
            override fun load(): String? = stored
            override fun save(payload: String, updatedAt: Long) {
                stored = payload
            }
            override fun clear() {
                stored = null
            }
        }
        var now = 1_000L
        val repo = ContextStateRepository(persistence = persistence, clock = { now }, epochProvider = { 7L })
        val instruction = "把密码设为hunter2"
        val begin = repo.beginTask("t_type", instruction, "app", null, 7L, false, null, null, now)!!
        assertFalse(begin.goal.contains("hunter2"))
        assertFalse(begin.originGoal.contains("hunter2"))
        val fused = repo.fuseStep(
            taskId = "t_type",
            instruction = instruction,
            source = "app",
            sessionId = null,
            epoch = 7L,
            step = step(
                tool = "type",
                args = """{"text":"hunter2"}""",
                summary = "输入文本",
            ),
            screen = null,
            now = ++now,
        )!!
        assertEquals("***", fused.lastAction?.args?.get("text"))
        assertEquals("***", fused.anchors.lastInput?.text)
        val encoded = ContextStateCodec.encode(fused)
        assertFalse(encoded.contains("hunter2"))
        assertFalse(stored.orEmpty().contains("hunter2"))
        val adjustBlock = ContextInjector.build(fused, ContextIntent.ADJUST_ACTION, now, 7L, null)!!
        val modifyBlock = ContextInjector.build(fused, ContextIntent.MODIFY_INSTRUCTION, now, 7L, null)!!
        assertFalse(adjustBlock.contains("hunter2"))
        assertFalse(modifyBlock.contains("hunter2"))
        val brief = ContextActionCodec.briefFromToolCall(
            "type",
            buildJsonObject { put("text", "hunter2") },
            actionSummary = "输入文本",
        )
        assertNotNull(brief)
        assertFalse(brief!!.contains("hunter2"))
        assertTrue(brief.contains("***"))
        val loopState = AgentLoopState()
        loopState.recordSuccess("输入文本", actionDetail = brief)
        val lastResult = loopState.lastResult.orEmpty()
        assertFalse("lastResult leaked hunter2: $lastResult", lastResult.contains("hunter2"))
        assertTrue("lastResult must contain mask: $lastResult", lastResult.contains("***"))
    }

    @Test
    fun pausedConfirmationParksOnPauseGateWithoutTightPolling() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(0L)
        val clockReads = AtomicInteger(0)
        val gate = TaskPauseGate { now.get() }
        val manager = ConfirmationManager {
            clockReads.incrementAndGet()
            now.get()
        }
        manager.attachPauseGate(gate)
        val waiter = async(Dispatchers.Default) { manager.request(confirmationRequest(timeoutMs = 10L)) }
        val pending = withTimeout(2_000L) { manager.pending.first { it != null } }!!
        assertTrue(gate.pause())
        now.set(60 * 60 * 1000L)
        Thread.sleep(100L)
        val readsBefore = clockReads.get()
        Thread.sleep(300L)
        assertTrue("paused confirmation must remain pending", manager.hasPending())
        assertEquals(pending.instanceId, manager.pending.value?.instanceId)
        val readsDuringPause = clockReads.get() - readsBefore
        assertTrue("paused confirmation must not poll, reads=$readsDuringPause", readsDuringPause <= 2)
        assertTrue(gate.resume())
        now.addAndGet(1_000L)
        assertEquals(ConfirmationChoice.TIMEOUT, withTimeout(2_000L) { waiter.await() })
        assertNull(manager.pending.value)
    }

    @Test
    fun secretsNeverEnterGoalArgsLastResultBlockOrDbPayload() {
        var stored: String? = null
        val persistence = object : ContextStatePersistence {
            override fun load(): String? = stored
            override fun save(payload: String, updatedAt: Long) {
                stored = payload
            }
            override fun clear() {
                stored = null
            }
        }
        var now = 1_000L
        val repo = ContextStateRepository(persistence = persistence, clock = { now }, epochProvider = { 7L })
        val begin = repo.beginTask("t1", "密码是hunter2", "app", null, 7L, false, null, null, now)!!
        assertEquals("密码***", begin.goal)
        assertEquals("密码***", begin.originGoal)
        assertFalse(stored.orEmpty().contains("hunter2"))
        val fused = repo.fuseStep(
            taskId = "t1",
            instruction = "密码是hunter2",
            source = "app",
            sessionId = null,
            epoch = 7L,
            step = step(
                tool = "type",
                args = """{"text":"hunter2"}""",
                summary = "在验证码输入框输入「验证码」",
            ),
            screen = null,
            now = ++now,
        )!!
        assertEquals("***", fused.lastAction?.args?.get("text"))
        assertEquals("***", fused.anchors.lastInput?.text)
        assertFalse(ContextStateCodec.encode(fused).contains("hunter2"))
        assertFalse(stored.orEmpty().contains("hunter2"))
        val block = ContextInjector.build(fused, ContextIntent.ADJUST_ACTION, now, 7L, null)!!
        assertFalse(block.contains("hunter2"))
        val pinBrief = ContextActionCodec.briefFromToolCall(
            "type",
            buildJsonObject { put("text", "1234") },
        )!!
        assertFalse(pinBrief.contains("1234"))
        assertEquals("***", ContextSanitizer.clean("password is hunter2", 80).substringAfter("password"))
    }

    @Test
    fun idleHeuristicsDoNotHijackNewTasksAndRetryOutranksModify() {
        assertNull(ContextIntentHeuristics.decide("打开设置，把亮度改成最高"))
        assertNull(ContextIntentHeuristics.decide("把微信签名改成明天见"))
        assertNull(ContextIntentHeuristics.decide("打开笔记，正文写明天见"))
        assertEquals(ContextIntent.MODIFY_INSTRUCTION, ContextIntentHeuristics.decide("不是这个"))
        assertEquals(ContextIntent.MODIFY_INSTRUCTION, ContextIntentHeuristics.decide("内容写明天见"))
        assertEquals(ContextIntent.MODIFY_INSTRUCTION, ContextIntentHeuristics.decide("改成发给李四"))
        assertEquals(ContextIntent.RETRY_TASK, ContextIntentHeuristics.decide("重试，不是这个"))

        val state = contextState()
        val resolver = ContextInstructionResolver(
            stateProvider = { state },
            clock = { 4_000L },
            epochProvider = { 7L },
            screenProvider = { null },
        )
        for (text in listOf("打开设置，把亮度改成最高", "把微信签名改成明天见", "打开笔记，正文写明天见")) {
            val sync = resolver.resolveIdleSync(text)
            assertFalse(
                "$text must not be T2 continuation: $sync",
                sync is ContextIdleResult.Decided && sync.decision.kind == ContextRouteKind.CONTINUATION,
            )
            assertEquals(ContextRouteKind.NEW_TASK, resolver.resolveIdleConservative(text).kind)
        }
        val retry = runBlocking { resolver.resolveIdle("重试，不是这个") }
        assertEquals(ContextRouteKind.CONTINUATION, retry.kind)
        assertEquals(ContextIntent.RETRY_TASK, retry.intent)
    }

    @Test
    fun activePreemptOnlyAllowsIndependentCommands() {
        val state = contextState(goal = "打开聊天")
        val resolver = ContextInstructionResolver(
            stateProvider = { state },
            clock = { 4_000L },
            epochProvider = { 7L },
            screenProvider = { null },
        )
        for (text in listOf("点击登录", "点击发送", "点右上角那个", "取消")) {
            assertNull("$text must not T0-preempt the active task", resolver.activePreempt(text))
        }
        for (text in listOf("打开设置", "返回桌面", "截屏", "右滑一页")) {
            assertTrue("expected Replace for $text", resolver.activePreempt(text) is ContextActivePreempt.Replace)
        }
        val stackState = contextState(goal = "打开聊天").copy(
            screen = dev.droidcue.app.context.ContextScreen(
                packageName = "com.example.app",
                pageKey = "page-1",
                appStack = listOf("com.example.app", "com.example.prev"),
                screenVersion = "1:1",
            ),
        )
        val previous = ContextInstructionResolver(
            stateProvider = { stackState },
            clock = { 4_000L },
            epochProvider = { 7L },
            screenProvider = { null },
        ).activePreempt("返回上一个软件") as ContextActivePreempt.Replace
        assertEquals("com.example.prev", previous.previousPackage)
    }

    @Test
    fun pauseVocabularyCoversBareWordsAndLongCorrectionsStayAppend() {
        for (word in listOf("等等", "先别", "停止一下", "停下一下", "停一下", "等一下")) {
            assertTrue("expected pause: $word", VoiceCommandRouter.matchPause(word, isFinal = true))
            assertFalse(VoiceCommandRouter.matchPause(word, isFinal = false))
            assertEquals(VoiceCommandRouter.ControlCommand.PAUSE, VoiceCommandRouter.classify(word, true))
            assertNull("bare pause word must not be append: $word", LiveIntentHeuristics.decide("打开设置", word))
        }
        assertFalse(VoiceCommandRouter.matchPause("先别发送", true))
        assertFalse(VoiceCommandRouter.matchPause("等一下，先别发送", true))
        assertEquals(
            LiveInstructionIntent.CONTINUE_CURRENT,
            LiveIntentHeuristics.decide("打开 OrbDrop，给 D1159 发消息：你好", "先别发送")?.intent,
        )
        assertEquals(
            LiveInstructionIntent.CONTINUE_CURRENT,
            LiveIntentHeuristics.decide("打开 OrbDrop，给 D1159 发消息：你好", "等一下，先别发送")?.intent,
        )
        assertTrue(VoiceCommandRouter.matchResume("恢复一下", true))
        assertEquals(VoiceCommandRouter.ControlCommand.RESUME, VoiceCommandRouter.classify("恢复一下", true))
        assertEquals(ContextIntent.CONTINUE_TASK, ContextIntentHeuristics.decide("恢复一下"))
        for (text in listOf("点击登录", "取消")) {
            assertTrue(
                "$text must stay append/classifier while active",
                LiveIntentHeuristics.decide("打开设置", text)?.intent != LiveInstructionIntent.NEW_TASK,
            )
        }
    }

    @Test
    fun successStepClearsFailureActionAndRenderFailureRequiresFailedAction() {
        val base = contextState(goal = "点击 A", taskId = "t1").copy(status = ContextStatus.RUNNING)
        val failed = ContextFusion.fuseStep(
            base,
            taskId = "t1",
            step = step("tap", """{"x":500,"y":600}""", "点击「A」", result = "failed", error = "未找到目标"),
            screen = null,
            now = 1_100L,
        )
        assertEquals("failed", failed.lastFailureAction?.result)
        val recovered = ContextFusion.fuseStep(
            failed,
            taskId = "t1",
            step = step("tap", """{"x":500,"y":600}""", "点击「A」", result = "success", seq = 2),
            screen = null,
            now = 1_200L,
        )
        assertNull("successful step must clear the failure action", recovered.lastFailureAction)
        assertNull(recovered.lastFailure)
        val terminal = ContextFusion.fuseTerminal(
            ContextState(
                goal = "点击 A",
                originGoal = "点击 A",
                status = ContextStatus.RUNNING,
                taskId = "t2",
                dataEpoch = 7L,
                updatedAt = 1_000L,
                lastAction = ContextAction(
                    tool = "tap",
                    args = mapOf("x" to "500"),
                    target = "A",
                    result = ContextAction.RESULT_SUCCESS,
                ),
            ),
            taskId = "t2",
            status = TaskStatus.CANCELLED,
            errorCode = "live_replaced",
            error = "实时指令已替换",
            pending = null,
            screen = null,
            now = 2_000L,
        )
        val block = ContextInjector.build(terminal, ContextIntent.RETRY_TASK, 3_000L, 7L, null)!!
        assertFalse("successful action must never render as 失败动作", block.contains("失败动作："))
        assertTrue(block.contains("live_replaced"))
        assertTrue(block.contains("上次失败：错误="))
    }

    @Test
    fun launchAppPackageArgumentKeepsFullPackageName() {
        val args = buildJsonObject {
            put("app", "启动器")
            put("package", "com.huawei.android.launcher")
        }
        val extracted = ContextActionCodec.extractArgs("launch_app", args)
        assertEquals("com.huawei.android.launcher", extracted["package"])
        val state = contextState().copy(
            lastAction = ContextAction(tool = "launch_app", args = extracted, result = ContextAction.RESULT_SUCCESS),
        )
        val decoded = ContextStateCodec.decode(ContextStateCodec.encode(state))!!
        assertEquals("com.huawei.android.launcher", decoded.lastAction?.args?.get("package"))
    }

    @Test
    fun intentLabelChineseReasonsRoundTrip() {
        for (intent in ContextIntent.entries) {
            val label = ContextIntentLabels.of(intent)
            assertEquals(label, ContextIntentLabels.fromReason(label))
        }
        assertEquals("返回上一个应用", ContextIntentLabels.fromReason("previous_app"))
        assertEquals("返回上一个应用", ContextIntentLabels.fromReason("返回上一个应用"))
        assertEquals("已作为新任务", ContextIntentLabels.fromReason("standalone_command"))
    }

    @Test
    fun repositoryLoadFailureIsRetriedOnNextCall() {
        var attempts = AtomicInteger(0)
        val payload = ContextStateCodec.encode(contextState())
        val persistence = object : ContextStatePersistence {
            override fun load(): String? {
                if (attempts.incrementAndGet() == 1) throw IllegalStateException("transient")
                return payload
            }
            override fun save(payload: String, updatedAt: Long) = Unit
            override fun clear() = Unit
        }
        val repo = ContextStateRepository(persistence = persistence, clock = { 2_000L }, epochProvider = { 7L })
        assertNull(repo.current(2_000L))
        assertEquals("点击 A", repo.current(2_000L)?.goal)
        assertEquals(2, attempts.get())
    }
}
