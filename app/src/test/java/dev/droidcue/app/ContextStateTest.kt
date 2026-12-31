package dev.droidcue.app

import dev.droidcue.app.agent.AgentBatchCallResult
import dev.droidcue.app.agent.AgentLoopState
import dev.droidcue.app.agent.FastCommandKind
import dev.droidcue.app.agent.FastCommands
import dev.droidcue.app.agent.runAgentBatch
import dev.droidcue.app.context.ContextActionCodec
import dev.droidcue.app.context.ContextActivePreempt
import dev.droidcue.app.context.ContextBlockPolicy
import dev.droidcue.app.context.ContextContinuationPolicy
import dev.droidcue.app.context.ContextForegroundHistory
import dev.droidcue.app.context.ContextIdleResult
import dev.droidcue.app.context.ContextInjector
import dev.droidcue.app.context.ContextInstructionResolver
import dev.droidcue.app.context.ContextIntent
import dev.droidcue.app.context.ContextIntentClassifier
import dev.droidcue.app.context.ContextKeyPolicy
import dev.droidcue.app.context.ContextLimits
import dev.droidcue.app.context.ContextRouteKind
import dev.droidcue.app.context.ContextSanitizer
import dev.droidcue.app.context.ContextScreenPolicy
import dev.droidcue.app.context.ContextScreenSnapshot
import dev.droidcue.app.context.ContextState
import dev.droidcue.app.context.ContextStateCodec
import dev.droidcue.app.context.ContextStatePersistence
import dev.droidcue.app.context.ContextStateRepository
import dev.droidcue.app.context.ContextStatus
import dev.droidcue.app.context.PreviousAppPolicy
import dev.droidcue.app.context.RelativeInstructionPolicy
import dev.droidcue.app.context.StandaloneCommandPolicy
import dev.droidcue.app.context.buildContextIntentPrompt
import dev.droidcue.app.context.parseContextIntentAnswer
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.task.LiveInstructionIntent
import dev.droidcue.app.task.LiveIntentHeuristics
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextStateTest {
    private val epoch = 7L

    private fun screen(
        pkg: String = "com.example.app",
        pageKey: String = "page-1",
        stack: List<String> = listOf("com.example.app", "com.example.prev"),
        version: String = "1:1",
    ) = ContextScreenSnapshot(packageName = pkg, pageKey = pageKey, appStack = stack, screenVersion = version)

    private fun step(
        tool: String,
        args: String,
        summary: String,
        result: String = "success",
        error: String? = null,
        precheck: String = "snapshot S1 · page-1",
        targetSummary: String = "com.example.app",
    ) = TaskStepData(
        seq = 1,
        actor = "ai",
        actionJson = """{"tool":"$tool","args":$args}""",
        actionSummary = summary,
        targetSummary = targetSummary,
        precheck = precheck,
        postcheck = "",
        result = result,
        error = error,
    )

    private fun initial(instruction: String = "点击 A", taskId: String = "t1"): ContextState =
        ContextState(
            goal = instruction,
            originGoal = instruction,
            status = ContextStatus.RUNNING,
            taskId = taskId,
            dataEpoch = epoch,
            updatedAt = 1_000L,
            screen = screen().let {
                dev.droidcue.app.context.ContextScreen(
                    packageName = it.packageName,
                    pageKey = it.pageKey,
                    appStack = it.appStack,
                    screenVersion = it.screenVersion,
                )
            },
        )

    private fun failedSwipeState(): ContextState {
        val base = initial("向下滑动", "t_swipe")
        val failed = dev.droidcue.app.context.ContextFusion.fuseStep(
            base,
            taskId = "t_swipe",
            step = step(
                tool = "swipe",
                args = """{"snapshotId":"S1","x1":500,"y1":700,"x2":500,"y2":300,"durationMs":300}""",
                summary = "滑动屏幕",
                result = "failed",
                error = "snapshot_stale：界面已变化，未执行动作。",
            ),
            screen = screen(),
            now = 2_000L,
        )
        return dev.droidcue.app.context.ContextFusion.fuseTerminal(
            failed,
            taskId = "t_swipe",
            status = TaskStatus.FAILED,
            errorCode = "snapshot_stale",
            error = "snapshot_stale：界面已变化，未执行动作。",
            pending = null,
            screen = screen(),
            now = 2_500L,
        )
    }

    @Test
    fun fusionOverwritesAndInjectionIsBoundedAcrossTurnChain() {
        val begin1 = dev.droidcue.app.context.ContextFusion.beginIndependent(
            previous = null,
            taskId = "t1",
            instruction = "点击 A",
            source = "voice",
            sessionId = "live-1",
            epoch = epoch,
            now = 1_000L,
            screen = screen(),
        )
        val step1 = dev.droidcue.app.context.ContextFusion.fuseStep(
            begin1,
            taskId = "t1",
            step = step(
                tool = "tap",
                args = """{"snapshotId":"S1","x":500,"y":600,"elementId":12}""",
                summary = "点击「A」",
                precheck = "snapshot S1 · page-1",
            ),
            screen = screen(),
            now = 1_100L,
        )
        val terminal1 = dev.droidcue.app.context.ContextFusion.fuseTerminal(
            step1,
            taskId = "t1",
            status = TaskStatus.SUCCEEDED,
            errorCode = null,
            error = null,
            pending = null,
            screen = screen(),
            now = 1_200L,
        )
        val action1 = terminal1.lastAction ?: error("missing lastAction")
        assertEquals("tap", action1.tool)
        assertEquals("500", action1.args["x"])
        assertEquals("600", action1.args["y"])
        assertEquals("12", action1.args["elementId"])
        assertEquals("A", action1.target)
        assertEquals("点击 A", terminal1.goal)
        assertEquals("点击 A", terminal1.originGoal)
        assertEquals(ContextStatus.SUCCEEDED, terminal1.status)
        assertFalse("snapshotId must never be persisted", ContextStateCodec.encode(terminal1).contains("snapshotId"))

        val block2 = ContextInjector.build(
            terminal1,
            ContextIntent.ADJUST_ACTION,
            now = 2_000L,
            currentEpoch = epoch,
            currentScreen = screen(),
        ) ?: error("missing turn-2 block")
        assertTrue(block2.contains(ContextInjector.HEADER))
        assertTrue(block2.contains("点击 A"))
        assertTrue(block2.contains("tap("))
        assertTrue(block2.contains("x=500"))
        assertTrue(block2.contains("y=600"))

        val begin2 = dev.droidcue.app.context.ContextFusion.beginContinuation(
            previous = terminal1,
            taskId = "t2",
            instruction = "往下移一点再点一下",
            source = "voice",
            sessionId = "live-1",
            epoch = epoch,
            intent = ContextIntent.ADJUST_ACTION,
            now = 2_000L,
            screen = screen(),
        )
        assertTrue(begin2.goal.contains("点击 A"))
        assertTrue(begin2.goal.contains("往下移一点"))
        assertEquals("点击 A", begin2.originGoal)
        val step2 = dev.droidcue.app.context.ContextFusion.fuseStep(
            begin2,
            taskId = "t2",
            step = step(
                tool = "tap",
                args = """{"snapshotId":"S2","x":500,"y":660}""",
                summary = "点击「A」",
                precheck = "snapshot S2 · page-1",
            ),
            screen = screen(),
            now = 2_100L,
        )
        val terminal2 = dev.droidcue.app.context.ContextFusion.fuseTerminal(
            step2,
            taskId = "t2",
            status = TaskStatus.SUCCEEDED,
            errorCode = null,
            error = null,
            pending = null,
            screen = screen(),
            now = 2_200L,
        )
        assertEquals("660", terminal2.lastAction?.args?.get("y"))
        assertEquals("点击 A（往下移一点）", terminal2.goal)
        assertEquals("点击 A", terminal2.originGoal)

        val block3 = ContextInjector.build(
            terminal2,
            ContextIntent.ADJUST_ACTION,
            now = 3_000L,
            currentEpoch = epoch,
            currentScreen = screen(),
        ) ?: error("missing turn-3 block")
        assertTrue("turn-3 must see turn-2 coordinates", block3.contains("y=660"))
        assertFalse("turn-3 must not see turn-1 coordinates", block3.contains("y=600"))
        assertFalse("ADJUST block keeps only the fused goal, not originGoal", block3.contains("最初目标"))

        var current = terminal2
        repeat(30) { index ->
            val taskId = "tn_$index"
            val next = dev.droidcue.app.context.ContextFusion.beginContinuation(
                previous = current,
                taskId = taskId,
                instruction = "再往下移一点",
                source = "voice",
                sessionId = "live-1",
                epoch = epoch,
                intent = ContextIntent.ADJUST_ACTION,
                now = 4_000L + index,
                screen = screen(),
            )
            val moved = dev.droidcue.app.context.ContextFusion.fuseStep(
                next,
                taskId = taskId,
                step = step(
                    tool = "tap",
                    args = """{"snapshotId":"S_$index","x":500,"y":${600 + index + 1}}""",
                    summary = "点击「A」",
                    precheck = "snapshot S_$index · page-1",
                ),
                screen = screen(),
                now = 5_000L + index,
            )
            current = dev.droidcue.app.context.ContextFusion.fuseTerminal(
                moved,
                taskId = taskId,
                status = TaskStatus.SUCCEEDED,
                errorCode = null,
                error = null,
                pending = null,
                screen = screen(),
                now = 6_000L + index,
            )
        }
        val encoded30 = ContextStateCodec.encode(current)
        assertTrue("30-turn snapshot must stay bounded", encoded30.length <= ContextLimits.MAX_SERIALIZED_CHARS)
        assertEquals("630", current.lastAction?.args?.get("y"))
        assertFalse(encoded30.contains("\"600\""))
        assertTrue(encoded30.indexOf("600") < 0)
        val block30 = ContextInjector.build(
            current,
            ContextIntent.ADJUST_ACTION,
            now = 7_000L,
            currentEpoch = epoch,
            currentScreen = screen(),
        ) ?: error("missing block30")
        assertTrue(block30.length <= ContextLimits.MAX_BLOCK_CHARS)
        assertTrue(block30.contains("y=630"))
    }

    @Test
    fun failedSwipeAdjustIncludesFailureActionAndError() {
        val state = failedSwipeState()
        assertEquals(ContextStatus.FAILED, state.status)
        assertEquals("failed", state.lastAction?.result)
        assertEquals("swipe", state.lastFailureAction?.tool)
        assertEquals("500", state.lastFailureAction?.args?.get("x1"))
        assertEquals("700", state.lastFailureAction?.args?.get("y1"))
        assertEquals("300", state.lastFailureAction?.args?.get("durationMs"))
        assertTrue(state.lastFailure?.error.orEmpty().contains("snapshot_stale"))
        assertEquals("snapshot_stale", state.lastFailure?.errorCode)

        var classifierCalls = 0
        val resolver = ContextInstructionResolver(
            stateProvider = { state },
            clock = { 4_000L },
            epochProvider = { epoch },
            screenProvider = { screen() },
            classifier = { _, _ ->
                classifierCalls++
                ContextIntent.NEW_TASK
            },
        )
        val decision = runBlocking { resolver.resolveIdle("向下移一点再滑动一次") }
        assertEquals(0, classifierCalls)
        assertEquals(ContextRouteKind.CONTINUATION, decision.kind)
        assertEquals(ContextIntent.ADJUST_ACTION, decision.intent)
        assertEquals("调整上一步", decision.intentLabel)
        val block = decision.contextBlock ?: error("missing block")
        assertTrue(block.contains("swipe("))
        assertTrue(block.contains("x1=500"))
        assertTrue(block.contains("y1=700"))
        assertTrue(block.contains("x2=500"))
        assertTrue(block.contains("y2=300"))
        assertTrue(block.contains("snapshot_stale"))
        assertTrue(block.contains("禁止按旧坐标盲目回放"))

        // Failed tap + "点击一次" is an adjustment too, never a literal standalone tap.
        val baseTap = initial("点击 A", "t_tap")
        val failedTap = dev.droidcue.app.context.ContextFusion.fuseStep(
            baseTap,
            taskId = "t_tap",
            step = step(
                tool = "tap",
                args = """{"snapshotId":"S1","x":500,"y":600}""",
                summary = "点击坐标 (500,600)",
                result = "failed",
                error = "未找到目标",
            ),
            screen = screen(),
            now = 2_000L,
        )
        val tapState = dev.droidcue.app.context.ContextFusion.fuseTerminal(
            failedTap,
            taskId = "t_tap",
            status = TaskStatus.FAILED,
            errorCode = "target_not_found",
            error = "未找到目标",
            pending = null,
            screen = screen(),
            now = 2_500L,
        )
        val tapResolver = ContextInstructionResolver(
            stateProvider = { tapState },
            clock = { 4_000L },
            epochProvider = { epoch },
            screenProvider = { screen() },
        )
        val tapDecision = tapResolver.resolveIdleConservative("点击一次")
        assertEquals(ContextRouteKind.CONTINUATION, tapDecision.kind)
        assertEquals(ContextIntent.ADJUST_ACTION, tapDecision.intent)
        val tapBlock = tapDecision.contextBlock ?: error("missing tap block")
        assertTrue(tapBlock.contains("tap("))
        assertTrue(tapBlock.contains("x=500"))
        assertTrue(tapBlock.contains("y=600"))
        assertTrue(tapBlock.contains("未找到目标"))
    }

    @Test
    fun retryUsesOriginGoalFailureAndLastActionWithoutBlindReplay() {
        val base = initial("打开 OrbDrop", "t1")
        val step1 = dev.droidcue.app.context.ContextFusion.fuseStep(
            base,
            taskId = "t1",
            step = step(
                tool = "tap",
                args = """{"x":500,"y":600}""",
                summary = "点击「D1159」",
            ),
            screen = screen(),
            now = 1_100L,
        )
        val turned = dev.droidcue.app.context.ContextFusion.fuseTerminal(
            step1,
            taskId = "t1",
            status = TaskStatus.SUCCEEDED,
            errorCode = null,
            error = null,
            pending = null,
            screen = screen(),
            now = 1_200L,
        )
        val adjusted = dev.droidcue.app.context.ContextFusion.beginContinuation(
            previous = turned,
            taskId = "t2",
            instruction = "往下移一点",
            source = "voice",
            sessionId = "live-1",
            epoch = epoch,
            intent = ContextIntent.ADJUST_ACTION,
            now = 2_000L,
            screen = screen(),
        )
        val failedStep = dev.droidcue.app.context.ContextFusion.fuseStep(
            adjusted,
            taskId = "t2",
            step = step(
                tool = "tap",
                args = """{"x":500,"y":660}""",
                summary = "点击「D1159」",
                result = "failed",
                error = "动作已派发且结果未核实，禁止自动重放",
            ),
            screen = screen(),
            now = 2_100L,
        )
        val failedState = dev.droidcue.app.context.ContextFusion.fuseTerminal(
            failedStep,
            taskId = "t2",
            status = TaskStatus.FAILED,
            errorCode = "action_uncertain",
            error = "动作已派发且结果未核实，禁止自动重放",
            pending = null,
            screen = screen(),
            now = 2_200L,
        )
        assertTrue(failedState.lastFailure?.uncertain == true)
        assertTrue(failedState.lastAction?.uncertain == true)

        var classifierCalls = 0
        val resolver = ContextInstructionResolver(
            stateProvider = { failedState },
            clock = { 3_000L },
            epochProvider = { epoch },
            screenProvider = { screen() },
            classifier = { _, _ ->
                classifierCalls++
                ContextIntent.NEW_TASK
            },
        )
        val decision = runBlocking { resolver.resolveIdle("再执行一次") }
        assertEquals(0, classifierCalls)
        assertEquals(ContextRouteKind.CONTINUATION, decision.kind)
        assertEquals(ContextIntent.RETRY_TASK, decision.intent)
        assertEquals("重新执行", decision.intentLabel)
        assertEquals("t2", decision.continuedFromTaskId)
        val block = decision.contextBlock ?: error("missing block")
        assertTrue(block.contains("上一目标：打开 OrbDrop（往下移一点）"))
        assertTrue(block.contains("最初目标：打开 OrbDrop"))
        assertTrue(block.contains("tap("))
        assertTrue(block.contains("y=660"))
        assertTrue(block.contains("action_uncertain"))
        assertTrue(block.contains("禁止自动重放"))
        assertTrue(block.contains("重新观察当前屏幕"))
        assertTrue(ContextBlockPolicy.requiresVisualLoop("再执行一次"))
        assertFalse(StandaloneCommandPolicy.isStandalone("再执行一次"))
    }

    @Test
    fun independentCommandsNeverReadOrClassifyContext() {
        var classifierCalls = 0
        val state = failedSwipeState()
        val resolver = ContextInstructionResolver(
            stateProvider = { state },
            clock = { 4_000L },
            epochProvider = { epoch },
            screenProvider = { screen() },
            classifier = { _, _ ->
                classifierCalls++
                ContextIntent.RETRY_TASK
            },
        )
        for (command in listOf("打开设置", "返回桌面", "截屏", "右滑一页")) {
            val decision = runBlocking { resolver.resolveIdle(command) }
            assertEquals("expected NEW_TASK for $command", ContextRouteKind.NEW_TASK, decision.kind)
            assertNull("independent command must not inject context: $command", decision.contextBlock)
            val preempt = resolver.activePreempt(command)
            assertTrue("expected active standalone replace for $command", preempt is ContextActivePreempt.Replace)
        }
        assertEquals("independent commands must never call the classifier", 0, classifierCalls)
        assertTrue(StandaloneCommandPolicy.isStandalone("打开设置"))
        assertTrue(StandaloneCommandPolicy.isStandalone("右滑一页"))
        assertFalse(StandaloneCommandPolicy.isStandalone("点击一次"))
    }

    @Test
    fun previousAppUsesAppStackWithoutModelCall() {
        val state = initial("打开浏览器").copy(status = ContextStatus.SUCCEEDED)
        var classifierCalls = 0
        val resolver = ContextInstructionResolver(
            stateProvider = { state },
            clock = { 2_000L },
            epochProvider = { epoch },
            screenProvider = { screen(pkg = "com.example.b", stack = listOf("com.example.b", "com.example.a")) },
            classifier = { _, _ ->
                classifierCalls++
                ContextIntent.NEW_TASK
            },
        )
        val decision = runBlocking { resolver.resolveIdle("返回上一个软件") }
        assertEquals(ContextRouteKind.PREVIOUS_APP, decision.kind)
        assertEquals("com.example.a", decision.previousPackage)
        assertNull(decision.contextBlock)
        assertEquals(0, classifierCalls)

        // The anchor is taken from ContextState.screen.appStack even without a live screen provider.
        val stacked = state.copy(
            screen = dev.droidcue.app.context.ContextScreen(
                packageName = "com.example.b",
                pageKey = "page-1",
                appStack = listOf("com.example.b", "com.example.a"),
                screenVersion = "1:1",
            ),
        )
        val stateOnlyResolver = ContextInstructionResolver(
            stateProvider = { stacked },
            clock = { 2_000L },
            epochProvider = { epoch },
            screenProvider = { null },
            classifier = { _, _ -> error("previous app must not call classifier") },
        )
        val stateOnly = runBlocking { stateOnlyResolver.resolveIdle("切回上一个应用") }
        assertEquals(ContextRouteKind.PREVIOUS_APP, stateOnly.kind)
        assertEquals("com.example.a", stateOnly.previousPackage)
        assertEquals(FastCommandKind.OPEN_PREVIOUS_APP, FastCommands.match("返回上一个软件")?.kind)
        assertTrue(PreviousAppPolicy.matches("回到刚才那个应用"))
        assertFalse(PreviousAppPolicy.matches("返回上一页"))
        assertEquals("com.example.a", ContextScreenPolicy.previousAppPackage(listOf("com.example.b", "com.example.a"), "com.example.b"))
        assertEquals("com.example.b", ContextScreenPolicy.previousAppPackage(listOf("com.example.b"), "com.example.c"))

        val history = ContextForegroundHistory(maxSize = 3)
        history.record("com.example.one", ownPackage = "dev.droidcue.app")
        history.record("com.android.inputmethod.latin", ownPackage = "dev.droidcue.app")
        history.record("com.android.permissioncontroller", ownPackage = "dev.droidcue.app")
        history.record("dev.droidcue.app", ownPackage = "dev.droidcue.app")
        history.record("com.example.two", ownPackage = "dev.droidcue.app")
        history.record("com.android.systemui", ownPackage = "dev.droidcue.app")
        history.record("com.example.one", ownPackage = "dev.droidcue.app")
        assertEquals(listOf("com.example.one", "com.example.two"), history.recentNewestFirst())
    }

    @Test
    fun pageOrPackageChangeDegradesCoordinatesToSemanticOnly() {
        val state = failedSwipeState()
        val unchanged = ContextInjector.build(state, ContextIntent.ADJUST_ACTION, 4_000L, epoch, screen())
            ?: error("missing unchanged block")
        assertTrue(unchanged.contains("x1=500"))
        assertTrue(unchanged.contains("y2=300"))

        val changedPage = ContextInjector.build(
            state,
            ContextIntent.ADJUST_ACTION,
            4_000L,
            epoch,
            screen(pageKey = "page-2"),
        ) ?: error("missing changed page block")
        assertFalse("changed pageKey must drop old coordinates", changedPage.contains("x1="))
        assertFalse(changedPage.contains("y2="))
        assertTrue(changedPage.contains("swipe("))
        assertTrue("semantic direction stays", changedPage.contains("direction=up"))
        assertTrue(changedPage.contains("重新定位"))

        val changedPkg = ContextInjector.build(
            state,
            ContextIntent.ADJUST_ACTION,
            4_000L,
            epoch,
            screen(pkg = "com.other.app"),
        ) ?: error("missing changed package block")
        assertFalse(changedPkg.contains("x1="))
        assertTrue(changedPkg.contains("重新定位"))

        val changedVersion = ContextInjector.build(
            state,
            ContextIntent.ADJUST_ACTION,
            4_000L,
            epoch,
            screen(version = "2:9"),
        ) ?: error("missing changed version block")
        assertFalse(changedVersion.contains("x1="))
    }

    @Test
    fun noContextTtlExpiredEpochChangedProtectedFailureOrClearedNeverClassifies() {
        var classifierCalls = 0
        val countingClassifier = dev.droidcue.app.context.ContextIntentClassifierApi { _, _ ->
            classifierCalls++
            ContextIntent.RETRY_TASK
        }
        fun resolverFor(state: ContextState?, now: Long = 4_000L, ep: Long = epoch) =
            ContextInstructionResolver(
                stateProvider = { state },
                clock = { now },
                epochProvider = { ep },
                screenProvider = { screen() },
                classifier = countingClassifier,
            )

        // No context at all: never calls the classifier.
        val noContext = runBlocking { resolverFor(null).resolveIdle("把亮度调到最高") }
        assertEquals(ContextRouteKind.NEW_TASK, noContext.kind)
        assertNull(noContext.contextBlock)
        assertEquals(0, classifierCalls)

        // Expired TTL: invalid, no classifier.
        val expired = failedSwipeState().copy(updatedAt = 1_000L)
        val expiredDecision = runBlocking {
            resolverFor(expired, now = 1_000L + ContextLimits.TTL_MS + 1L).resolveIdle("再执行一次")
        }
        assertEquals(ContextRouteKind.NEW_TASK, expiredDecision.kind)
        assertEquals(0, classifierCalls)

        // Old data generation: invalid, no classifier.
        val oldEpoch = failedSwipeState().copy(dataEpoch = epoch - 1)
        val epochDecision = runBlocking { resolverFor(oldEpoch).resolveIdle("再执行一次") }
        assertEquals(ContextRouteKind.NEW_TASK, epochDecision.kind)
        assertEquals(0, classifierCalls)

        // Live session boundary: a different live session never inherits the old context.
        val sessionState = failedSwipeState().copy(sessionId = "live-old")
        val crossSession = runBlocking {
            resolverFor(sessionState).resolveIdle("再执行一次", sessionId = "live-new")
        }
        assertEquals(ContextRouteKind.NEW_TASK, crossSession.kind)
        assertNull(crossSession.contextBlock)
        assertEquals(0, classifierCalls)
        val sameSession = runBlocking {
            resolverFor(sessionState).resolveIdle("再执行一次", sessionId = "live-old")
        }
        assertEquals(ContextRouteKind.CONTINUATION, sameSession.kind)
        assertEquals(ContextIntent.RETRY_TASK, sameSession.intent)
        assertEquals(0, classifierCalls)

        // Protection-class failure never continues/retries.
        val protectedState = failedSwipeState().copy(
            lastFailure = failedSwipeState().lastFailure?.copy(errorCode = "protected_app", error = "微信在硬保护名单中"),
        )
        assertFalse(protectedState.isContinuable())
        val protectedDecision = runBlocking { resolverFor(protectedState).resolveIdle("再执行一次") }
        assertEquals(ContextRouteKind.NEW_TASK, protectedDecision.kind)
        assertEquals(0, classifierCalls)
        assertTrue(ContextContinuationPolicy.isProtectedFailure("password"))
        assertTrue(ContextContinuationPolicy.isProtectedFailure("data_cleared"))

        // Repository epoch/clear invalidation.
        val persisted = java.util.ArrayDeque<String>()
        val persistence = object : ContextStatePersistence {
            override fun load(): String? = persisted.lastOrNull()
            override fun save(payload: String, updatedAt: Long) {
                persisted.clear()
                persisted.addLast(payload)
            }
            override fun clear() {
                persisted.clear()
            }
        }
        var currentEpoch = 1L
        val repo = ContextStateRepository(
            persistence = persistence,
            clock = { 1_000L },
            epochProvider = { currentEpoch },
            ttlMs = ContextLimits.TTL_MS,
        )
        repo.beginTask(
            taskId = "t1",
            instruction = "点击 A",
            source = "app",
            sessionId = null,
            epoch = 1L,
            continuation = false,
            intent = null,
            screen = screen(),
            now = 1_000L,
        )
        assertNotNull(repo.current(1_100L))
        assertNotNull(repo.current(1_100L)?.let { ContextStateCodec.decode(persisted.lastOrNull()) })
        currentEpoch = 2L
        assertNull("old generation must invalidate in-memory snapshot", repo.current(1_100L))
        currentEpoch = 1L
        assertNotNull(repo.current(1_100L))
        repo.invalidateForDataClear()
        assertNull("clear invalidation drops memory", repo.current(1_100L))
    }

    @Test
    fun repositoryPersistenceRoundTripsAndRespectsEpochAndTtl() {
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
        var ep = 3L
        val repo = ContextStateRepository(
            persistence = persistence,
            clock = { now },
            epochProvider = { ep },
            ttlMs = ContextLimits.TTL_MS,
        )
        repo.beginTask(
            taskId = "t1",
            instruction = "点击 A",
            source = "app",
            sessionId = null,
            epoch = ep,
            continuation = false,
            intent = null,
            screen = screen(),
            now = now,
        )
        repo.fuseStep(
            taskId = "t1",
            instruction = "点击 A",
            source = "app",
            sessionId = null,
            epoch = ep,
            step = step("tap", """{"x":500,"y":600}""", "点击「A」"),
            screen = screen(),
            now = ++now,
        )
        assertNotNull(stored)
        assertTrue(stored!!.length <= ContextLimits.MAX_SERIALIZED_CHARS)
        // Cross-restart recovery within TTL.
        val restored = ContextStateRepository(persistence = persistence, clock = { now }, epochProvider = { ep })
        val loaded = restored.current(now + 10L) ?: error("expected restored context")
        assertEquals("点击 A", loaded.goal)
        assertEquals("600", loaded.lastAction?.args?.get("y"))
        // Epoch change invalidates persisted state.
        ep = 4L
        assertNull(restored.current(now + 10L))
        // clear() removes persisted data too.
        ep = 3L
        restored.clear()
        assertNull(restored.current(now + 10L))
        assertNull(stored)
        // TTL expiry.
        stored = ContextStateCodec.encode(loaded)
        val expired = ContextStateRepository(
            persistence = persistence,
            clock = { now + ContextLimits.TTL_MS + 1L },
            epochProvider = { ep },
        )
        assertNull(expired.current(now + ContextLimits.TTL_MS + 1L))
    }

    @Test
    fun liveIntentHeuristicsTreatsRelativeAdjustmentsAsAppendNotNewTask() {
        val base = "打开 OrbDrop，给 D1159 发消息：你好"
        for (utterance in listOf("向下移一点再滑动一次", "往下移一点再点一下", "点击一次", "再执行一次", "再滑一次")) {
            val decision = LiveIntentHeuristics.decide(base, utterance)
            assertEquals(
                "expected append for $utterance",
                LiveInstructionIntent.CONTINUE_CURRENT,
                decision?.intent,
            )
        }
        assertTrue(RelativeInstructionPolicy.looksRelativeAdjustment("向下移一点再滑动一次"))
        assertTrue(RelativeInstructionPolicy.looksRelativeAdjustment("下移一点"))
        assertTrue(RelativeInstructionPolicy.looksRelativeAdjustment("点击一次"))
        assertNull(LiveIntentHeuristics.decide("打开设置", "打开刚才那个页面"))
        assertNull(LiveIntentHeuristics.decide("打开设置", "把亮度调到最高"))
        assertEquals(
            LiveInstructionIntent.NEW_TASK,
            LiveIntentHeuristics.decide(base, "返回桌面")?.intent,
        )
        assertTrue(StandaloneCommandPolicy.isStandalone("截屏"))
        assertTrue(StandaloneCommandPolicy.isStandalone("向下滑动"))
        assertTrue(StandaloneCommandPolicy.isStandalone("往上滑"))
        assertTrue(StandaloneCommandPolicy.isStandalone("下滑一下"))
        assertFalse(StandaloneCommandPolicy.isStandalone("向下移一点再滑动一次"))
        assertFalse(StandaloneCommandPolicy.isStandalone("向下滑一点"))
        assertEquals(
            LiveInstructionIntent.NEW_TASK,
            LiveIntentHeuristics.decide(base, "向下滑动")?.intent,
        )
    }

    @Test
    fun lastActionResultCarriesWhitelistedActionParameters() = runBlocking {
        val args = buildJsonObject {
            put("snapshotId", JsonPrimitive("S1"))
            put("x1", JsonPrimitive(500))
            put("y1", JsonPrimitive(240))
            put("x2", JsonPrimitive(500))
            put("y2", JsonPrimitive(760))
            put("durationMs", JsonPrimitive(300))
        }
        val detail = ContextActionCodec.briefFromToolCall("swipe", args) ?: error("missing detail")
        assertTrue(detail.startsWith("swipe("))
        assertTrue(detail.contains("x1=500"))
        assertTrue(detail.contains("y1=240"))
        assertTrue(detail.contains("x2=500"))
        assertTrue(detail.contains("y2=760"))
        assertTrue(detail.contains("durationMs=300"))
        assertFalse("snapshotId must never leak into lastActionResult", detail.contains("snapshotId"))

        val state = AgentLoopState()
        state.beginDecision()
        val call = ModelToolCall(id = "c1", name = "swipe", arguments = args)
        val outcome = runAgentBatch(listOf(call), state) {
            AgentBatchCallResult.Step(
                success = true,
                actionSummary = "滑动屏幕",
                actionDetail = ContextActionCodec.briefFromToolCall(call.name, call.arguments),
            )
        }
        assertTrue(outcome is dev.droidcue.app.agent.AgentBatchOutcome.Completed)
        val last = state.lastResult.orEmpty()
        assertTrue(last.contains("滑动屏幕"))
        assertTrue(last.contains("x1=500"))
        assertTrue(last.contains("y1=240"))
        assertTrue(last.contains("x2=500"))
        assertTrue(last.contains("y2=760"))
        assertEquals(detail, state.lastActionDetail)

        // Failure carries params + error.
        val failedState = AgentLoopState()
        failedState.beginDecision()
        runAgentBatch(listOf(call), failedState) {
            AgentBatchCallResult.Step(
                success = false,
                actionSummary = "滑动屏幕",
                errorText = "snapshot_stale",
                actionDetail = detail,
            )
        }
        val failedLast = failedState.lastResult.orEmpty()
        assertTrue(failedLast.contains("x1=500"))
        assertTrue(failedLast.contains("snapshot_stale"))

        // Secret-like typed text is masked by the codec.
        val typeArgs = buildJsonObject {
            put("snapshotId", JsonPrimitive("S2"))
            put("elementId", JsonPrimitive(3))
            put("text", JsonPrimitive("123456"))
        }
        val typeDetail = ContextActionCodec.briefFromToolCall("type", typeArgs) ?: error("missing type detail")
        assertFalse(typeDetail.contains("123456"))
        assertTrue(typeDetail.contains("***"))
    }

    @Test
    fun modifyContinueAndIntentClassifierPromptAndParser() {
        val state = initial("输入明天见", "t1").copy(
            status = ContextStatus.NEEDS_USER,
            anchors = dev.droidcue.app.context.ContextAnchors(
                lastInput = dev.droidcue.app.context.ContextInput(target = "输入框", text = "明天见"),
                lastChoice = "WLAN=开",
            ),
            pending = "等待你确认：发送消息",
            updatedAt = 1_500L,
        )
        val modified = ContextInjector.build(state, ContextIntent.MODIFY_INSTRUCTION, 2_000L, epoch, screen())
            ?: error("missing modify block")
        assertTrue(modified.contains("最初目标") || modified.contains("上一目标：输入明天见"))
        assertTrue(modified.contains("上次输入"))
        assertTrue(modified.contains("明天见"))
        assertTrue(modified.contains("上次选择：WLAN=开"))
        val continued = ContextInjector.build(state, ContextIntent.CONTINUE_TASK, 2_000L, epoch, screen())
            ?: error("missing continue block")
        assertTrue(continued.contains("待完成/待确认"))
        assertTrue(continued.contains("等待你确认"))
        assertTrue(continued.contains("当前屏幕"))
        assertFalse(continued.contains("上次输入"))
        assertNull(ContextInjector.build(state, ContextIntent.NEW_TASK, 2_000L, epoch, screen()))
        assertNull(ContextInjector.build(state, ContextIntent.PAUSE_TASK, 2_000L, epoch, screen()))
        assertNull(ContextInjector.build(state, ContextIntent.RESUME_TASK, 2_000L, epoch, screen()))

        val prompt = buildContextIntentPrompt("把亮度调到最高", state)
        assertTrue(prompt.contains("输入明天见"))
        assertTrue(prompt.contains("把亮度调到最高"))
        assertTrue(prompt.contains("new|retry|continue|adjust|modify"))
        assertTrue("prompt must stay small", prompt.length <= 360)
        assertEquals(ContextIntent.RETRY_TASK, parseContextIntentAnswer("{\"intent\":\"retry\"}"))
        assertEquals(ContextIntent.ADJUST_ACTION, parseContextIntentAnswer("{\"intent\":\"adjust\"}"))
        assertEquals(ContextIntent.MODIFY_INSTRUCTION, parseContextIntentAnswer("modify"))
        assertEquals(ContextIntent.CONTINUE_TASK, parseContextIntentAnswer("continue"))
        assertEquals(ContextIntent.NEW_TASK, parseContextIntentAnswer("{\"intent\":\"new\"}"))
        assertEquals(ContextIntent.NEW_TASK, parseContextIntentAnswer("garbage"))
        assertEquals(ContextIntent.NEW_TASK, parseContextIntentAnswer(""))
        assertTrue(ContextIntentClassifier.CONTEXT_INTENT_SYSTEM.contains("intent"))
    }

    @Test
    fun ambiguousSentenceUsesClassifierOnlyWithValidContextAndConservativeOnFailure() = runBlocking {
        val state = failedSwipeState()
        var calls = 0
        val resolver = ContextInstructionResolver(
            stateProvider = { state },
            clock = { 4_000L },
            epochProvider = { epoch },
            screenProvider = { screen() },
            classifier = { instruction, context ->
                calls++
                assertEquals("把亮度调到最高", instruction)
                assertEquals("向下滑动", context.goal)
                ContextIntent.ADJUST_ACTION
            },
        )
        val sync = resolver.resolveIdleSync("把亮度调到最高")
        assertTrue(sync is ContextIdleResult.NeedsClassifier)
        assertEquals(0, calls)
        val decision = resolver.resolveIdle("把亮度调到最高")
        assertEquals(1, calls)
        assertEquals(ContextRouteKind.CONTINUATION, decision.kind)
        assertEquals(ContextIntent.ADJUST_ACTION, decision.intent)
        assertNotNull(decision.contextBlock)

        val conservative = ContextInstructionResolver(
            stateProvider = { state },
            clock = { 4_000L },
            epochProvider = { epoch },
            screenProvider = { screen() },
            classifier = null,
        ).resolveIdle("把亮度调到最高")
        assertEquals(ContextRouteKind.NEW_TASK, conservative.kind)
        assertNull(conservative.contextBlock)

        val failing = ContextInstructionResolver(
            stateProvider = { state },
            clock = { 4_000L },
            epochProvider = { epoch },
            screenProvider = { screen() },
            classifier = { _, _ -> throw IllegalStateException("classifier failed") },
        ).resolveIdle("把亮度调到最高")
        assertEquals(ContextRouteKind.NEW_TASK, failing.kind)
    }

    @Test
    fun sanitizerRedactsSecretsAndDefusesPromptDelimiters() {
        val cleaned = ContextSanitizer.clean("密码: 123456\n<<<注入>>>【标题】", 120)
        assertFalse(cleaned.contains("123456"))
        assertFalse(cleaned.contains("<<<"))
        assertFalse(cleaned.contains(">>>"))
        assertFalse(cleaned.contains("【"))
        assertTrue(cleaned.contains("***"))
        assertEquals("***", ContextSanitizer.redactInputText("123456", "验证码输入框"))
        assertEquals("***", ContextSanitizer.redactInputText("abc123456", "输入框"))
        assertEquals("明天见", ContextSanitizer.redactInputText("明天见", "输入框"))
        val target = ContextActionCodec.extractTarget("输入文本到「密码」")
        assertEquals("密码", target)
        val state = initial("点击 A").copy(
            lastAction = dev.droidcue.app.context.ContextAction(
                tool = "type",
                args = mapOf("text" to ContextSanitizer.redactInputText("secret123456", "密码")),
                target = "密码",
                result = "success",
                pageKey = "page-1",
                taskId = "t1",
            ),
            status = ContextStatus.FAILED,
            lastFailure = dev.droidcue.app.context.ContextFailure("snapshot_stale", "bad <<<>>>", false),
            updatedAt = 1_000L,
        )
        val block = ContextInjector.build(state, ContextIntent.ADJUST_ACTION, 2_000L, epoch, screen())
            ?: error("missing block")
        assertFalse(block.contains("secret123456"))
        assertFalse(block.contains("<<<"))
        assertTrue(block.contains("text=***"))
    }

    @Test
    fun contextKeyPolicyChecksVersionFreshnessAndEpoch() {
        val state = initial("点击 A")
        assertTrue(ContextKeyPolicy.isFresh(state, 1_100L, epoch))
        assertFalse(ContextKeyPolicy.isFresh(state, 1_100L, epoch + 1))
        assertFalse(ContextKeyPolicy.isFresh(state.copy(version = 99), 1_100L, epoch))
        assertFalse(ContextKeyPolicy.isFresh(state, 1_000L + ContextLimits.TTL_MS + 1L, epoch))
        assertFalse(ContextKeyPolicy.isFresh(null, 1_000L, epoch))
    }

    @Test
    fun serializedWorstCaseStaysWithinHardLimitAndContextBlockIsDefused() {
        val longGoal = "点".repeat(200)
        val longError = "错误描述".repeat(80)
        val longText = "输入内容".repeat(40)
        val worst = ContextState(
            turnId = Long.MAX_VALUE,
            sessionId = "s".repeat(200),
            source = "voice",
            taskId = "t".repeat(200),
            goal = longGoal,
            originGoal = longGoal,
            status = ContextStatus.FAILED,
            lastAction = dev.droidcue.app.context.ContextAction(
                tool = "type",
                args = mapOf(
                    "text" to longText,
                    "elementId" to "1".repeat(50),
                    "x" to "500",
                    "y" to "600",
                    "x1" to "111",
                    "y1" to "222",
                    "x2" to "333",
                    "y2" to "444",
                ),
                target = "目标".repeat(80),
                pageKey = "p".repeat(80),
                result = "failed",
                uncertain = true,
                taskId = "t".repeat(200),
            ),
            lastFailureAction = dev.droidcue.app.context.ContextAction(
                tool = "swipe",
                args = mapOf("x1" to "1", "y1" to "2", "x2" to "3", "y2" to "4", "durationMs" to "5"),
                target = "目标",
                pageKey = "p".repeat(80),
                result = "failed",
                uncertain = true,
                taskId = "t".repeat(200),
            ),
            lastFailure = dev.droidcue.app.context.ContextFailure(
                errorCode = "c".repeat(100),
                error = longError,
                uncertain = true,
            ),
            screen = dev.droidcue.app.context.ContextScreen(
                packageName = "com.example." + "a".repeat(100),
                pageKey = "k".repeat(80),
                appStack = listOf("com.a".repeat(40), "com.b".repeat(40), "com.c".repeat(40)),
                screenVersion = "v".repeat(100),
            ),
            anchors = dev.droidcue.app.context.ContextAnchors(
                lastInput = dev.droidcue.app.context.ContextInput(target = "输入框", text = longText),
                lastChoice = "选择".repeat(80),
            ),
            pending = "等待".repeat(80),
            dataEpoch = epoch,
            updatedAt = 1_000L,
        )
        val encoded = ContextStateCodec.encode(worst)
        assertTrue("encoded length=${encoded.length}", encoded.length <= ContextLimits.MAX_SERIALIZED_CHARS)
        assertTrue("decoded state must remain parseable", ContextStateCodec.decode(encoded) != null)
        assertFalse("raw long secret-like input must be redacted", encoded.contains(longText))
        val block = ContextInjector.build(worst, ContextIntent.RETRY_TASK, 2_000L, epoch, screen())
            ?: error("missing worst-case block")
        assertTrue(block.length <= ContextLimits.MAX_BLOCK_CHARS)
        assertTrue(block.contains(ContextInjector.HEADER))
        assertFalse(block.contains("<<<"))
        assertFalse("context delimiters must be defused", block.contains(">>>"))
    }

    @Test
    fun staleStepOfOlderTaskNeverOverwritesNewerTaskContext() {
        var now = 1_000L
        val repo = ContextStateRepository(
            persistence = null,
            clock = { now },
            epochProvider = { 1L },
            ttlMs = ContextLimits.TTL_MS,
        )
        repo.beginTask("t1", "点击 A", "app", null, 1L, false, null, screen(), now)
        repo.fuseStep(
            "t1", "点击 A", "app", null, 1L,
            step("tap", """{"x":100,"y":200}""", "点击「A」"), screen(), ++now,
        )
        repo.beginTask("t2", "打开设置", "app", null, 1L, false, null, screen(), ++now)
        val afterStaleStep = repo.fuseStep(
            "t1", "点击 A", "app", null, 1L,
            step("tap", """{"x":900,"y":900}""", "点击「B」"), screen(), ++now,
        )
        assertEquals("t2", afterStaleStep?.taskId)
        assertEquals("打开设置", afterStaleStep?.goal)
        assertNull("stale old task action must not overwrite new task", afterStaleStep?.lastAction)
        val afterStaleTerminal = repo.fuseTerminal(
            "t1", "点击 A", "app", null, 1L, TaskStatus.FAILED,
            "snapshot_stale", "stale", null, screen(), ++now,
        )
        assertEquals("t2", afterStaleTerminal?.taskId)
        assertEquals("打开设置", afterStaleTerminal?.goal)
        assertEquals(ContextStatus.RUNNING, afterStaleTerminal?.status)
    }
}
