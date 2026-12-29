package dev.droidcue.app

import dev.droidcue.app.agent.AgentLoopState
import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.agent.BatchCallBinding
import dev.droidcue.app.agent.BatchSnapshotBindingPolicy
import dev.droidcue.app.agent.WaitPolicy
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ToolArgumentValidator
import dev.droidcue.app.realtime.LiveToolPolicy
import dev.droidcue.app.realtime.LiveToolSchema
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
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

class WaitToolTest {
    @Test
    fun schemaRequiresIntegerMsWithoutSnapshotId() {
        val spec = AgentTools.specs.firstOrNull { it.name == "wait" }
        assertNotNull("wait must be part of AgentTools.specs", spec)
        val parameters = spec!!.parameters
        assertEquals(listOf("ms"), parameters["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        val properties = parameters["properties"]!!.jsonObject
        assertTrue(properties.containsKey("ms"))
        assertFalse(properties.containsKey("snapshotId"))
        assertEquals("integer", properties["ms"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val declarations = LiveToolSchema.functionDeclarations()
        val names = declarations.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("wait must be exposed to Live via AgentTools.specs", names.contains("wait"))

        // repeat deliberately stays limited to tap/set_toggle/scroll.
        val repeat = AgentTools.specs.first { it.name == "repeat" }
        val actions = repeat.parameters["properties"]!!.jsonObject["action"]!!.jsonObject["enum"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertFalse(actions.contains("wait"))
        assertEquals(setOf("tap", "set_toggle", "scroll"), actions.toSet())
    }

    @Test
    fun validationEnforcesRangeAndTypeAndToleratesStraySnapshotId() {
        fun validate(args: JsonObject): ToolArgumentValidator.Result =
            ToolArgumentValidator.validateAndNormalize("wait", AgentTools.specs, args)

        assertTrue(validate(buildJsonObject { put("ms", 100) }) is ToolArgumentValidator.Result.Valid)
        assertTrue(validate(buildJsonObject { put("ms", 10_000) }) is ToolArgumentValidator.Result.Valid)
        val normalized = validate(buildJsonObject { put("ms", 500.0) })
        assertTrue(normalized is ToolArgumentValidator.Result.Valid)
        assertEquals("500", (normalized as ToolArgumentValidator.Result.Valid).args["ms"]!!.jsonPrimitive.content)
        // Stray snapshotId is ignored, exactly like other screen-independent tools.
        assertTrue(validate(buildJsonObject { put("ms", 500); put("snapshotId", "A1") }) is ToolArgumentValidator.Result.Valid)
        assertNull(LiveToolSchema.validate("wait", buildJsonObject { put("ms", 500) }))
        assertNull(LiveToolSchema.validate("wait", buildJsonObject { put("ms", 500); put("snapshotId", "A1") }))

        assertTrue(validate(JsonObject(emptyMap())) is ToolArgumentValidator.Result.Invalid)
        assertTrue(validate(buildJsonObject { put("ms", 99) }) is ToolArgumentValidator.Result.Invalid)
        assertTrue(validate(buildJsonObject { put("ms", 10_001) }) is ToolArgumentValidator.Result.Invalid)
        assertTrue(validate(buildJsonObject { put("ms", "500") }) is ToolArgumentValidator.Result.Invalid)
        assertTrue(validate(buildJsonObject { put("ms", 500.5) }) is ToolArgumentValidator.Result.Invalid)
        assertTrue(validate(buildJsonObject { put("ms", 500); put("bogus", 1) }) is ToolArgumentValidator.Result.Invalid)
        assertNotNull(LiveToolSchema.validate("wait", JsonObject(emptyMap())))
        assertNotNull(LiveToolSchema.validate("wait", buildJsonObject { put("ms", 10_001) }))
        // wait_for is unchanged: text is still required.
        assertNotNull(
            ToolArgumentValidator.validate(
                "wait_for",
                AgentTools.specs,
                buildJsonObject { put("snapshotId", "A1") },
            ),
        )
    }

    @Test
    fun effectiveMsClampsToSchemaAndRemainingBudget() {
        assertEquals(500L, WaitPolicy.effectiveMs(500, null))
        assertEquals(WaitPolicy.MAX_MS.toLong(), WaitPolicy.effectiveMs(60_000, null))
        assertEquals(WaitPolicy.MIN_MS.toLong(), WaitPolicy.effectiveMs(10, null))
        assertEquals(1_200L, WaitPolicy.effectiveMs(5_000, 1_200L))
        assertEquals(0L, WaitPolicy.effectiveMs(5_000, 0L))
        assertEquals(0L, WaitPolicy.effectiveMs(5_000, -50L))
    }

    @Test
    fun awaitWaitsInCancellableSlicesAndCompletes() = runBlocking {
        val slices = mutableListOf<Long>()
        val result = WaitPolicy.await(250, remainingBudgetMs = null, isCancelled = { false }, pause = { slices += it })
        assertEquals(WaitPolicy.Result.Completed(250), result)
        assertEquals(listOf(100L, 100L, 50L), slices)
    }

    @Test
    fun awaitStopsBetweenSlicesWhenCancelled() = runBlocking {
        var cancelled = false
        val slices = mutableListOf<Long>()
        val result = WaitPolicy.await(
            requestedMs = 500,
            remainingBudgetMs = null,
            isCancelled = { cancelled },
            pause = {
                slices += it
                cancelled = true
            },
        )
        assertEquals(WaitPolicy.Result.Cancelled, result)
        assertEquals(listOf(100L), slices)
    }

    @Test
    fun h06DelayedFirstWaitSliceHitsAbsoluteDeadlineImmediatelyWithoutMoreSleeps() = runBlocking {
        var now = 1_000L
        val slices = mutableListOf<Long>()
        val result = WaitPolicy.await(
            requestedMs = 1_000,
            remainingBudgetMs = 1_000,
            isCancelled = { false },
            deadlineElapsedMs = 2_000L,
            clock = { now },
            pause = { ms ->
                slices += ms
                // Scheduler delay: the first 100ms slice only resumes after the full remaining 1s.
                now += 1_000L
            },
        )
        assertEquals(WaitPolicy.Result.BudgetExhausted, result)
        assertEquals(listOf(100L), slices)

        // Already-expired absolute deadline must never schedule another sleep.
        val expiredSlices = mutableListOf<Long>()
        val expired = WaitPolicy.await(
            requestedMs = 1_000,
            remainingBudgetMs = 1_000,
            isCancelled = { false },
            deadlineElapsedMs = 1_999L,
            clock = { 2_000L },
            pause = { expiredSlices += it },
        )
        assertEquals(WaitPolicy.Result.BudgetExhausted, expired)
        assertTrue(expiredSlices.isEmpty())
    }

    @Test
    fun awaitIsTrimmedByRemainingBudgetAndEndsWithBudgetExhausted() = runBlocking {
        val trimmedSlices = mutableListOf<Long>()
        val trimmed = WaitPolicy.await(
            requestedMs = 1_000,
            remainingBudgetMs = 250,
            isCancelled = { false },
            pause = { trimmedSlices += it },
        )
        assertEquals(WaitPolicy.Result.BudgetExhausted, trimmed)
        assertEquals(listOf(100L, 100L, 50L), trimmedSlices)

        val exactSlices = mutableListOf<Long>()
        val exact = WaitPolicy.await(
            requestedMs = 500,
            remainingBudgetMs = 500,
            isCancelled = { false },
            pause = { exactSlices += it },
        )
        assertEquals(WaitPolicy.Result.BudgetExhausted, exact)
        assertEquals(500L, exactSlices.sum())

        val zeroSlices = mutableListOf<Long>()
        val zero = WaitPolicy.await(
            requestedMs = 500,
            remainingBudgetMs = 0,
            isCancelled = { false },
            pause = { zeroSlices += it },
        )
        assertEquals(WaitPolicy.Result.BudgetExhausted, zero)
        assertTrue(zeroSlices.isEmpty())
    }

    @Test
    fun livePolicyDescribesWaitAsReadOnlyWithoutConfirmation() {
        val description = LiveToolPolicy.describe(
            name = "wait",
            args = buildJsonObject { put("ms", 500) },
            element = null,
            snapshot = null,
            targetPackage = "",
        )
        assertTrue(description.readOnly)
        assertFalse(description.forceConfirm)
        assertEquals("等待 500 毫秒", description.actionSummary)
        assertEquals("", description.riskText)
    }

    @Test
    fun waitIsSnapshotIndependentInBatchBindingAndStillConsumesOneAction() {
        val call = ModelToolCall("c1", "wait", buildJsonObject { put("ms", 300); put("snapshotId", "OLD") })
        val binding = BatchSnapshotBindingPolicy.bind(call, decisionSnapshotId = "D1", producedSnapshotIds = emptySet(), currentSnapshotId = "D2")
        assertTrue(binding is BatchCallBinding.Execute)
        assertEquals(call, (binding as BatchCallBinding.Execute).call)

        val state = AgentLoopState()
        state.recordSuccess("已等待 300 毫秒")
        assertEquals(1, state.actionCount)
    }
}
