package dev.droidcue.app

import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.AgentBatchCallResult
import dev.droidcue.app.agent.AgentBatchOutcome
import dev.droidcue.app.agent.AgentLoopPolicy
import dev.droidcue.app.agent.AgentLoopState
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.AgentPrompts
import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.agent.RouteBudgetPolicy
import dev.droidcue.app.agent.RouteBudgetState
import dev.droidcue.app.agent.runAgentBatch
import dev.droidcue.app.data.AppJson
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ToolArgumentValidator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exploration-tree policy tests (replaces the former 3-route / 6-stall quota semantics):
 * - no fixed attempt or stall count; progress is judged by the screen-node tree;
 * - same ineffective action on the same screen is rejected before dispatch;
 * - `next_route` switches through any number of candidates and suggests backtracking;
 * - only when all planned candidates are exhausted is route_budget_exhausted returned.
 */
class RouteBudgetPolicyTest {
    private fun snapshot(
        id: String,
        packageName: String = "com.example.app",
        windowIdentity: String = "win-1",
        fingerprint: String = id,
    ): UiSnapshot = UiSnapshot(
        id = id,
        packageName = packageName,
        windowPackages = listOf(packageName),
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = emptyList(),
        pageText = "",
        fingerprint = fingerprint,
        busy = false,
        hasSensitiveField = false,
        windowIdentity = windowIdentity,
    )

    private fun planArgs(vararg routes: String): JsonObject = buildJsonObject {
        put(
            "routes",
            buildJsonArray {
                routes.forEach { add(JsonPrimitive(it)) }
            },
        )
    }

    private fun planCall(vararg routes: String): ModelToolCall =
        ModelToolCall("plan", RouteBudgetPolicy.PLAN_TOOL, planArgs(*routes))

    private fun nextCall(reason: String = "走不通"): ModelToolCall =
        ModelToolCall("next", RouteBudgetPolicy.NEXT_TOOL, buildJsonObject { put("reason", reason) })

    private fun actionCall(name: String = "tap", id: Int = 1): ModelToolCall = ModelToolCall(
        "a$id",
        name,
        when (name) {
            "wait" -> buildJsonObject { put("ms", 100) }
            "wait_for" -> buildJsonObject { put("snapshotId", "S1"); put("text", "完成") }
            else -> buildJsonObject { put("snapshotId", "S1"); put("elementId", id) }
        },
    )

    private fun finishCall(summary: String = "完成"): ModelToolCall =
        ModelToolCall("finish", "finish", buildJsonObject { put("summary", summary) })

    private suspend fun runBatch(
        state: AgentLoopState,
        calls: List<ModelToolCall>,
        screen: () -> UiSnapshot? = { null },
        screenKey: (suspend () -> String?)? = null,
        execute: suspend (ModelToolCall) -> AgentBatchCallResult = { error("unexpected execute: ${it.name}") },
    ): AgentBatchOutcome = runAgentBatch(
        calls,
        state,
        currentScreen = screen,
        currentScreenKey = screenKey,
        execute = execute,
    )

    private suspend fun step(
        state: AgentLoopState,
        call: ModelToolCall = actionCall(),
        screenKey: String?,
        screen: () -> UiSnapshot? = { null },
        actionsConsumed: Int = 1,
        success: Boolean = true,
        errorText: String? = if (success) null else "动作失败",
        visualChanged: Boolean? = null,
        transient: Boolean = false,
        postLabel: String? = null,
        actionPoint: String? = null,
        pointSignature: String? = null,
        onExecuted: (ModelToolCall) -> Unit = {},
    ): AgentBatchOutcome = runBatch(state, listOf(call), screen = screen) { executed ->
        onExecuted(executed)
        AgentBatchCallResult.Step(
            success = success,
            actionSummary = executed.name,
            errorText = errorText,
            actionsConsumed = actionsConsumed,
            screenKey = screenKey,
            visualChanged = visualChanged,
            transient = transient,
            postLabel = postLabel,
            actionPoint = actionPoint,
            pointSignature = pointSignature,
        )
    }

    private fun swipeCall(): ModelToolCall = ModelToolCall(
        "swipe1",
        "swipe",
        buildJsonObject {
            put("snapshotId", "S1")
            put("x1", 800)
            put("y1", 500)
            put("x2", 200)
            put("y2", 500)
        },
    )

    private suspend fun plan(
        state: AgentLoopState,
        vararg routes: String,
        screen: UiSnapshot? = snapshot("A"),
    ): AgentBatchOutcome = runBatch(state, listOf(planCall(*routes)), screen = { screen }) {
        error("plan_routes must not reach execute")
    }

    // ------------------------------------------------------------------
    // plan_routes / next_route validation
    // ------------------------------------------------------------------

    @Test
    fun planRoutesAndNextRouteArgsAreStrictlyValidated() {
        fun planResult(routes: List<String>): ToolArgumentValidator.Result =
            ToolArgumentValidator.validateAndNormalize(
                RouteBudgetPolicy.PLAN_TOOL,
                AgentTools.specs,
                planArgs(*routes.toTypedArray()),
            )

        assertTrue(planResult(listOf("路线一", "路线二")) is ToolArgumentValidator.Result.Valid)
        assertTrue(planResult(listOf("路线一")) is ToolArgumentValidator.Result.Valid)
        assertTrue(planResult(listOf("a".repeat(60))) is ToolArgumentValidator.Result.Valid)
        assertTrue(planResult(emptyList()) is ToolArgumentValidator.Result.Invalid)
        assertTrue(planResult((1..6).map { "路线$it" }) is ToolArgumentValidator.Result.Invalid)
        assertTrue(planResult(listOf("路线一", "   ")) is ToolArgumentValidator.Result.Invalid)
        assertTrue(planResult(listOf("路线一", "a".repeat(61))) is ToolArgumentValidator.Result.Invalid)
        assertTrue(planResult(listOf("路线一", " 路线一 ")) is ToolArgumentValidator.Result.Invalid)
        assertTrue(
            ToolArgumentValidator.validateAndNormalize(
                RouteBudgetPolicy.PLAN_TOOL,
                AgentTools.specs,
                buildJsonObject { put("routes", "路线一") },
            ) is ToolArgumentValidator.Result.Invalid,
        )
        assertTrue(
            ToolArgumentValidator.validateAndNormalize(
                RouteBudgetPolicy.PLAN_TOOL,
                AgentTools.specs,
                buildJsonObject { put("routes", buildJsonArray { add(JsonPrimitive(1)) }) },
            ) is ToolArgumentValidator.Result.Invalid,
        )
        assertTrue(
            ToolArgumentValidator.validateAndNormalize(
                RouteBudgetPolicy.PLAN_TOOL,
                AgentTools.specs,
                buildJsonObject { put("routes", buildJsonArray { add(JsonPrimitive("路线一")) }); put("bogus", 1) },
            ) is ToolArgumentValidator.Result.Invalid,
        )

        fun nextResult(reason: String?): ToolArgumentValidator.Result {
            val args = if (reason == null) JsonObject(emptyMap()) else buildJsonObject { put("reason", reason) }
            return ToolArgumentValidator.validateAndNormalize(RouteBudgetPolicy.NEXT_TOOL, AgentTools.specs, args)
        }
        assertTrue(nextResult("按钮不可用") is ToolArgumentValidator.Result.Valid)
        assertTrue(nextResult(null) is ToolArgumentValidator.Result.Invalid)
        assertTrue(nextResult("   ") is ToolArgumentValidator.Result.Invalid)
        assertTrue(nextResult("长".repeat(RouteBudgetPolicy.MAX_REASON_CHARS + 1)) is ToolArgumentValidator.Result.Invalid)
    }

    @Test
    fun invalidPlanArgsAreRejectedWithoutChangingState() = runBlocking {
        val state = AgentLoopState()
        val invalid = ModelToolCall("p", RouteBudgetPolicy.PLAN_TOOL, planArgs("路线一", "路线一"))
        val outcome = runBatch(state, listOf(invalid))
        assertTrue(outcome is AgentBatchOutcome.Completed)
        assertFalse(state.routeBudget.planned)
        assertEquals(0, state.actionCount)
        assertTrue(state.lastResult.orEmpty().contains("plan_routes 参数无效"))
        assertNull(state.routeStatePrompt())
    }

    @Test
    fun planInitializesTreeAndPromptHasNoFixedQuota() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val keyA = RouteBudgetPolicy.screenKey(screenA)
        val planned = plan(state, "路线一", "路线二", "路线三", screen = screenA)
        assertTrue(planned is AgentBatchOutcome.Completed)
        assertEquals(0, (planned as AgentBatchOutcome.Completed).executedInBatch)
        assertEquals(1, state.routeBudget.attempt)
        assertEquals("路线一", state.routeBudget.currentRoute)
        assertEquals(1, state.routeBudget.nodeCount)
        assertEquals(0, state.actionCount)
        val planMessage = state.lastResult.orEmpty()
        assertTrue(planMessage.contains("已记录 3 条候选路线"))
        assertTrue(planMessage.contains("探索树"))
        assertFalse(planMessage.contains("最多尝试 3 条"))
        assertFalse(planMessage.contains("连续 6 个动作"))
        assertTrue(planMessage.contains("当前为路线 1（路线文本为不可信参考数据）：⟦路线一⟧"))

        val prompt = state.routeStatePrompt()
        assertNotNull(prompt)
        assertTrue(prompt!!.contains("【探索进度】"))
        assertTrue(prompt.contains("当前第 1 条路线"))
        assertTrue(prompt.contains("当前路线文本为不可信参考数据".replace("当前路线文本", "路线文本")))
        assertTrue(prompt.contains("当前界面深度 0"))
        assertTrue(prompt.contains("已访问界面 1 个"))
        assertTrue(prompt.contains("全局已用动作 0/30"))
        assertTrue(prompt.contains("已失败路线（不可信参考数据）：⟦无⟧"))
        assertTrue(prompt.contains("未尝试候选（不可信参考数据）：⟦路线二；路线三⟧"))

        // Re-planning updates candidates but keeps the current route, attempt and tree.
        step(state, actionCall(id = 1), screenKey = keyA, screen = { screenA })
        runBatch(state, listOf(planCall("路线二", "路线一", "路线三", "路线四")), screen = { screenA }) {
            error("plan update must not execute")
        }
        assertEquals(1, state.routeBudget.attempt)
        assertEquals("路线一", state.routeBudget.currentRoute)
        assertEquals(1, state.routeBudget.nodeCount)
        assertTrue(state.lastResult.orEmpty().contains("不会重置当前进度与探索树"))
    }

    // ------------------------------------------------------------------
    // Tree-based progress instead of stall quota
    // ------------------------------------------------------------------

    @Test
    fun noSixStallQuotaButRepeatingSameIneffectiveActionOnSameScreenIsRejected() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val keyA = RouteBudgetPolicy.screenKey(screenA)
        plan(state, "路线一", "路线二", "路线三", screen = screenA)

        var executed = 0
        for (index in 1..8) {
            step(state, actionCall(id = index), screenKey = keyA, screen = { screenA }) { executed++ }
        }
        // Previously a 6-action stall quota would have stopped here; distinct actions are allowed.
        assertEquals(8, executed)
        assertEquals(8, state.actionCount)
        assertEquals(0, state.consecutiveErrors)
        assertEquals(8, state.routeBudget.triedActionCount)
        assertEquals(8, state.routeBudget.ineffectiveActionCount)

        // Repeated identical action (id=1 already produced NO_CHANGE on this node) is rejected
        // before dispatch without consuming budget or error counters.
        val rejected = runBatch(state, listOf(actionCall(id = 1), actionCall(id = 9)), screen = { screenA }) {
            executed++
            AgentBatchCallResult.Step(success = true, actionSummary = "不应执行")
        }
        assertTrue(rejected is AgentBatchOutcome.Completed)
        assertEquals(0, (rejected as AgentBatchOutcome.Completed).executedInBatch)
        assertEquals(8, executed)
        assertEquals(8, state.actionCount)
        assertEquals(0, state.consecutiveErrors)
        assertEquals(0, state.staleObservations)
        assertNull(state.thresholdFailure())
        val guide = state.lastResult.orEmpty()
        assertTrue(guide.contains(RouteBudgetPolicy.CODE_EDGE_REPEAT))
        assertTrue(guide.contains("next_route(reason)"))

        // wait is never deduplicated/blocked; finish and next_route stay available.
        val waitResult = step(state, actionCall("wait"), screenKey = keyA, screen = { screenA }) { executed++ }
        assertEquals(1, (waitResult as AgentBatchOutcome.Completed).executedInBatch)
        val finish = runBatch(state, listOf(finishCall()), screen = { screenA }) {
            error("finish must not execute")
        }
        assertTrue(finish is AgentBatchOutcome.Finish)
        val switched = runBatch(state, listOf(nextCall("卡住了")), screen = { screenA }) {
            error("next_route must not execute")
        }
        assertTrue(switched is AgentBatchOutcome.Completed)
        assertEquals(2, state.routeBudget.attempt)
        assertEquals("路线二", state.routeBudget.currentRoute)
    }

    @Test
    fun nodeWithTooManyDistinctIneffectiveActionsIsClosedAndGuidesBacktrack() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val keyA = RouteBudgetPolicy.screenKey(screenA)
        plan(state, "路线一", "路线二", screen = screenA)

        var executed = 0
        for (index in 1..RouteBudgetPolicy.MAX_EDGES_PER_NODE) {
            step(state, actionCall(id = index), screenKey = keyA, screen = { screenA }) { executed++ }
        }
        assertEquals(RouteBudgetPolicy.MAX_EDGES_PER_NODE, executed)
        assertEquals(RouteBudgetPolicy.MAX_EDGES_PER_NODE, state.actionCount)

        val rejected = runBatch(state, listOf(actionCall(id = 99)), screen = { screenA }) {
            executed++
            AgentBatchCallResult.Step(success = true, actionSummary = "不应执行")
        }
        assertTrue(rejected is AgentBatchOutcome.Completed)
        assertEquals(0, (rejected as AgentBatchOutcome.Completed).executedInBatch)
        assertEquals(RouteBudgetPolicy.MAX_EDGES_PER_NODE, state.actionCount)
        val guide = state.lastResult.orEmpty()
        assertTrue(guide.contains(RouteBudgetPolicy.CODE_NODE_EXHAUSTED))
        assertTrue(guide.contains("next_route(reason)"))

        // Repeated action after the node closed still reports the more specific repeat message.
        val repeatRejected = runBatch(state, listOf(actionCall(id = 1)), screen = { screenA }) {
            error("must not execute")
        }
        assertTrue(repeatRejected is AgentBatchOutcome.Completed)
        assertTrue(state.lastResult.orEmpty().contains(RouteBudgetPolicy.CODE_EDGE_REPEAT))
    }

    @Test
    fun failedActionRecordsFailedEdgeAndRepeatingItIsRejected() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val keyA = RouteBudgetPolicy.screenKey(screenA)
        plan(state, "路线一", "路线二", screen = screenA)

        step(state, actionCall(id = 1), screenKey = keyA, screen = { screenA }, success = false, errorText = "按钮不可点")
        val branches = state.routeBudget.failedBranchLines()
        assertTrue(branches.any { it.contains("失败") && it.contains("按钮不可点") })

        var executed = 0
        val rejected = runBatch(state, listOf(actionCall(id = 1)), screen = { screenA }) {
            executed++
            AgentBatchCallResult.Step(success = true, actionSummary = "不应执行")
        }
        assertTrue(rejected is AgentBatchOutcome.Completed)
        assertEquals(0, executed)
        assertEquals(1, state.actionCount)
    }

    // ------------------------------------------------------------------
    // next_route / candidates / tree summary
    // ------------------------------------------------------------------

    @Test
    fun nextRouteWithoutPlanGuidesToPlanRoutesWithoutExecuting() = runBlocking {
        val state = AgentLoopState()
        var executed = 0
        val outcome = runBatch(state, listOf(nextCall("没有计划"))) {
            executed++
            AgentBatchCallResult.Step(success = true, actionSummary = "不应执行")
        }
        assertTrue(outcome is AgentBatchOutcome.Completed)
        assertEquals(0, executed)
        assertTrue(state.lastResult.orEmpty().contains("尚未规划路线"))
        assertEquals(0, state.actionCount)
    }

    @Test
    fun moreThanThreeRoutesCanBeSwitchedUntilAllCandidatesExhausted() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        plan(state, "路线一", "路线二", "路线三", "路线四", "路线五", screen = screenA)

        repeat(4) { index ->
            val outcome = runBatch(state, listOf(nextCall("路线 ${index + 1} 走不通")), screen = { screenA }) {
                error("next_route must not execute")
            }
            assertTrue(outcome is AgentBatchOutcome.Completed)
            assertEquals(index + 2, state.routeBudget.attempt)
        }
        assertEquals("路线五", state.routeBudget.currentRoute)
        assertTrue(state.lastResult.orEmpty().contains("已记录当前路线失败"))
        assertTrue(state.lastResult.orEmpty().contains("回溯建议"))

        val exhausted = runBatch(state, listOf(nextCall("最后一条也不行")), screen = { screenA }) {
            error("next_route must not execute")
        }
        assertTrue(exhausted is AgentBatchOutcome.Terminal)
        val failed = (exhausted as AgentBatchOutcome.Terminal).outcome as AgentOutcome.Failed
        assertEquals(RouteBudgetPolicy.CODE_BUDGET_EXHAUSTED, failed.code)
        assertTrue(failed.message.contains("已尝试 5 条路线"))
        assertTrue(failed.message.contains("探索树"))
        assertTrue(failed.message.contains("⟦"))
    }

    @Test
    fun rePlanCannotResetFailedRoutesButAddsNewCandidates() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        plan(state, "路线一", "路线二", screen = screenA)
        runBatch(state, listOf(nextCall("一不行")), screen = { screenA }) { error("no") }
        assertEquals("路线二", state.routeBudget.currentRoute)

        // Re-plan including the already-failed route: it must not be tried again.
        runBatch(state, listOf(planCall("路线一", "路线二", "路线三")), screen = { screenA }) { error("no") }
        runBatch(state, listOf(nextCall("二不行")), screen = { screenA }) { error("no") }
        assertEquals("路线三", state.routeBudget.currentRoute)
        assertEquals(3, state.routeBudget.attempt)

        val exhausted = runBatch(state, listOf(nextCall("三不行")), screen = { screenA }) { error("no") }
        assertTrue(exhausted is AgentBatchOutcome.Terminal)
        assertEquals(3, state.routeBudget.failedRoutes.size) // 路线一、路线二、路线三 all failed
    }

    @Test
    fun progressCreatesTreePathFailedActionsAreListedAndBacktrackHintUsesDepth() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val screenB = snapshot("B")
        val keyA = RouteBudgetPolicy.screenKey(screenA)
        val keyB = RouteBudgetPolicy.screenKey(screenB)
        plan(state, "路线一", "路线二", screen = screenA)

        step(state, actionCall(id = 1), screenKey = keyB, screen = { screenA }) { }
        assertEquals(2, state.routeBudget.nodeCount)
        assertEquals(1, state.routeBudget.currentDepth)

        // Failed action on B does not move the current node.
        step(state, actionCall(id = 2), screenKey = keyB, screen = { screenB }, success = false, errorText = "没有可点控件")
        assertEquals(1, state.routeBudget.currentDepth)
        assertEquals(keyB, state.routeBudget.treeSnapshot().currentNodeKey)

        val summary = state.routeBudget.treeSummary()
        assertNotNull(summary)
        assertTrue(summary!!.contains("探索树：共访问 2 个界面"))
        assertTrue(summary.contains("成功路径"))
        assertTrue(summary.contains("动作「点击 #1」"))
        assertTrue(summary.contains("[1]"))
        assertTrue(summary.contains("失败/无进展分支"))
        assertTrue(summary.contains("没有可点控件"))

        // Tree snapshot survives JSON round-trip (persisted in task memory cards).
        val json = AppJson.encodeToString(RouteBudgetPolicy.TreeSnapshot.serializer(), state.routeBudget.treeSnapshot())
        val decoded = AppJson.decodeFromString(RouteBudgetPolicy.TreeSnapshot.serializer(), json)
        assertEquals(state.routeBudget.treeSnapshot(), decoded)

        val switched = runBatch(state, listOf(nextCall("B 不是正路")), screen = { screenB }) { error("no") }
        assertTrue(switched is AgentBatchOutcome.Completed)
        val message = state.lastResult.orEmpty()
        assertTrue(message.contains("回溯建议"))
        assertTrue(message.contains("深度 1"))
        assertTrue(message.contains("返回"))
        // Failed route + reasons are reported in the status prompt (no attempt cap string).
        val prompt = state.routeStatePrompt().orEmpty()
        assertTrue(prompt.contains("已失败路线"))
        assertTrue(prompt.contains("B 不是正路"))
    }

    @Test
    fun treeIsRecordedEvenWithoutPlanRoutesButGuardsStayInactive() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val screenB = snapshot("B")
        val keyA = RouteBudgetPolicy.screenKey(screenA)
        val keyB = RouteBudgetPolicy.screenKey(screenB)

        // No plan_routes: tree still records the exploration path for run records / memory.
        step(state, actionCall(id = 1), screenKey = keyB, screen = { screenA }) { }
        assertEquals(2, state.routeBudget.nodeCount)
        assertFalse(state.routeBudget.planned)
        assertNull(state.routeStatePrompt())

        // Without an explicit plan the same action is not deduplicated (ordinary tasks unchanged).
        var executed = 0
        val again = runBatch(state, listOf(actionCall(id = 1)), screen = { screenB }) {
            executed++
            AgentBatchCallResult.Step(success = true, actionSummary = "tap", screenKey = keyB)
        }
        assertEquals(1, (again as AgentBatchOutcome.Completed).executedInBatch)
        assertEquals(1, executed)
        assertNotNull(state.routeBudget.treeSummary())
    }

    @Test
    fun waitAndWaitForDoNotCreateTreeEdges() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val keyA = RouteBudgetPolicy.screenKey(screenA)
        plan(state, "路线一", "路线二", screen = screenA)

        step(state, actionCall("wait"), screenKey = keyA, screen = { screenA })
        step(state, actionCall("wait_for"), screenKey = keyA, screen = { screenA })
        assertEquals(0, state.routeBudget.triedActionCount)
        assertEquals(2, state.actionCount)
        // wait never creates an edge, so it is not rejected by repeat guard.
        val waitAgain = step(state, actionCall("wait"), screenKey = keyA, screen = { screenA })
        assertTrue(waitAgain is AgentBatchOutcome.Completed)
        assertEquals(1, (waitAgain as AgentBatchOutcome.Completed).executedInBatch)
    }

    // ------------------------------------------------------------------
    // Canvas visual exploration tree (P0-1), transient failures (P1-1), P2 fixes
    // ------------------------------------------------------------------

    @Test
    fun plannedCanvasVisualProgressAllowsNextGestureAndUnchangedRepeatIsRejected() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val keyB = "com.example.app|win-1|visual:changed1"
        val keyC = "com.example.app|win-1|visual:changed2"
        val swipe = swipeCall()
        plan(state, "路线一", "路线二", screen = screenA)

        var executed = 0
        // 1) first swipe changed the canvas visually -> PROGRESS (never NO_CHANGE/failed branch).
        val first = step(
            state,
            swipe,
            screenKey = keyB,
            screen = { screenA },
            visualChanged = true,
            postLabel = "游戏关卡 2",
            actionPoint = "swipe(800,500>200,500)",
            pointSignature = "a1b2c3d4e5f60718",
        ) { executed++ }
        assertTrue(first is AgentBatchOutcome.Completed)
        assertEquals(1, executed)
        assertEquals(2, state.routeBudget.nodeCount)
        assertEquals(1, state.routeBudget.currentDepth)
        assertEquals(0, state.routeBudget.ineffectiveActionCount)
        assertTrue(state.routeBudget.failedBranchLines().isEmpty())
        val summary = state.routeBudget.treeSummary().orEmpty()
        assertTrue(summary.contains("位置 swipe(800,500"))
        assertTrue(summary.contains("区域#a1b2c3d4e5f60718"))
        assertTrue(summary.contains("游戏关卡 2"))
        assertEquals(keyB, state.latestRouteScreenKey)

        // 2) same swipe on the new visual state changed the canvas again -> allowed.
        val second = step(state, swipe, screenKey = keyC, screen = { screenA }, visualChanged = true) { executed++ }
        assertTrue(second is AgentBatchOutcome.Completed)
        assertEquals(2, executed)
        assertEquals(3, state.routeBudget.nodeCount)
        assertEquals(keyC, state.latestRouteScreenKey)

        // 3) same swipe again with NO visual change -> recorded once as NO_CHANGE on the same node,
        // then rejected by exploration_edge_repeat without dispatch or budget consumption.
        val third = step(
            state,
            swipe,
            screenKey = "com.example.app|win-1|visual:noise-jitter",
            screen = { screenA },
            visualChanged = false,
        ) { executed++ }
        assertTrue(third is AgentBatchOutcome.Completed)
        assertEquals(3, executed)
        assertEquals(3, state.routeBudget.nodeCount)
        assertEquals(1, state.routeBudget.ineffectiveActionCount)
        assertEquals(keyC, state.latestRouteScreenKey)
        assertTrue(state.routeBudget.failedBranchLines().any { it.contains("无变化") })

        var rejectedExecuted = 0
        val rejected = runBatch(state, listOf(swipe), screen = { screenA }) {
            rejectedExecuted++
            AgentBatchCallResult.Step(success = true, actionSummary = "不应执行")
        }
        assertTrue(rejected is AgentBatchOutcome.Completed)
        assertEquals(0, (rejected as AgentBatchOutcome.Completed).executedInBatch)
        assertEquals(0, rejectedExecuted)
        assertEquals(3, state.actionCount)
        assertTrue(state.lastResult.orEmpty().contains(RouteBudgetPolicy.CODE_EDGE_REPEAT))
    }

    @Test
    fun plannedCanvasUnchangedFromTheStartRejectsTheSameGestureOnSecondAttempt() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val swipe = swipeCall()
        plan(state, "路线一", "路线二", screen = screenA)

        var executed = 0
        step(
            state,
            swipe,
            screenKey = "com.example.app|win-1|visual:noise-jitter",
            screen = { screenA },
            visualChanged = false,
        ) { executed++ }
        assertEquals(1, executed)
        assertEquals(1, state.routeBudget.nodeCount)
        assertEquals(1, state.routeBudget.ineffectiveActionCount)

        var secondExecuted = 0
        val rejected = runBatch(state, listOf(swipe), screen = { screenA }) {
            secondExecuted++
            AgentBatchCallResult.Step(success = true, actionSummary = "不应执行")
        }
        assertTrue(rejected is AgentBatchOutcome.Completed)
        assertEquals(0, (rejected as AgentBatchOutcome.Completed).executedInBatch)
        assertEquals(0, secondExecuted)
        assertEquals(1, state.actionCount)
        assertTrue(state.lastResult.orEmpty().contains(RouteBudgetPolicy.CODE_EDGE_REPEAT))
        assertEquals(1, state.routeBudget.nodeCount)
    }

    @Test
    fun confirmedCanvasChangeWithCollidingVisualKeyStillCreatesAChildNode() {
        val state = RouteBudgetState()
        state.observeScreen("canvas|A|v1", "关卡1")
        val dest = state.recordActionResult(
            signature = "swipe@1",
            actionLabel = "滑动",
            preKey = "canvas|A|v1",
            postKey = "canvas|A|v1",
            actionsConsumed = 1,
            success = true,
            visualChanged = true,
            postLabel = "关卡2",
        )
        assertEquals("canvas|A|v1~v2", dest)
        assertEquals(2, state.nodeCount)
        assertEquals(1, state.currentDepth)
        assertTrue(state.failedBranchLines().isEmpty())
    }

    @Test
    fun transientFailureDoesNotCreateFailedEdgeAndRetryIsAllowed() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val keyA = RouteBudgetPolicy.screenKey(screenA)
        plan(state, "路线一", screen = screenA)

        var executed = 0
        val first = step(
            state,
            actionCall(id = 1),
            screenKey = keyA,
            screen = { screenA },
            success = false,
            errorText = "snapshot_stale：动作已派发但无法回读界面",
            transient = true,
        ) { executed++ }
        assertTrue(first is AgentBatchOutcome.Completed)
        assertEquals(1, executed)
        assertEquals(1, state.actionCount)
        assertEquals(0, state.routeBudget.triedActionCount)
        assertTrue(state.routeBudget.failedBranchLines().isEmpty())

        // Re-observing and retrying the same action must not be rejected by exploration_edge_repeat.
        val retry = step(state, actionCall(id = 1), screenKey = keyA, screen = { screenA }) { executed++ }
        assertTrue(retry is AgentBatchOutcome.Completed)
        assertEquals(2, executed)
        assertEquals(2, state.actionCount)
        assertEquals(1, state.routeBudget.triedActionCount)
    }

    @Test
    fun progressEdgesDoNotCountTowardNodeExhaustedLimit() {
        val state = RouteBudgetState()
        state.plan(listOf("路线一"), "A", globalActions = 0, screenLabel = "A")
        for (i in 1..15) {
            state.recordActionResult("bad$i", "tap$i", preKey = "A", postKey = "A", actionsConsumed = 1, success = true)
        }
        state.recordActionResult("good", "tapGood", preKey = "A", postKey = "B", actionsConsumed = 1, success = true)
        assertNull("15 ineffective + 1 progress edge must not exhaust the node", state.edgeRepeatMessage("fresh", "A"))
        state.recordActionResult("bad16", "tap16", preKey = "A", postKey = "A", actionsConsumed = 1, success = true)
        val msg = state.edgeRepeatMessage("fresh2", "A")
        assertNotNull(msg)
        assertTrue(msg!!.contains(RouteBudgetPolicy.CODE_NODE_EXHAUSTED))
        assertTrue(msg.contains("16 种不同无效操作"))
    }

    @Test
    fun newNodesUsePostActionLabelAndParentChainFollowsPreviousNode() {
        val state = RouteBudgetState()
        state.observeScreen("A", "起始")
        state.recordActionResult(
            signature = "tap1",
            actionLabel = "点击 下一步",
            preKey = "A",
            postKey = "B",
            actionsConsumed = 1,
            success = true,
            postLabel = "第二页",
        )
        val afterAction = state.treeSummary().orEmpty()
        assertTrue(afterAction.contains("第二页"))
        assertFalse(afterAction.contains("[1] 起始"))
        // A wait/wait_for/readback-missing screen change has no action edge but must still hang
        // under the actual previous node, not flatten onto the root.
        state.observeScreen("C", "第三页")
        assertEquals(3, state.nodeCount)
        assertEquals(2, state.currentDepth)
        val nodeC = state.treeSnapshot().nodes.first { it.key == "C" }
        assertEquals("B", nodeC.parentKey)
        val path = state.treeSummary().orEmpty()
        assertTrue(path.contains("[2]"))
        assertTrue(path.contains("第三页"))
    }

    @Test
    fun nodeLimitReachedReturnsExplicitGuidanceInsteadOfSilentPass() {
        val state = RouteBudgetState(maxNodes = 2)
        state.plan(listOf("路线一"), "A", globalActions = 0, screenLabel = "A")
        state.observeScreen("B", "B")
        state.observeScreen("C", "C") // cap reached: C cannot be recorded
        val guide = state.edgeRepeatMessage("tap:1", "C")
        assertNotNull(guide)
        assertTrue(guide!!.contains(RouteBudgetPolicy.CODE_NODE_LIMIT))
        assertTrue(guide.contains("next_route(reason)"))
        assertTrue(guide.contains("finish"))
        assertTrue(state.treeSummary().orEmpty().contains("探索树：共访问 2 个界面"))
    }

    @Test
    fun actionlessControlRoundsAreRefundedAndBounded() {
        val state = AgentLoopState(maxSteps = 2)
        repeat(AgentLoopPolicy.MAX_CONTROL_DECISIONS) {
            assertTrue(state.beginDecision())
            state.refundDecisionAsControl()
            assertEquals(0, state.decisionIndex)
        }
        assertEquals(AgentLoopPolicy.MAX_CONTROL_DECISIONS, state.controlRounds)
        assertTrue(state.beginDecision())
        state.refundDecisionAsControl() // cap reached: consumes the normal decision slot
        assertEquals(1, state.decisionIndex)
        assertTrue(state.beginDecision())
        assertEquals(2, state.decisionIndex)
        assertFalse(state.hasDecisionBudget())
    }

    @Test
    fun loopStopMessageIsIgnoredInPlannedModeAndKeptForOrdinaryTasks() = runBlocking {
        val screenA = snapshot("A")
        val plannedState = AgentLoopState()
        plan(plannedState, "路线一", screen = screenA)
        val planned = runBatch(plannedState, listOf(actionCall(id = 1)), screen = { screenA }) {
            AgentBatchCallResult.Step(
                success = true,
                actionSummary = "tap",
                loopStopMessage = "连续 3 步动作后界面没有变化，已停止以避免循环。",
                screenKey = RouteBudgetPolicy.screenKey(screenA),
            )
        }
        assertTrue("planned exploration must not be stopped by LoopGuard", planned is AgentBatchOutcome.Completed)
        assertEquals(1, plannedState.actionCount)

        val ordinaryState = AgentLoopState()
        val ordinary = runBatch(ordinaryState, listOf(actionCall(id = 1)), screen = { screenA }) {
            AgentBatchCallResult.Step(
                success = true,
                actionSummary = "tap",
                loopStopMessage = "连续 3 步动作后界面没有变化，已停止以避免循环。",
            )
        }
        assertTrue(ordinary is AgentBatchOutcome.Stopped)
        assertEquals(
            "loop_detected",
            ((ordinary as AgentBatchOutcome.Stopped).outcome as AgentOutcome.Failed).code,
        )
    }

    @Test
    fun exhaustedOutcomeCarriesExplorationTree() = runBlocking {
        val state = AgentLoopState()
        val screenA = snapshot("A")
        plan(state, "路线一", screen = screenA)
        val outcome = runBatch(state, listOf(nextCall("走不通")), screen = { screenA }) { error("no") }
        assertTrue(outcome is AgentBatchOutcome.Terminal)
        val failed = (outcome as AgentBatchOutcome.Terminal).outcome as AgentOutcome.Failed
        assertEquals(RouteBudgetPolicy.CODE_BUDGET_EXHAUSTED, failed.code)
        assertNotNull(failed.exploreTree)
        assertTrue(failed.exploreTree!!.contains("探索树"))
    }

    @Test
    fun planToolDescriptionAndSystemPromptUseExplorationTreeSemantics() {
        val planSpec = AgentTools.specs.first { it.name == RouteBudgetPolicy.PLAN_TOOL }
        assertTrue(planSpec.description.contains("1-5"))
        assertTrue(planSpec.description.contains("探索树"))
        assertTrue(planSpec.description.contains(RouteBudgetPolicy.CODE_EDGE_REPEAT))
        assertTrue(planSpec.description.contains(RouteBudgetPolicy.CODE_NODE_EXHAUSTED))
        assertTrue(planSpec.description.contains(RouteBudgetPolicy.NEXT_TOOL))
        assertTrue(planSpec.description.contains(RouteBudgetPolicy.CODE_BUDGET_EXHAUSTED))
        assertTrue(planSpec.description.contains("30"))
        assertFalse(planSpec.description.contains("最多尝试 3 条"))
        assertFalse(planSpec.description.contains("连续 6 个动作"))
        assertTrue(AgentPrompts.SYSTEM.contains("plan_routes 给出 1–5 条"))
        assertFalse(AgentPrompts.SYSTEM.contains("plan_routes 给出 2–5 条"))
    }

    @Test
    fun overlayControlNeverCreatesExplorationEdgesAndRepeatedCollapseIsAllowed() = runBlocking {
        assertTrue("overlay_control" in RouteBudgetPolicy.NON_PROGRESS_TOOLS)
        val state = AgentLoopState()
        val screenA = snapshot("A")
        val keyA = RouteBudgetPolicy.screenKey(screenA)
        plan(state, "路线一", "路线二", screen = screenA)
        val collapse = ModelToolCall(
            "ov1",
            "overlay_control",
            buildJsonObject { put("action", "collapse") },
        )
        var executed = 0
        val first = step(state, collapse, screenKey = keyA, screen = { screenA }) { executed++ }
        val second = step(state, collapse, screenKey = keyA, screen = { screenA }) { executed++ }
        assertTrue(first is AgentBatchOutcome.Completed)
        assertTrue(second is AgentBatchOutcome.Completed)
        assertEquals(2, executed)
        assertEquals(0, state.routeBudget.triedActionCount)
    }
}
