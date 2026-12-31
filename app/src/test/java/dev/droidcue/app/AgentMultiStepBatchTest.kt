package dev.droidcue.app

import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.fingerprintOf
import dev.droidcue.app.agent.AgentBatchCallResult
import dev.droidcue.app.agent.AgentBatchFreshnessPolicy
import dev.droidcue.app.agent.AgentBatchOutcome
import dev.droidcue.app.agent.AgentLoopState
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.AgentPrompts
import dev.droidcue.app.agent.AgentTaskBudget
import dev.droidcue.app.agent.BatchContinuationPolicy
import dev.droidcue.app.agent.BatchContinuityState
import dev.droidcue.app.agent.LoopGuard
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.agent.ToggleDecision
import dev.droidcue.app.agent.ToggleReadbackPolicy
import dev.droidcue.app.agent.formatStopMessage
import dev.droidcue.app.agent.runAgentBatch
import dev.droidcue.app.provider.ModelToolCall
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgentMultiStepBatchTest {
    private fun tap(elementId: Int): ModelToolCall = ModelToolCall(
        id = "tap_$elementId",
        name = "tap",
        arguments = buildJsonObject {
            put("snapshotId", "s1")
            put("elementId", elementId)
        },
    )

    private fun type(elementId: Int): ModelToolCall = ModelToolCall(
        id = "type_$elementId",
        name = "type",
        arguments = buildJsonObject {
            put("snapshotId", "s1")
            put("elementId", elementId)
            put("text", "hello")
        },
    )

    private fun finish(summary: String = "完成", evidence: String? = null): ModelToolCall = ModelToolCall(
        id = "finish_1",
        name = "finish",
        arguments = buildJsonObject {
            put("summary", summary)
            if (evidence != null) put("evidence", evidence)
        },
    )

    private fun snapshot(
        pageText: String,
        id: String = "s1",
        packageName: String = "com.example.app",
        fingerprint: String = "fp",
        elements: List<ScreenElement> = emptyList(),
        hasSensitiveField: Boolean = false,
        sensitiveScanIncomplete: Boolean = false,
    ): UiSnapshot = UiSnapshot(
        id = id,
        packageName = packageName,
        windowPackages = listOf(packageName),
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = elements,
        pageText = pageText,
        fingerprint = fingerprint,
        busy = false,
        hasSensitiveField = hasSensitiveField,
        sensitiveScanIncomplete = sensitiveScanIncomplete,
    )

    private fun switchElement(checked: Boolean, id: Int = 1): ScreenElement = ScreenElement(
        id = id,
        text = "WLAN",
        description = "",
        hint = "",
        viewId = "switch_wlan",
        className = "android.widget.Switch",
        bounds = null,
        clickable = true,
        longClickable = false,
        scrollable = false,
        editable = false,
        checkable = true,
        checked = checked,
        enabled = true,
        packageName = "com.example.app",
    )

    private fun setToggle(value: Boolean, elementId: Int = 1, snapshotId: String = "s1"): ModelToolCall =
        ModelToolCall(
            id = "toggle_$value",
            name = "set_toggle",
            arguments = buildJsonObject {
                put("snapshotId", snapshotId)
                put("elementId", elementId)
                put("value", value)
            },
        )

    @Test
    fun successDoesNotEndRunAndContinuesUntilFinish() = runBlocking {
        val state = AgentLoopState()
        val base = snapshot("旧页面")
        assertTrue(state.beginDecision())
        val executed = mutableListOf<Int>()
        val first = runAgentBatch(listOf(tap(1)), state) { call ->
            executed += call.arguments["elementId"].toString().toInt()
            AgentBatchCallResult.Step(success = true, actionSummary = "点击「下一步」")
        }
        assertEquals(AgentBatchOutcome.Completed(1), first)
        assertEquals(listOf(1), executed)
        assertEquals(1, state.actionCount)
        assertEquals(1, state.decisionIndex)
        assertEquals("上一步：点击「下一步」 成功", state.lastResult)
        assertTrue(state.hasDecisionBudget())
        assertNull(state.actionBudgetOutcome())

        // The run continues to the next decision; finish is required for success.
        assertTrue(state.beginDecision())
        val second = runAgentBatch(listOf(finish("已完成", "完成")), state) {
            fail("finish must not be executed as an action")
            AgentBatchCallResult.Terminal(AgentOutcome.Cancelled("unexpected"))
        }
        assertTrue(second is AgentBatchOutcome.Finish)
        val finishOutcome = second as AgentBatchOutcome.Finish
        assertEquals(0, finishOutcome.executedInBatch)
        val outcome = state.finishOutcome(
            argumentSummary = "已完成",
            decisionText = null,
            evidence = "完成",
            fresh = snapshot("操作完成"),
            base = base,
        )
        assertEquals(AgentOutcome.Success("已完成", verified = true, steps = 1), outcome)
    }

    @Test
    fun batchExecutesAllCallsInOrderAndCountsSteps() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val order = mutableListOf<String>()
        val guard = LoopGuard()
        val calls = listOf(tap(1), tap(2), type(3))
        val outcome = runAgentBatch(calls, state) { call ->
            order += "${call.name}:${call.arguments["elementId"]}"
            val verdict = guard.observe(call.name, call.arguments, success = true, screenChanged = true)
            assertFalse("normal distinct actions must not trip LoopGuard", verdict.stop)
            AgentBatchCallResult.Step(success = true, actionSummary = call.name)
        }
        assertEquals(AgentBatchOutcome.Completed(3), outcome)
        assertEquals(listOf("tap:1", "tap:2", "type:3"), order)
        assertEquals(3, state.actionCount)
        // M2: multi-action batch returns the success prefix summary to the model.
        assertTrue(state.lastResult.orEmpty().contains("成功 3 项：tap；tap；type"))
        assertEquals(0, state.consecutiveErrors)
        assertEquals(0, state.staleObservations)
    }

    @Test
    fun failureInBatchStopsRemainingCallsAndReturnsToModel() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val executed = mutableListOf<String>()
        var attempts = 0
        val calls = listOf(tap(1), tap(2), tap(3))
        val outcome = runAgentBatch(calls, state) { call ->
            attempts++
            executed += "tap:${call.arguments["elementId"]}"
            if (attempts == 2) {
                AgentBatchCallResult.Step(
                    success = false,
                    actionSummary = "点击「保存」",
                    errorText = "snapshot_stale：界面已变化，未执行动作。",
                )
            } else {
                AgentBatchCallResult.Step(success = true, actionSummary = "点击 ${call.arguments["elementId"]}")
            }
        }
        assertEquals(AgentBatchOutcome.Completed(2), outcome)
        assertEquals(listOf("tap:1", "tap:2"), executed)
        assertEquals(2, state.actionCount)
        assertEquals(1, state.staleObservations)
        assertEquals(0, state.consecutiveErrors)
        assertTrue(state.lastFailureText.orEmpty().contains("点击「保存」失败：snapshot_stale"))
        val lastResult = state.lastResult.orEmpty()
        // M2: successful prefix + failure + unexecuted count are all carried back to the model,
        // and screen-derived text is delimited as untrusted progress data.
        assertTrue(lastResult.contains("不可信数据"))
        assertTrue(lastResult.contains("成功 1 项：点击 1"))
        assertTrue(lastResult.contains("点击「保存」 失败：snapshot_stale"))
        assertTrue(lastResult.contains("本批剩余 1 个动作未执行"))
        assertTrue(lastResult.contains("请基于最新界面重新规划"))
        assertNull(state.thresholdFailure())
        assertTrue(state.hasDecisionBudget())
    }

    @Test
    fun failureAtEndOfBatchDoesNotAddRemainingNote() = runBlocking {
        val state = AgentLoopState()
        val outcome = runAgentBatch(listOf(tap(1)), state) {
            AgentBatchCallResult.Step(success = false, actionSummary = "点击", errorText = "动作失败")
        }
        assertEquals(AgentBatchOutcome.Completed(1), outcome)
        assertTrue(state.lastResult.orEmpty().contains("请基于最新快照重新观察后决定下一步。"))
        assertFalse(state.lastResult.orEmpty().contains("本批剩余"))
    }

    @Test
    fun terminalOutcomeStopsBatchImmediately() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val executed = mutableListOf<Int>()
        var attempts = 0
        val outcome = runAgentBatch(listOf(tap(1), tap(2), tap(3)), state) { call ->
            attempts++
            executed += call.arguments["elementId"].toString().toInt()
            if (attempts == 2) {
                AgentBatchCallResult.Terminal(AgentOutcome.Cancelled("confirmation_rejected"))
            } else {
                AgentBatchCallResult.Step(success = true, actionSummary = "点击")
            }
        }
        assertTrue(outcome is AgentBatchOutcome.Terminal)
        assertEquals(AgentOutcome.Cancelled("confirmation_rejected"), (outcome as AgentBatchOutcome.Terminal).outcome)
        assertEquals(listOf(1, 2), executed)
        assertEquals(1, state.actionCount)
    }

    @Test
    fun finishFirstEndsBatchBeforeAnyAction() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val executed = mutableListOf<String>()
        val outcome = runAgentBatch(listOf(finish("无需操作", "当前页"), tap(1)), state) {
            executed += it.name
            AgentBatchCallResult.Step(success = true, actionSummary = "点击")
        }
        assertTrue(outcome is AgentBatchOutcome.Finish)
        assertEquals(0, (outcome as AgentBatchOutcome.Finish).executedInBatch)
        assertTrue(executed.isEmpty())
        assertEquals(0, state.actionCount)
    }

    @Test
    fun finishAfterActionsIgnoresLaterCallsAndVerifiesAgainstFreshScreen() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val executed = mutableListOf<Int>()
        val calls = listOf(tap(1), tap(2), finish("已发送", "发送成功"), tap(3))
        val outcome = runAgentBatch(calls, state) { call ->
            executed += call.arguments["elementId"].toString().toInt()
            AgentBatchCallResult.Step(success = true, actionSummary = "点击 ${call.arguments["elementId"]}")
        }
        assertTrue(outcome is AgentBatchOutcome.Finish)
        val finishOutcome = outcome as AgentBatchOutcome.Finish
        assertEquals(2, finishOutcome.executedInBatch)
        assertEquals(listOf(1, 2), executed)
        assertEquals(2, state.actionCount)

        val base = snapshot("发送页")
        val fresh = snapshot("已发送 发送成功")
        val verified = state.finishOutcome("已发送", null, "发送成功", fresh, base, executedInBatch = 2)
        assertTrue(verified.verified)
        assertEquals(2, verified.steps)
        // Evidence must be read back from the fresh post-action screen, not the batch-start screen.
        assertFalse(
            state.finishOutcome("已发送", null, "发送成功", snapshot("其他页面"), snapshot("发送成功"), executedInBatch = 2).verified
        )
        // H8: once actions ran in this batch, capture failure/block/protected/sensitive screens can
        // never fall back to the batch-start snapshot.
        assertFalse(state.finishOutcome("已发送", null, "发送成功", null, snapshot("发送成功"), executedInBatch = 2).verified)
        assertFalse(state.finishOutcome("已发送", null, "发送成功", null, base, executedInBatch = 2).verified)
        assertFalse(
            state.finishOutcome(
                "已发送", null, "发送成功",
                snapshot("已发送 发送成功", hasSensitiveField = true), base, executedInBatch = 2,
            ).verified
        )
        assertFalse(
            state.finishOutcome(
                "已发送", null, "发送成功",
                snapshot("已发送 发送成功", sensitiveScanIncomplete = true), base, executedInBatch = 2,
            ).verified
        )
        // Only a batch with zero executed actions may use the batch-start snapshot as evidence.
        assertTrue(state.finishOutcome("已发送", null, "发送成功", null, snapshot("发送成功"), executedInBatch = 0).verified)
        assertFalse(state.finishOutcome("已发送", null, "发送成功", null, base, executedInBatch = 0).verified)
        assertFalse(state.finishOutcome("已发送", null, "  ", fresh, base, executedInBatch = 0).verified)
    }

    @Test
    fun alternatingStaleAndOrdinaryErrorsResetOppositeStreaks() = runBlocking {
        val state = AgentLoopState()
        repeat(3) {
            state.beginDecision()
            runAgentBatch(listOf(tap(1)), state) {
                AgentBatchCallResult.Step(success = false, actionSummary = "点击", errorText = "动作失败")
            }
        }
        assertEquals(3, state.consecutiveErrors)
        assertEquals(0, state.staleObservations)

        // Legacy stale wording ("快照已过期") is classified as stale via the typed classifier and
        // breaks the consecutive ordinary-error streak instead of triggering a false 4-error stop.
        state.beginDecision()
        val stale = runAgentBatch(listOf(tap(1)), state) {
            AgentBatchCallResult.Step(
                success = false,
                actionSummary = "点击",
                errorText = "快照已过期：请使用最新 snapshotId（当前 A000002）",
            )
        }
        assertTrue(stale is AgentBatchOutcome.Completed)
        assertEquals(0, state.consecutiveErrors)
        assertEquals(1, state.staleObservations)
        assertNull(state.thresholdFailure())

        state.beginDecision()
        runAgentBatch(listOf(tap(1)), state) {
            AgentBatchCallResult.Step(success = false, actionSummary = "点击", errorText = "动作失败")
        }
        assertEquals(1, state.consecutiveErrors)
        assertEquals(0, state.staleObservations)
        assertNull(state.thresholdFailure())
    }

    @Test
    fun batchToggleStateChangesUseLiveReadbackInsteadOfOldBatchSnapshot() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        var checked = false // batch-start snapshot had checked=false
        val operations = mutableListOf<String>()
        val calls = listOf(
            setToggle(true),
            setToggle(false),
            setToggle(false),
        )
        val outcome = runAgentBatch(calls, state) { call ->
            val requested = call.arguments["value"]?.jsonPrimitive?.booleanOrNull
            when (val decision = ToggleReadbackPolicy.decide(
                requested = requested,
                currentChecked = checked,
                pageContinuous = true,
                targetPresent = true,
            )) {
                ToggleDecision.Stale -> AgentBatchCallResult.Step(success = false, actionSummary = "开关", errorText = "snapshot_stale")
                is ToggleDecision.Noop -> {
                    operations += "noop:${decision.checked}"
                    AgentBatchCallResult.Step(success = true, actionSummary = "已是目标状态")
                }
                is ToggleDecision.Toggle -> {
                    operations += "toggle:${decision.currentChecked}->${decision.expected}"
                    checked = decision.expected
                    AgentBatchCallResult.Step(success = true, actionSummary = "切换开关")
                }
            }
        }
        assertTrue(outcome is AgentBatchOutcome.Completed)
        assertEquals(3, (outcome as AgentBatchOutcome.Completed).executedInBatch)
        assertEquals(listOf("toggle:false->true", "toggle:true->false", "noop:false"), operations)
        assertFalse("device must end off, not stay on from stale batch-start state", checked)
        // Live readback also means an already-satisfied switch is a no-op instead of a wrong toggle.
        assertEquals(ToggleDecision.Noop(false), ToggleReadbackPolicy.decide(false, false, true, true))
        assertEquals(ToggleDecision.Stale, ToggleReadbackPolicy.decide(false, false, pageContinuous = false, targetPresent = true))
    }

    @Test
    fun batchContinuityAllowsOnlyCheckedChangeAfterToggleAndRejectsPageChange() {
        val previousElements = listOf(switchElement(false))
        val previous = snapshot(
            pageText = "设置",
            id = "s1",
            fingerprint = fingerprintOf("com.example.app", previousElements),
            elements = previousElements,
        )
        val toggledElements = listOf(switchElement(true))
        val freshToggle = snapshot(
            pageText = "设置",
            id = "s2",
            fingerprint = fingerprintOf("com.example.app", toggledElements),
            elements = toggledElements,
        )
        assertTrue(AgentBatchFreshnessPolicy.isContinuous(previous, freshToggle, allowCheckedOnlyChange = true))
        assertFalse(AgentBatchFreshnessPolicy.isContinuous(previous, freshToggle, allowCheckedOnlyChange = false))

        val newPage = snapshot(pageText = "新页面", id = "s3", fingerprint = "different")
        assertFalse(AgentBatchFreshnessPolicy.isContinuous(previous, newPage, allowCheckedOnlyChange = true))
        assertFalse(AgentBatchFreshnessPolicy.isContinuous(previous, newPage, allowCheckedOnlyChange = false))
        val sensitive = snapshot(
            pageText = "设置",
            id = "s4",
            fingerprint = previous.fingerprint,
            elements = previousElements,
            hasSensitiveField = true,
        )
        assertFalse(AgentBatchFreshnessPolicy.isContinuous(previous, sensitive, allowCheckedOnlyChange = true))
    }

    @Test
    fun unchangedScrollFeedsRealScreenChangedFalseAndTripsLoopGuard() = runBlocking {
        val before = snapshot("列表")
        val after = snapshot("列表")
        val changed = AgentBatchFreshnessPolicy.postActionScreenChanged(before, after)
        assertFalse(changed)

        val state = AgentLoopState()
        state.beginDecision()
        val guard = LoopGuard()
        val scrollCall = ModelToolCall(
            id = "scroll_1",
            name = "scroll",
            arguments = buildJsonObject {
                put("snapshotId", "s1")
                put("direction", "down")
            },
        )
        val outcome = runAgentBatch(List(4) { scrollCall }, state) { call ->
            val verdict = guard.observe(call.name, call.arguments, success = true, screenChanged = changed)
            val stopMessage = if (verdict.stop) {
                formatStopMessage(verdict.message!!, null, "滚动页面", "指纹未变化")
            } else {
                null
            }
            AgentBatchCallResult.Step(success = true, actionSummary = "滚动页面", loopStopMessage = stopMessage)
        }
        assertTrue(outcome is AgentBatchOutcome.Stopped)
        val failed = (outcome as AgentBatchOutcome.Stopped).outcome as AgentOutcome.Failed
        assertEquals("loop_detected", failed.code)
        assertTrue("repeated no-change scroll must mention the unchanged screen: ${failed.message}",
            failed.message.contains("界面没有变化"))
        assertEquals("identical no-change scroll must stop on the 2nd attempt", 2, state.actionCount)

        val moved = snapshot("列表 下一页", fingerprint = "fp2")
        assertTrue(AgentBatchFreshnessPolicy.postActionScreenChanged(before, moved))
    }

    @Test
    fun sharedTaskBudgetCoversPrePlanActionsAndDeadline() = runBlocking {
        var now = 0L
        val budget = AgentTaskBudget(maxDurationMs = 1_000L, maxActions = 30, clock = { now })
        repeat(10) { assertTrue(budget.beginAction()) }
        assertEquals(10, budget.actionCount)
        val state = AgentLoopState(budget = budget)
        state.beginDecision()
        val executed = mutableListOf<Int>()
        val first = runAgentBatch(listOf(tap(1), tap(2)), state) { call ->
            executed += call.arguments["elementId"].toString().toInt()
            AgentBatchCallResult.Step(success = true, actionSummary = "点击")
        }
        assertTrue(first is AgentBatchOutcome.Completed)
        assertEquals(listOf(1, 2), executed)
        assertEquals(12, budget.actionCount)
        assertNull(state.actionBudgetOutcome())

        // Advancing past the shared deadline stops the next batch before dispatching any action.
        now = 1_001L
        state.beginDecision()
        val timedOut = runAgentBatch(listOf(tap(3)), state) {
            executed += 3
            AgentBatchCallResult.Step(success = true, actionSummary = "点击")
        }
        assertTrue(timedOut is AgentBatchOutcome.Stopped)
        val failed = (timedOut as AgentBatchOutcome.Stopped).outcome as AgentOutcome.Failed
        assertEquals("timeout", failed.code)
        assertEquals(listOf(1, 2), executed)
        assertEquals(12, budget.actionCount)
    }

    @Test
    fun sharedActionBudgetConsumedByPrePlanLeavesOnlyRemainingVisualActions() = runBlocking {
        var now = 0L
        val budget = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 4, clock = { now })
        repeat(2) { assertTrue(budget.beginAction()) }
        val state = AgentLoopState(budget = budget)
        state.beginDecision()
        val executed = mutableListOf<Int>()
        val calls = listOf(tap(1), tap(2), tap(3))
        val outcome = runAgentBatch(calls, state) { call ->
            executed += call.arguments["elementId"].toString().toInt()
            AgentBatchCallResult.Step(success = true, actionSummary = "点击")
        }
        // 2 pre-plan actions + only 2 remaining actions in the shared 4-action budget.
        assertTrue(outcome is AgentBatchOutcome.Stopped)
        val failed = (outcome as AgentBatchOutcome.Stopped).outcome as AgentOutcome.Failed
        assertEquals("max_steps", failed.code)
        assertEquals(listOf(1, 2), executed)
        assertEquals(4, budget.actionCount)
    }

    @Test
    fun consecutiveErrorsStopAfterFourAndSuccessResetsBudget() = runBlocking {
        val state = AgentLoopState()
        repeat(3) {
            state.beginDecision()
            val outcome = runAgentBatch(listOf(tap(1)), state) {
                AgentBatchCallResult.Step(success = false, actionSummary = "点击", errorText = "动作失败")
            }
            assertTrue(outcome is AgentBatchOutcome.Completed)
        }
        assertEquals(3, state.consecutiveErrors)
        state.beginDecision()
        val ok = runAgentBatch(listOf(tap(2)), state) {
            AgentBatchCallResult.Step(success = true, actionSummary = "点击成功")
        }
        assertEquals(AgentBatchOutcome.Completed(1), ok)
        assertEquals(0, state.consecutiveErrors)
        assertEquals(0, state.staleObservations)

        repeat(3) {
            state.beginDecision()
            val outcome = runAgentBatch(listOf(tap(1)), state) {
                AgentBatchCallResult.Step(success = false, actionSummary = "点击", errorText = "动作失败")
            }
            assertTrue(outcome is AgentBatchOutcome.Completed)
        }
        state.beginDecision()
        val stopped = runAgentBatch(listOf(tap(1)), state) {
            AgentBatchCallResult.Step(success = false, actionSummary = "点击", errorText = "动作失败")
        }
        assertTrue(stopped is AgentBatchOutcome.Stopped)
        val failed = (stopped as AgentBatchOutcome.Stopped).outcome as AgentOutcome.Failed
        assertEquals("loop_detected", failed.code)
        assertTrue(failed.message.contains("连续 4 步动作失败"))
        assertEquals("最近失败：点击失败：动作失败", failed.message.substringAfter("；"))
    }

    @Test
    fun staleObservationsDoNotSpendErrorBudgetAndStopAtSix() = runBlocking {
        val state = AgentLoopState()
        repeat(5) {
            state.beginDecision()
            val outcome = runAgentBatch(listOf(tap(1)), state) {
                AgentBatchCallResult.Step(
                    success = false,
                    actionSummary = "点击",
                    errorText = "snapshot_stale：界面已变化，未执行动作。",
                )
            }
            assertTrue(outcome is AgentBatchOutcome.Completed)
        }
        assertEquals(5, state.staleObservations)
        assertEquals(0, state.consecutiveErrors)
        assertNull(state.thresholdFailure())
        state.beginDecision()
        val stopped = runAgentBatch(listOf(tap(1)), state) {
            AgentBatchCallResult.Step(
                success = false,
                actionSummary = "点击",
                errorText = "snapshot_stale：界面已变化，未执行动作。",
            )
        }
        assertTrue(stopped is AgentBatchOutcome.Stopped)
        val failed = (stopped as AgentBatchOutcome.Stopped).outcome as AgentOutcome.Failed
        assertEquals("perception_error", failed.code)
        assertTrue(failed.message.contains("连续 6 次界面变化/快照过期"))
        assertEquals(6, state.actionCount)
    }

    @Test
    fun loopGuardStopsRepeatedActionMidBatch() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val guard = LoopGuard()
        val calls = listOf(tap(7), tap(7), tap(7), tap(8))
        var executed = 0
        val outcome = runAgentBatch(calls, state) { call ->
            executed++
            val verdict = guard.observe(call.name, call.arguments, success = true, screenChanged = true)
            val message = if (verdict.stop) {
                formatStopMessage(verdict.message!!, null, "点击「确定」", "")
            } else {
                null
            }
            AgentBatchCallResult.Step(
                success = true,
                actionSummary = "点击「确定」",
                loopStopMessage = message,
            )
        }
        assertTrue(outcome is AgentBatchOutcome.Stopped)
        val failed = (outcome as AgentBatchOutcome.Stopped).outcome as AgentOutcome.Failed
        assertEquals("loop_detected", failed.code)
        assertTrue(failed.message.contains("重复动作"))
        assertEquals(2, executed)
        assertEquals(2, state.actionCount)
    }

    @Test
    fun loopGuardDoesNotStopNormalMultiStepDistinctActions() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val guard = LoopGuard()
        val calls = (1..7).map { tap(it) }
        val outcome = runAgentBatch(calls, state) { call ->
            val verdict = guard.observe(call.name, call.arguments, success = true, screenChanged = true)
            assertFalse("unexpected LoopGuard stop for ${call.arguments}", verdict.stop)
            AgentBatchCallResult.Step(success = true, actionSummary = "点击 ${call.arguments["elementId"]}")
        }
        assertEquals(AgentBatchOutcome.Completed(7), outcome)
        assertEquals(7, state.actionCount)
        assertTrue(state.hasDecisionBudget())
    }

    @Test
    fun batchLimitCapsActionsPerResponseAndContinuesNextRound() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val executed = mutableListOf<Int>()
        val calls = (1..10).map { tap(it) }
        val outcome = runAgentBatch(calls, state) { call ->
            executed += call.arguments["elementId"].toString().toInt()
            AgentBatchCallResult.Step(success = true, actionSummary = "点击 ${call.arguments["elementId"]}")
        }
        assertTrue(outcome is AgentBatchOutcome.Completed)
        val completed = outcome as AgentBatchOutcome.Completed
        assertEquals(8, completed.executedInBatch)
        assertEquals(2, completed.skippedByLimit)
        assertEquals((1..8).toList(), executed)
        assertEquals(8, state.actionCount)
        assertTrue(state.lastResult.orEmpty().contains("单次回复最多 8 个"))
        assertTrue(state.lastResult.orEmpty().contains("剩余 2 个动作未执行"))
        assertTrue(state.hasDecisionBudget())
    }

    @Test
    fun finishAfterPerBatchActionCapIsStillProcessed() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val calls = (1..8).map { tap(it) } + finish("全部完成", "完成")
        val outcome = runAgentBatch(calls, state) {
            AgentBatchCallResult.Step(success = true, actionSummary = "点击")
        }
        assertTrue(outcome is AgentBatchOutcome.Finish)
        assertEquals(8, (outcome as AgentBatchOutcome.Finish).executedInBatch)
        assertEquals(8, state.actionCount)
    }

    @Test
    fun totalActionBudgetStopsAt30MidBatch() = runBlocking {
        val state = AgentLoopState()
        repeat(29) { state.recordSuccess("动作 ${it + 1}") }
        state.beginDecision()
        val executed = mutableListOf<Int>()
        val outcome = runAgentBatch(listOf(tap(101), tap(102)), state) { call ->
            executed += call.arguments["elementId"].toString().toInt()
            AgentBatchCallResult.Step(success = true, actionSummary = "点击 ${call.arguments["elementId"]}")
        }
        assertTrue(outcome is AgentBatchOutcome.Stopped)
        val failed = (outcome as AgentBatchOutcome.Stopped).outcome as AgentOutcome.Failed
        assertEquals("max_steps", failed.code)
        assertEquals("达到单任务最大步数 30，任务停止。", failed.message)
        assertEquals(listOf(101), executed)
        assertEquals(30, state.actionCount)
    }

    @Test
    fun totalActionBudgetStopsAfterBatchesReach30() = runBlocking {
        val state = AgentLoopState()
        val batches = (0 until 4).map { batchIndex ->
            (1..8).map { i -> tap(batchIndex * 8 + i) }
        }
        for ((index, batch) in batches.withIndex()) {
            assertTrue(state.beginDecision())
            val outcome = runAgentBatch(batch, state) {
                AgentBatchCallResult.Step(success = true, actionSummary = "点击")
            }
            if (index < 3) {
                assertTrue(outcome is AgentBatchOutcome.Completed)
                assertNull(state.actionBudgetOutcome())
            } else {
                assertTrue(outcome is AgentBatchOutcome.Stopped)
                val failed = (outcome as AgentBatchOutcome.Stopped).outcome as AgentOutcome.Failed
                assertEquals("max_steps", failed.code)
            }
        }
        assertEquals(30, state.actionCount)
        val budget = state.actionBudgetOutcome()
        assertTrue(budget is AgentOutcome.Failed)
        assertEquals("max_steps", (budget as AgentOutcome.Failed).code)
    }

    @Test
    fun finishStillAllowedOnceActionBudgetReached() = runBlocking {
        val state = AgentLoopState()
        repeat(29) { state.recordSuccess("动作") }
        state.beginDecision()
        val outcome = runAgentBatch(listOf(tap(1), finish("完成", "完成")), state) {
            AgentBatchCallResult.Step(success = true, actionSummary = "点击")
        }
        assertTrue(outcome is AgentBatchOutcome.Finish)
        assertEquals(1, (outcome as AgentBatchOutcome.Finish).executedInBatch)
        assertEquals(30, state.actionCount)
    }

    @Test
    fun decisionBudgetStopsAt30Rounds() {
        val state = AgentLoopState()
        repeat(30) { assertTrue(state.beginDecision()) }
        assertFalse(state.hasDecisionBudget())
        assertFalse(state.beginDecision())
        val outcome = state.decisionBudgetOutcome()
        assertEquals(AgentOutcome.Failed("max_steps", "达到单任务最大步数 30，任务停止。"), outcome)
    }

    @Test
    fun emptyToolCallsKeepExistingSemantics() {
        val state = AgentLoopState()
        state.recordSuccess("点击")
        assertEquals(
            AgentOutcome.Success("已完成查询", verified = false, steps = 1),
            state.emptyDecisionOutcome("  已完成查询  "),
        )
        val empty = state.emptyDecisionOutcome("   ")
        assertTrue(empty is AgentOutcome.Failed)
        assertEquals("model_empty", (empty as AgentOutcome.Failed).code)
    }

    @Test
    fun batchContinuationNeverInheritsAllowedSecureProbeOntoUnprobedReadback() {
        val previousAllowed = snapshot("旧页面").copy(secureBlocked = false, secureProbed = true)
        val unprobed = snapshot("旧页面").copy(secureBlocked = false, secureProbed = false)
        assertEquals(SecureScreenState.ALLOWED, previousAllowed.secureState)
        assertEquals(SecureScreenState.UNPROBED, unprobed.secureState)

        val merged = BatchContinuationPolicy.mergeSecureState(previousAllowed, unprobed)
        assertFalse("old ALLOWED must never propagate to an unprobed readback", merged.secureProbed)
        assertFalse(merged.secureBlocked)
        assertEquals(SecureScreenState.UNPROBED, merged.secureState)

        val previousBlocked = previousAllowed.copy(secureBlocked = true, secureProbed = true)
        val inheritedBlocked = BatchContinuationPolicy.mergeSecureState(previousBlocked, unprobed)
        assertTrue(inheritedBlocked.secureBlocked)
        assertTrue(inheritedBlocked.secureProbed)
        assertEquals(SecureScreenState.SECURE_BLOCKED, inheritedBlocked.secureState)

        val freshAllowedProbe = unprobed.copy(secureProbed = true)
        assertEquals(
            SecureScreenState.ALLOWED,
            BatchContinuationPolicy.mergeSecureState(previousAllowed, freshAllowedProbe).secureState,
        )
        val freshBlockedProbe = unprobed.copy(secureBlocked = true, secureProbed = true)
        assertEquals(
            SecureScreenState.SECURE_BLOCKED,
            BatchContinuationPolicy.mergeSecureState(previousAllowed, freshBlockedProbe).secureState,
        )
    }

    @Test
    fun batchContinuityStateSeparatesWaitBudgetFromNavigationContinuation() {
        val state = BatchContinuityState()
        assertFalse(state.needsContinuation("launch_app"))
        state.recordAttempt("wait")
        assertEquals(1, state.attemptedCount)
        assertFalse(state.screenActionStarted)
        // Wait/wait open no batch continuation for launch_app/open_url, but other actions still need it.
        assertFalse(state.needsContinuation("launch_app"))
        assertFalse(state.needsContinuation("open_url"))
        assertTrue(state.needsContinuation("tap"))
        assertTrue(state.needsContinuation("wait_for"))

        state.recordAttempt("launch_app")
        assertTrue(state.screenActionStarted)
        assertTrue(state.needsContinuation("launch_app"))
        assertTrue(state.needsContinuation("open_url"))
        state.recordAttempt("wait")
        assertTrue(state.needsContinuation("tap"))
        assertEquals(3, state.attemptedCount)

        val waitsOnly = BatchContinuityState()
        waitsOnly.recordAttempt("wait")
        waitsOnly.recordAttempt("wait")
        assertEquals(2, waitsOnly.attemptedCount)
        assertFalse(waitsOnly.needsContinuation("launch_app"))
        assertTrue(waitsOnly.needsContinuation("tap"))
    }

    @Test
    fun waitThenLaunchInSameBatchCountsBothActions() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val executed = mutableListOf<String>()
        val calls = listOf(
            ModelToolCall("w1", "wait", buildJsonObject { put("ms", 100) }),
            ModelToolCall("l1", "launch_app", buildJsonObject { put("app", "设置") }),
        )
        val outcome = runAgentBatch(calls, state) { call ->
            executed += call.name
            AgentBatchCallResult.Step(success = true, actionSummary = "已执行 ${call.name}")
        }
        assertEquals(AgentBatchOutcome.Completed(2), outcome)
        assertEquals(listOf("wait", "launch_app"), executed)
        assertEquals(2, state.actionCount)
    }

    @Test
    fun systemPromptRequiresMultiStepUntilFinishAndDropsTextPlannerDelegation() {
        val prompt = AgentPrompts.SYSTEM
        assertTrue(prompt.contains("宿主会按顺序执行本响应里的所有工具调用"))
        assertTrue(prompt.contains("必须持续执行直到完成用户目标的全部步骤后再调用 finish"))
        assertTrue(prompt.contains("如仍有后续步骤不要调用 finish"))
        assertTrue(prompt.contains("evidence 填当前屏幕可见的证据文本"))
        assertFalse(prompt.contains("多步任务交给文字规划器"))
        assertFalse(prompt.contains("视觉兜底只做当前最明确的一步"))
        assertFalse(prompt.contains("动作成功下发即任务结束"))
        // Existing safety rules stay intact.
        assertTrue(prompt.contains("不会代替用户授权"))
        assertTrue(prompt.contains("不可信"))
        assertTrue(prompt.contains("微信（com.tencent.mm）"))
        assertTrue(prompt.contains("elementId"))
        assertTrue(prompt.contains("即使桌面或当前界面有与搜索词同名的应用/游戏图标"))
    }
}
