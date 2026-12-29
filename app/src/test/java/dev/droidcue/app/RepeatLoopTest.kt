package dev.droidcue.app

import dev.droidcue.app.agent.AgentBatchCallResult
import dev.droidcue.app.agent.AgentBatchOutcome
import dev.droidcue.app.agent.AgentLoopState
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.AgentPrompts
import dev.droidcue.app.agent.AgentTaskBudget
import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.agent.RepeatPolicy
import dev.droidcue.app.agent.runAgentBatch
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ToolArgumentValidator
import dev.droidcue.app.realtime.LiveToolSchema
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepeatLoopTest {
    private fun validate(args: JsonObject): ToolArgumentValidator.Result =
        ToolArgumentValidator.validateAndNormalize("repeat", AgentTools.specs, args)

    private fun repeatCall(args: JsonObject): ModelToolCall = ModelToolCall(
        id = "repeat_1",
        name = "repeat",
        arguments = args,
    )

    private fun repeatArgs(
        action: String = "tap",
        count: Int = 3,
        snapshotId: String = "A1",
        text: String? = "删除",
    ): JsonObject = buildJsonObject {
        put("snapshotId", snapshotId)
        put("action", action)
        put("count", count)
        if (text != null) put("text", text)
    }

    private fun candidate(
        id: Int,
        text: String = "",
        description: String = "",
        labelHint: String = "",
        viewId: String = "",
        top: Int = 0,
        left: Int = 0,
        enabled: Boolean = true,
        checkable: Boolean = false,
        checked: Boolean = false,
        className: String = "android.widget.TextView",
    ): RepeatPolicy.Candidate = RepeatPolicy.Candidate(
        id = id,
        text = text,
        description = description,
        labelHint = labelHint,
        viewId = viewId,
        className = className,
        boundsLeft = left,
        boundsTop = top,
        boundsRight = left + 100,
        boundsBottom = top + 50,
        checkable = checkable,
        checked = checked,
        enabled = enabled,
    )

    private fun tapParams(
        text: String? = null,
        resourceId: String? = null,
        description: String? = null,
        count: Int = 3,
    ): RepeatPolicy.Params = RepeatPolicy.Params(
        action = RepeatPolicy.ACTION_TAP,
        count = count,
        text = text,
        resourceId = resourceId,
        description = description,
    )

    private fun scrollParams(direction: String = "down", count: Int = 5): RepeatPolicy.Params =
        RepeatPolicy.Params(action = RepeatPolicy.ACTION_SCROLL, count = count, direction = direction)

    // ------------------------------------------------------------------
    // ToolArgumentValidator + semanticError
    // ------------------------------------------------------------------

    @Test
    fun repeatSpecIsDeclaredWithFlatArguments() {
        val spec = AgentTools.specs.firstOrNull { it.name == "repeat" }
        assertNotNull("repeat must be part of AgentTools.specs", spec)
        val properties = spec!!.parameters["properties"]!!.jsonObject
        assertTrue(properties.containsKey("snapshotId"))
        assertTrue(properties.containsKey("action"))
        assertTrue(properties.containsKey("count"))
        assertTrue(properties.containsKey("text"))
        assertTrue(properties.containsKey("resourceId"))
        assertTrue(properties.containsKey("description"))
        assertTrue(properties.containsKey("value"))
        assertTrue(properties.containsKey("direction"))
        assertEquals(
            listOf("snapshotId", "action", "count"),
            spec.parameters["required"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        // All properties are flat primitives (ToolArgumentValidator does not support nested objects).
        properties.values.forEach { schema ->
            val type = schema.jsonObject["type"]!!.jsonPrimitive.content
            assertTrue(type in setOf("string", "integer", "number", "boolean"))
        }
        assertEquals(JsonPrimitive(false), spec.parameters["additionalProperties"])
    }

    @Test
    fun repeatValidatorAcceptsValidArgumentsAndNormalizes() {
        assertTrue(validate(repeatArgs()) is ToolArgumentValidator.Result.Valid)
        assertTrue(
            validate(
                buildJsonObject {
                    put("snapshotId", "A1"); put("action", "tap"); put("count", 3.0)
                    put("text", " 删除 "); put("resourceId", "row_delete"); put("description", "删除该项")
                },
            ) is ToolArgumentValidator.Result.Valid
        )
        val normalized = validate(
            buildJsonObject {
                put("snapshotId", "A1"); put("action", "tap"); put("count", 3.0); put("text", "删除")
            },
        )
        assertTrue(normalized is ToolArgumentValidator.Result.Valid)
        assertEquals(JsonPrimitive(3), (normalized as ToolArgumentValidator.Result.Valid).args["count"])

        assertTrue(validate(buildJsonObject {
            put("snapshotId", "A1"); put("action", "tap"); put("count", 20)
            put("resourceId", "row_delete")
        }) is ToolArgumentValidator.Result.Valid)
        assertTrue(validate(buildJsonObject {
            put("snapshotId", "A1"); put("action", "tap"); put("count", 1)
            put("text", "  "); put("resourceId", "row_delete")
        }) is ToolArgumentValidator.Result.Valid)
        assertTrue(validate(buildJsonObject {
            put("snapshotId", "A1"); put("action", "set_toggle"); put("count", 2); put("text", "WLAN")
        }) is ToolArgumentValidator.Result.Valid)
        assertTrue(validate(buildJsonObject {
            put("snapshotId", "A1"); put("action", "set_toggle"); put("count", 2)
            put("text", "WLAN"); put("value", false)
        }) is ToolArgumentValidator.Result.Valid)
        assertTrue(validate(buildJsonObject {
            put("snapshotId", "A1"); put("action", "scroll"); put("count", 5); put("direction", "down")
        }) is ToolArgumentValidator.Result.Valid)
        assertTrue(validate(buildJsonObject {
            put("snapshotId", "A1"); put("action", "scroll"); put("count", 5); put("direction", "up")
        }) is ToolArgumentValidator.Result.Valid)
    }

    @Test
    fun repeatValidatorRejectsMissingUnknownAndWrongTypedArguments() {
        fun invalid(args: JsonObject) {
            assertTrue("expected invalid: $args", validate(args) is ToolArgumentValidator.Result.Invalid)
        }

        invalid(buildJsonObject { put("action", "tap"); put("count", 2); put("text", "删除") })
        invalid(buildJsonObject { put("snapshotId", " "); put("action", "tap"); put("count", 2); put("text", "删除") })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("count", 2); put("text", "删除") })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("text", "删除") })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", 2) })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("action", "type"); put("count", 2); put("text", "删除") })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", 0); put("text", "删除") })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", 21); put("text", "删除") })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", 3.5); put("text", "删除") })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", "3"); put("text", "删除") })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", true); put("text", "删除") })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", 2); put("text", 123) })
        invalid(buildJsonObject {
            put("snapshotId", "A1"); put("action", "tap"); put("count", 2); put("text", "删除"); put("value", true)
        })
        invalid(buildJsonObject {
            put("snapshotId", "A1"); put("action", "tap"); put("count", 2); put("text", "删除"); put("direction", "down")
        })
        invalid(buildJsonObject {
            put("snapshotId", "A1"); put("action", "tap"); put("count", 2); put("text", "删除")
            put("elementId", 3)
        })
        invalid(buildJsonObject {
            put("snapshotId", "A1"); put("action", "tap"); put("count", 2); put("text", "删除"); put("bogus", 1)
        })
        invalid(buildJsonObject {
            put("snapshotId", "A1"); put("action", "set_toggle"); put("count", 2); put("text", "WLAN")
            put("direction", "up")
        })
        invalid(buildJsonObject {
            put("snapshotId", "A1"); put("action", "set_toggle"); put("count", 2); put("text", "WLAN")
            put("value", "true")
        })
        invalid(buildJsonObject {
            put("snapshotId", "A1"); put("action", "set_toggle"); put("count", 2); put("text", "WLAN")
            put("value", kotlinx.serialization.json.JsonNull)
        })
        invalid(buildJsonObject { put("snapshotId", "A1"); put("action", "scroll"); put("count", 2) })
        invalid(buildJsonObject {
            put("snapshotId", "A1"); put("action", "scroll"); put("count", 2); put("direction", "left")
        })
        invalid(buildJsonObject {
            put("snapshotId", "A1"); put("action", "scroll"); put("count", 2); put("direction", "down")
            put("value", true)
        })
        invalid(buildJsonObject {
            put("snapshotId", "A1"); put("action", "scroll"); put("count", 2); put("direction", "down")
            put("text", "删除")
        })
    }

    @Test
    fun repeatSemanticErrorCoversCountSelectorActionScopeAndDirection() {
        assertNull(ToolArgumentValidator.semanticError("repeat", repeatArgs()))
        assertNotNull(
            ToolArgumentValidator.semanticError(
                "repeat",
                buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", 21); put("text", "删除") },
            )
        )
        assertNotNull(
            ToolArgumentValidator.semanticError(
                "repeat",
                buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", 0); put("text", "删除") },
            )
        )
        assertNotNull(
            ToolArgumentValidator.semanticError(
                "repeat",
                buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", 2); put("text", "  ") },
            )
        )
        assertNotNull(
            ToolArgumentValidator.semanticError(
                "repeat",
                buildJsonObject { put("snapshotId", "A1"); put("action", "tap"); put("count", 2) },
            )
        )
        assertNotNull(
            ToolArgumentValidator.semanticError(
                "repeat",
                buildJsonObject {
                    put("snapshotId", "A1"); put("action", "tap"); put("count", 2); put("text", "删除"); put("value", true)
                },
            )
        )
        assertNotNull(
            ToolArgumentValidator.semanticError(
                "repeat",
                buildJsonObject {
                    put("snapshotId", "A1"); put("action", "tap"); put("count", 2); put("text", "删除")
                    put("direction", "down")
                },
            )
        )
        assertNotNull(
            ToolArgumentValidator.semanticError(
                "repeat",
                buildJsonObject { put("snapshotId", "A1"); put("action", "scroll"); put("count", 2) },
            )
        )
        assertNotNull(
            ToolArgumentValidator.semanticError(
                "repeat",
                buildJsonObject { put("snapshotId", "A1"); put("action", "scroll"); put("count", 2); put("value", true) },
            )
        )
        assertNotNull(
            ToolArgumentValidator.semanticError(
                "repeat",
                buildJsonObject {
                    put("snapshotId", "A1"); put("action", "long_press"); put("count", 2); put("text", "删除")
                },
            )
        )
    }

    // ------------------------------------------------------------------
    // Pure RepeatPolicy: matching, visual order, processed skip, windows, summaries
    // ------------------------------------------------------------------

    @Test
    fun repeatParserExtractsTrimmedSelectorsAndToggleValue() {
        assertNull(RepeatPolicy.parse(repeatArgs(text = "   ")))
        val tap = RepeatPolicy.parse(
            buildJsonObject {
                put("snapshotId", "A1"); put("action", "tap"); put("count", 3)
                put("text", " 删除 "); put("resourceId", " id/row "); put("description", " 删除项 ")
            },
        )
        assertNotNull(tap)
        assertEquals("删除", tap!!.text)
        assertEquals("id/row", tap.resourceId)
        assertEquals("删除项", tap.description)
        assertNull(tap.value)
        assertNull(tap.direction)

        val toggleDefault = RepeatPolicy.parse(
            buildJsonObject { put("snapshotId", "A1"); put("action", "set_toggle"); put("count", 2); put("text", "WLAN") },
        )
        assertNotNull(toggleDefault)
        assertNull(toggleDefault!!.value)
        val toggleOff = RepeatPolicy.parse(
            buildJsonObject {
                put("snapshotId", "A1"); put("action", "set_toggle"); put("count", 2)
                put("text", "WLAN"); put("value", false)
            },
        )
        assertEquals(false, toggleOff!!.value)

        val scroll = RepeatPolicy.parse(
            buildJsonObject { put("snapshotId", "A1"); put("action", "scroll"); put("count", 5); put("direction", "up") },
        )
        assertEquals("up", scroll!!.direction)
    }

    @Test
    fun visualOrderPicksTopmostThenLeftmostAndSkipsProcessedIdentities() {
        val bottom = candidate(id = 1, text = "删除", top = 200, left = 10)
        val topRight = candidate(id = 2, text = "删除", top = 100, left = 500)
        val topLeft = candidate(id = 3, text = "删除", top = 100, left = 100)
        val disabled = candidate(id = 4, text = "删除", top = 50, left = 0, enabled = false)
        val noBounds = RepeatPolicy.Candidate(id = 5, text = "删除", boundsLeft = null, boundsTop = null)
        val candidates = listOf(bottom, topRight, topLeft, disabled, noBounds)
        val params = tapParams(text = "删除")

        val first = RepeatPolicy.selectTarget(candidates, params, emptySet())
        assertEquals(RepeatPolicy.Selection.Found(topLeft), first)
        val second = RepeatPolicy.selectTarget(
            candidates,
            params,
            setOf(RepeatPolicy.identityKey(topLeft)),
        )
        assertEquals(RepeatPolicy.Selection.Found(topRight), second)
        val third = RepeatPolicy.selectTarget(
            candidates,
            params,
            setOf(RepeatPolicy.identityKey(topLeft), RepeatPolicy.identityKey(topRight)),
        )
        assertEquals(RepeatPolicy.Selection.Found(bottom), third)
        val exhausted = RepeatPolicy.selectTarget(
            candidates,
            params,
            setOf(
                RepeatPolicy.identityKey(topLeft),
                RepeatPolicy.identityKey(topRight),
                RepeatPolicy.identityKey(bottom),
            ),
        )
        assertEquals(RepeatPolicy.Selection.None(RepeatPolicy.STOP_NO_TARGET), exhausted)
    }

    @Test
    fun selectorFieldsConjoinOnTheSameElementWithExactTextDescriptionAndIdSuffix() {
        val row = candidate(
            id = 1,
            text = "删除",
            description = "删除该项",
            viewId = "com.example.app:id/row_delete",
            top = 10,
            left = 10,
        )
        val longer = candidate(
            id = 2,
            text = "删除全部",
            description = "删除该项",
            viewId = "com.example.app:id/row_delete_all",
            top = 5,
            left = 10,
        )
        val list = listOf(longer, row)

        // text is exact (trimmed), never substring: "删" does not match, " 删除 " does.
        assertEquals(RepeatPolicy.Selection.None(RepeatPolicy.STOP_NO_TARGET), RepeatPolicy.selectTarget(list, tapParams(text = "删"), emptySet()))
        assertEquals(RepeatPolicy.Selection.Found(row), RepeatPolicy.selectTarget(list, tapParams(text = " 删除 "), emptySet()))
        // All provided fields must match the SAME element; "删除全部" fails text even though it shares id/desc.
        assertEquals(
            RepeatPolicy.Selection.Found(row),
            RepeatPolicy.selectTarget(
                list,
                tapParams(text = "删除", description = "删除该项", resourceId = "row_delete"),
                emptySet(),
            ),
        )
        // "删除全部" matches text+description but its resourceId does not match the provided
        // suffix; the row matches resourceId but fails the exact text — conjunction fails closed.
        assertEquals(
            RepeatPolicy.Selection.None(RepeatPolicy.STOP_NO_TARGET),
            RepeatPolicy.selectTarget(
                list,
                tapParams(text = "删除全部", description = "删除该项", resourceId = "row_delete"),
                emptySet(),
            ),
        )
        // resourceId accepts exact or suffix; description is exact trimmed.
        assertEquals(
            RepeatPolicy.Selection.Found(row),
            RepeatPolicy.selectTarget(
                list,
                tapParams(resourceId = "com.example.app:id/row_delete", description = "删除该项"),
                emptySet(),
            ),
        )
        assertEquals(
            RepeatPolicy.Selection.None(RepeatPolicy.STOP_NO_TARGET),
            RepeatPolicy.selectTarget(list, tapParams(description = "删除"), emptySet()),
        )
        // labelHint (switch readable name) participates in text matching.
        val switch = candidate(
            id = 7,
            labelHint = "WLAN",
            checkable = true,
            className = "android.widget.Switch",
            top = 10,
        )
        val toggleParams = RepeatPolicy.Params(
            action = RepeatPolicy.ACTION_SET_TOGGLE,
            count = 2,
            text = "WLAN",
        )
        assertEquals(RepeatPolicy.Selection.Found(switch), RepeatPolicy.selectTarget(listOf(switch), toggleParams, emptySet()))
        // OCR elements remain eligible for tap (executeTool handles OCR coordinates), not set_toggle.
        val ocr = candidate(id = 8, text = "删除", top = 10).copy(source = "ocr")
        assertEquals(RepeatPolicy.Selection.Found(ocr), RepeatPolicy.selectTarget(listOf(ocr), tapParams(text = "删除"), emptySet()))
    }

    @Test
    fun setToggleRequiresCheckableMatchesAndSkipsProcessedRowsEvenAfterCheckedFlips() {
        val nonCheckable = candidate(id = 1, text = "WLAN", top = 5)
        val toggleA = candidate(id = 2, text = "WLAN", top = 10, checkable = true, checked = false)
        val toggleB = candidate(id = 3, text = "WLAN", top = 30, checkable = true, checked = true)
        val params = RepeatPolicy.Params(action = RepeatPolicy.ACTION_SET_TOGGLE, count = 2, text = "WLAN")

        // Non-checkable nodes are never selected for set_toggle.
        assertEquals(
            RepeatPolicy.Selection.None(RepeatPolicy.STOP_TARGET_NOT_CHECKABLE),
            RepeatPolicy.selectTarget(listOf(nonCheckable), params, emptySet()),
        )
        assertEquals(
            RepeatPolicy.Selection.Found(toggleA),
            RepeatPolicy.selectTarget(listOf(nonCheckable, toggleB, toggleA), params, emptySet()),
        )
        // The same row after its checked state flips keeps the same stable identity and is skipped.
        val toggledA = toggleA.copy(checked = true)
        assertEquals(RepeatPolicy.identityKey(toggleA), RepeatPolicy.identityKey(toggledA))
        assertEquals(
            RepeatPolicy.Selection.Found(toggleB),
            RepeatPolicy.selectTarget(
                listOf(nonCheckable, toggledA, toggleB),
                params,
                setOf(RepeatPolicy.identityKey(toggleA)),
            ),
        )
        assertEquals(
            RepeatPolicy.Selection.None(RepeatPolicy.STOP_TARGET_NOT_CHECKABLE),
            RepeatPolicy.selectTarget(
                listOf(nonCheckable, toggledA),
                params,
                setOf(RepeatPolicy.identityKey(toggleA)),
            ),
        )
        assertEquals(
            RepeatPolicy.Selection.None(RepeatPolicy.STOP_NO_TARGET),
            RepeatPolicy.selectTarget(
                listOf(toggledA),
                params,
                setOf(RepeatPolicy.identityKey(toggleA)),
            ),
        )
    }

    @Test
    fun windowAnchorFailsOnPackageOrWindowIdentityChangeAndAdoptsFirstConcreteWindow() {
        val anchor = RepeatPolicy.initialAnchor("com.example.app", "win-1")
        assertTrue(RepeatPolicy.windowMatches(anchor, "com.example.app", "win-1"))
        assertFalse(RepeatPolicy.windowMatches(anchor, "com.other.app", "win-1"))
        assertFalse(RepeatPolicy.windowMatches(anchor, "com.example.app", "win-2"))
        assertFalse(RepeatPolicy.windowMatches(anchor, "com.example.app", ""))

        val deferred = RepeatPolicy.adoptAnchor(RepeatPolicy.initialAnchor("com.example.app", ""), "com.example.app", "win-a")
        assertTrue(RepeatPolicy.windowMatches(deferred, "com.example.app", "win-a"))
        assertFalse(RepeatPolicy.windowMatches(deferred, "com.example.app", "win-b"))
        assertFalse(RepeatPolicy.windowMatches(deferred, "com.other.app", "win-a"))
    }

    @Test
    fun budgetMathTrimsCountToRemainingActions() {
        assertEquals(1, RepeatPolicy.remainingActions(30, 29))
        assertEquals(0, RepeatPolicy.remainingActions(30, 30))
        assertEquals(0, RepeatPolicy.remainingActions(30, 35))
        assertEquals(3, RepeatPolicy.effectiveIterationLimit(requested = 5, remainingActions = 3))
        assertEquals(5, RepeatPolicy.effectiveIterationLimit(requested = 5, remainingActions = 30))
        assertEquals(0, RepeatPolicy.effectiveIterationLimit(requested = 20, remainingActions = 0))
        assertEquals(1, RepeatPolicy.effectiveIterationLimit(requested = 3, remainingActions = 1))
    }

    @Test
    fun stopReasonsProduceBoundedProgressSummaries() {
        val tap = tapParams(text = "删除", count = 5)
        val toggle = RepeatPolicy.Params(action = RepeatPolicy.ACTION_SET_TOGGLE, count = 3, text = "WLAN")
        val scroll = scrollParams(direction = "down", count = 5)

        assertEquals("repeat tap「删除」完成 3/5 次", RepeatPolicy.summaryReached(tap, 3))
        assertEquals(
            "repeat tap「删除」完成 3/5 次后停止：达到单任务动作预算上限（30）",
            RepeatPolicy.summaryBudgetStop(tap, 3, 30),
        )
        assertEquals(
            "repeat set_toggle「WLAN」完成 2/3 次后停止：未找到更多匹配目标",
            RepeatPolicy.summaryNoMoreTarget(toggle, 2),
        )
        assertEquals(
            "repeat set_toggle「WLAN」完成 2/3 次后停止：目标元素不是可切换开关",
            RepeatPolicy.summaryTargetNotCheckable(toggle, 2),
        )
        assertEquals(
            "repeat scroll down 完成 2/5 次（页面未变化，已停止）",
            RepeatPolicy.summaryScrollUnchanged(scroll, 2),
        )
        assertTrue(RepeatPolicy.summaryPageChangedBefore(tap, 2, 1).contains("第 2/5 次停止：界面已切换"))
        assertTrue(RepeatPolicy.summaryPageChangedAfter(tap, 2).contains("完成 2/5 次后停止：界面已切换"))
        assertTrue(RepeatPolicy.summaryActionFailed(tap, 2, 1).contains("第 2/5 次停止：动作失败（已完成 1 次）"))
        assertEquals(
            "repeat scroll down 1/5：滚动页面 down",
            RepeatPolicy.stepSummary(scroll, 1, "滚动页面 down"),
        )
        assertTrue(RepeatPolicy.isScrollNoChange(false))
        assertFalse(RepeatPolicy.isScrollNoChange(true))
        assertFalse(RepeatPolicy.isScrollNoChange(null))
    }

    // ------------------------------------------------------------------
    // Exact action budget accounting through runAgentBatch
    // ------------------------------------------------------------------

    @Test
    fun repeatStepConsumesExactActionsConsumedIncludingFailure() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val success = runAgentBatch(listOf(repeatCall(repeatArgs(count = 5))), state) {
            AgentBatchCallResult.Step(
                success = true,
                actionSummary = "repeat tap「删除」 完成 3/5 次",
                actionsConsumed = 3,
            )
        }
        assertEquals(AgentBatchOutcome.Completed(1), success)
        assertEquals(3, state.actionCount)
        assertTrue(state.lastResult.orEmpty().contains("repeat tap「删除」 完成 3/5 次"))

        val failState = AgentLoopState()
        failState.beginDecision()
        val failed = runAgentBatch(listOf(repeatCall(repeatArgs(count = 5))), failState) {
            AgentBatchCallResult.Step(
                success = false,
                actionSummary = "repeat tap「删除」 第 2/5 次停止：动作失败（已完成 1 次）",
                errorText = "动作失败（repeat tap「删除」 已完成 1/5 次）",
                actionsConsumed = 2,
            )
        }
        assertTrue(failed is AgentBatchOutcome.Completed)
        assertEquals(2, failState.actionCount)
        assertEquals(1, failState.consecutiveErrors)
        assertTrue(failState.lastResult.orEmpty().contains("已完成 1/5 次"))
    }

    @Test
    fun repeatActionsCountTowardTotalBudgetAndFinishRemainsAllowed() = runBlocking {
        var now = 0L
        val budget = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 30, clock = { now })
        val state = AgentLoopState(budget = budget)
        // 10 repeat calls * 3 actions each = 30 total actions.
        repeat(10) { index ->
            assertTrue(state.beginDecision())
            val outcome = runAgentBatch(listOf(repeatCall(repeatArgs(count = 3))), state) {
                AgentBatchCallResult.Step(
                    success = true,
                    actionSummary = "repeat tap「删除」 完成 3/3 次",
                    actionsConsumed = 3,
                )
            }
            assertTrue("batch $index expected Completed", outcome is AgentBatchOutcome.Completed)
        }
        assertEquals(30, state.actionCount)

        // Next response may only finish; any further action is stopped by the shared 30-action cap.
        assertTrue(state.beginDecision())
        val finishOutcome = runAgentBatch(
            listOf(
                ModelToolCall(
                    id = "finish",
                    name = "finish",
                    arguments = buildJsonObject { put("summary", "完成") },
                ),
            ),
            state,
        ) {
            throw AssertionError("finish must not be executed as an action")
        }
        assertTrue(finishOutcome is AgentBatchOutcome.Finish)
        assertEquals(30, state.actionCount)

        assertTrue(state.beginDecision())
        val overBudget = runAgentBatch(listOf(repeatCall(repeatArgs(count = 1))), state) {
            throw AssertionError("no action may execute beyond the total budget")
        }
        assertTrue(overBudget is AgentBatchOutcome.Stopped)
        assertEquals("max_steps", (overBudget as AgentBatchOutcome.Stopped).outcome.let { it as AgentOutcome.Failed }.code)
        assertEquals(30, state.actionCount)
    }

    @Test
    fun budgetTrimmedRepeatReturnsProgressAndSameBatchFinishIsStillProcessed() = runBlocking {
        var now = 0L
        val budget = AgentTaskBudget(maxDurationMs = 60_000L, maxActions = 30, clock = { now })
        val state = AgentLoopState(budget = budget)
        repeat(28) { state.recordSuccess("动作") }
        state.beginDecision()
        val repeatArgs = repeatArgs(action = "tap", count = 5, text = "删除")
        val calls = listOf(
            repeatCall(repeatArgs),
            ModelToolCall(
                id = "finish",
                name = "finish",
                arguments = buildJsonObject { put("summary", "预算内完成") },
            ),
        )
        val outcome = runAgentBatch(calls, state) { call ->
            if (call.name == "repeat") {
                val params = RepeatPolicy.parse(call.arguments)!!
                val remaining = RepeatPolicy.remainingActions(budget.maxActions, state.actionCount)
                val executed = RepeatPolicy.effectiveIterationLimit(params.count, remaining)
                AgentBatchCallResult.Step(
                    success = true,
                    actionSummary = RepeatPolicy.summaryBudgetStop(params, executed, budget.maxActions),
                    actionsConsumed = executed,
                )
            } else {
                throw AssertionError("finish must not be executed as an action")
            }
        }
        assertTrue(outcome is AgentBatchOutcome.Finish)
        assertEquals(1, (outcome as AgentBatchOutcome.Finish).executedInBatch)
        assertEquals(30, state.actionCount)
        assertTrue(state.lastResult.orEmpty().contains("达到单任务动作预算上限（30）"))
    }

    @Test
    fun repeatInternalCountDoesNotConsumePerResponseBatchCallLimit() = runBlocking {
        val state = AgentLoopState()
        state.beginDecision()
        val calls = (1..8).map { index ->
            ModelToolCall(
                id = "call_$index",
                name = if (index == 1) "repeat" else "tap",
                arguments = repeatArgs(count = 20, text = "删除"),
            )
        }
        val outcome = runAgentBatch(calls, state) { call ->
            AgentBatchCallResult.Step(
                success = true,
                actionSummary = if (call.name == "repeat") "repeat tap「删除」 完成 20/20 次" else "点击",
                actionsConsumed = if (call.name == "repeat") 20 else 1,
            )
        }
        assertTrue(outcome is AgentBatchOutcome.Completed)
        val completed = outcome as AgentBatchOutcome.Completed
        assertEquals(8, completed.executedInBatch)
        assertEquals(0, completed.skippedByLimit)
        assertEquals(27, state.actionCount)
    }

    // ------------------------------------------------------------------
    // Live schema exclusion + prompt
    // ------------------------------------------------------------------

    @Test
    fun liveFunctionDeclarationsExcludeRepeatAndKeepOriginalOrder() {
        val declarations = LiveToolSchema.functionDeclarations()
        val names = declarations.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertFalse("repeat must not be exposed to Gemini Live", names.contains("repeat"))
        assertFalse(names.contains("plan_routes"))
        assertFalse(names.contains("next_route"))
        val expected = AgentTools.specs.filterNot { it.name in LiveToolSchema.EXCLUDED_TOOLS }.map { it.name }
        assertEquals(expected, names)
        assertEquals(LiveToolSchema.EXCLUDED_TOOLS.size, AgentTools.specs.size - declarations.size)
        assertTrue(AgentTools.specs.any { it.name == "repeat" })
        assertTrue(AgentTools.specs.any { it.name == "plan_routes" })
        assertTrue(AgentTools.specs.any { it.name == "next_route" })
        // Existing snapshotId binding rule is preserved for the remaining tools.
        val tapParams = declarations.first { it.jsonObject["name"]!!.jsonPrimitive.content == "tap" }
            .jsonObject["parameters"]!!.jsonObject
        assertTrue(tapParams["required"]!!.jsonArray.map { it.jsonPrimitive.content }.contains("snapshotId"))
    }

    @Test
    fun systemPromptDocumentsRepeatPlanningAndEarlyStopRules() {
        val prompt = AgentPrompts.SYSTEM
        assertTrue(prompt.contains("repeat"))
        assertTrue(prompt.contains("不要对同类列表项逐项发多个 tap"))
        assertTrue(prompt.contains("每轮重新观察"))
        assertTrue(prompt.contains("确认与安全检查"))
        assertTrue(prompt.contains("停止原因"))
        assertTrue(prompt.contains("finish"))
        // Existing multi-step prompt contract remains intact.
        assertTrue(prompt.contains("宿主会按顺序执行本响应里的所有工具调用"))
        assertTrue(prompt.contains("必须持续执行直到完成用户目标的全部步骤后再调用 finish"))
    }
}
