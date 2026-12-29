package dev.droidcue.app

import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.mcp.McpArgResult
import dev.droidcue.app.mcp.McpArguments
import dev.droidcue.app.mcp.McpIdempotencyStore
import dev.droidcue.app.task.McpAutoDrainPolicy
import dev.droidcue.app.task.McpTaskStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class McpSafetyTest {
    private fun status(
        taskId: String,
        status: String,
        terminal: Boolean,
    ): McpTaskStatus = McpTaskStatus(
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
    fun concurrentSameIdempotencyKeySubmitsAndExecutesOnlyOnce() {
        val store = McpIdempotencyStore(clock = { 1_000L })
        val submitCount = AtomicInteger(0)
        val gate = CountDownLatch(1)
        val done = CountDownLatch(2)
        val results = Collections.synchronizedList(mutableListOf<String>())
        val pool = Executors.newFixedThreadPool(2)
        val liveStatus = status("t_1", "running", terminal = false)
        repeat(2) {
            pool.execute {
                runCatching {
                    gate.await(5, TimeUnit.SECONDS)
                    val outcome = store.run(
                        key = "idem-key",
                        submit = {
                            Thread.sleep(30) // widen the race window between lookup and register
                            val n = submitCount.incrementAndGet()
                            "t_$n"
                        },
                        taskIdOf = { it },
                        findStatus = { taskId -> if (taskId == "t_1") liveStatus else null },
                        onReuse = { taskId, _ -> "reuse:$taskId" },
                        onUnavailable = { taskId -> "unavailable:$taskId" },
                    )
                    results += outcome
                }
                done.countDown()
            }
        }
        gate.countDown()
        assertTrue("worker threads did not finish", done.await(8, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals("same idempotency_key must submit only once", 1, submitCount.get())
        assertEquals(2, results.size)
        assertTrue(results.any { it == "t_1" })
        assertTrue(results.any { it == "reuse:t_1" })
    }

    @Test
    fun idempotencyUnavailableStatusNeverResubmitsAndCachesTerminalStatus() {
        var now = 1_000L
        val ttlStore = McpIdempotencyStore(ttlMs = 24 * 3600_000L, clock = { now })
        val submits = AtomicInteger(0)
        var liveStatus: McpTaskStatus? = null
        var reusedStatus: McpTaskStatus? = null
        var unavailableTaskId: String? = null

        // First request submits and records task id.
        val first = ttlStore.run(
            key = "key-a",
            submit = { submits.incrementAndGet(); "t_a" },
            taskIdOf = { it },
            findStatus = { liveStatus },
            onReuse = { taskId, status -> reusedStatus = status; "reuse:$taskId" },
            onUnavailable = { taskId -> unavailableTaskId = taskId; "unavailable:$taskId" },
        )
        assertEquals("t_a", first)
        assertEquals(1, submits.get())

        // Status temporarily unavailable -> explicit unavailable response, NEVER resubmit.
        val unavailable = ttlStore.run(
            key = "key-a",
            submit = { submits.incrementAndGet(); "t_should_not_happen" },
            taskIdOf = { it },
            findStatus = { liveStatus },
            onReuse = { taskId, status -> reusedStatus = status; "reuse:$taskId" },
            onUnavailable = { taskId -> unavailableTaskId = taskId; "unavailable:$taskId" },
        )
        assertEquals("unavailable:t_a", unavailable)
        assertEquals(1, submits.get())
        assertEquals("t_a", unavailableTaskId)

        // Once a terminal status was observed it is cached for the rest of the 24h window even if
        // the short-lived queue/DB history is evicted.
        liveStatus = status("t_a", "succeeded", terminal = true)
        val reusedTerminal = ttlStore.run(
            key = "key-a",
            submit = { submits.incrementAndGet(); "t_should_not_happen" },
            taskIdOf = { it },
            findStatus = { liveStatus },
            onReuse = { taskId, status -> reusedStatus = status; "reuse:$taskId:${status.status}" },
            onUnavailable = { taskId -> "unavailable:$taskId" },
        )
        assertEquals("reuse:t_a:succeeded", reusedTerminal)
        liveStatus = null
        reusedStatus = null
        val cachedAfterEviction = ttlStore.run(
            key = "key-a",
            submit = { submits.incrementAndGet(); "t_should_not_happen" },
            taskIdOf = { it },
            findStatus = { null },
            onReuse = { taskId, status -> reusedStatus = status; "reuse:$taskId:${status.status}" },
            onUnavailable = { taskId -> "unavailable:$taskId" },
        )
        assertEquals("reuse:t_a:succeeded", cachedAfterEviction)
        assertEquals("succeeded", reusedStatus?.status)
        assertEquals(1, submits.get())

        // After the 24h TTL the key may be submitted again.
        now += 24 * 3600_000L + 1
        val afterTtl = ttlStore.run(
            key = "key-a",
            submit = { submits.incrementAndGet(); "t_new" },
            taskIdOf = { it },
            findStatus = { null },
            onReuse = { taskId, _ -> "reuse:$taskId" },
            onUnavailable = { taskId -> "unavailable:$taskId" },
        )
        assertEquals("t_new", afterTtl)
        assertEquals(2, submits.get())
    }

    @Test
    fun mcpArgumentParserDistinguishesMissingFromInvalidJsonTypes() {
        // Missing optional defaults are valid.
        val missing = buildJsonObject { }
        assertEquals("queue", (McpArguments.optionalEnum(missing, "on_busy", "queue", setOf("queue", "reject")) as McpArgResult.Ok).value)
        assertEquals(0, (McpArguments.optionalInt(missing, "wait_seconds", 0, 0..30) as McpArgResult.Ok).value)

        // Explicit null / object / array are illegal types (-32602), never silently defaulted.
        val nullBusy = buildJsonObject { put("on_busy", JsonNull) }
        assertTrue(McpArguments.optionalEnum(nullBusy, "on_busy", "queue", setOf("queue", "reject")) is McpArgResult.Error)
        val objectBusy = buildJsonObject { put("on_busy", JsonPrimitive("queue")); }
        assertEquals("queue", (McpArguments.optionalEnum(objectBusy, "on_busy", "queue", setOf("queue", "reject")) as McpArgResult.Ok).value)
        val badInstruction = buildJsonObject {
            put("instruction", kotlinx.serialization.json.JsonObject(emptyMap()))
        }
        assertTrue(McpArguments.requiredString(badInstruction, "instruction") is McpArgResult.Error)
        val arrayWait = buildJsonObject { put("wait_seconds", JsonArray(emptyList())) }
        assertTrue(McpArguments.optionalInt(arrayWait, "wait_seconds", 0, 0..30) is McpArgResult.Error)
        val nullWait = buildJsonObject { put("wait_seconds", JsonNull) }
        assertTrue(McpArguments.optionalInt(nullWait, "wait_seconds", 0, 0..30) is McpArgResult.Error)
        val validWait = buildJsonObject { put("wait_seconds", 99) }
        assertEquals(30, (McpArguments.optionalInt(validWait, "wait_seconds", 0, 0..30) as McpArgResult.Ok).value)

        // H2: MCP max_duration_ms defaults to 300000, accepts explicit/boundary values and rejects
        // out-of-range or wrong-typed values with the same -32602 parameter error path.
        val durationRange = 5_000..1_800_000
        assertEquals(
            300_000,
            (McpArguments.optionalInt(missing, "max_duration_ms", 300_000, durationRange, strictRange = false) as McpArgResult.Ok).value,
        )
        assertEquals(
            300_000,
            (McpArguments.optionalInt(missing, "max_duration_ms", 300_000, durationRange, strictRange = true) as McpArgResult.Ok).value,
        )
        assertEquals(
            300_000,
            (McpArguments.optionalInt(missing, "max_duration_ms", 300_000, durationRange) as McpArgResult.Ok).value,
        )
        assertEquals(
            120_000,
            (McpArguments.optionalInt(buildJsonObject { put("max_duration_ms", 120_000) }, "max_duration_ms", 300_000, durationRange, strictRange = true) as McpArgResult.Ok).value,
        )
        listOf(5_000, 1_800_000).forEach { boundary ->
            assertEquals(
                boundary,
                (McpArguments.optionalInt(buildJsonObject { put("max_duration_ms", boundary) }, "max_duration_ms", 300_000, durationRange, strictRange = true) as McpArgResult.Ok).value,
            )
        }
        listOf(4_999, 1_800_001).forEach { outOfRange ->
            assertTrue(
                McpArguments.optionalInt(
                    buildJsonObject { put("max_duration_ms", outOfRange) },
                    "max_duration_ms",
                    300_000,
                    durationRange,
                ) is McpArgResult.Error,
            )
        }
        listOf(
            buildJsonObject { put("max_duration_ms", "300000") },
            buildJsonObject { put("max_duration_ms", JsonNull) },
            buildJsonObject { put("max_duration_ms", JsonArray(emptyList())) },
            buildJsonObject { put("max_duration_ms", 12.5) },
        ).forEach { invalid ->
            assertTrue(
                McpArguments.optionalInt(invalid, "max_duration_ms", 300_000, durationRange, strictRange = true) is McpArgResult.Error,
            )
        }

        val argsAsArray = kotlinx.serialization.json.JsonObject(
            mapOf("arguments" to JsonArray(emptyList()))
        )
        assertTrue(McpArguments.argumentsObject(argsAsArray) is McpArgResult.Error)
        val argsNull = kotlinx.serialization.json.JsonObject(mapOf("arguments" to JsonNull))
        assertTrue(McpArguments.argumentsObject(argsNull) is McpArgResult.Error)
        assertEquals(
            emptyMap<String, kotlinx.serialization.json.JsonElement>(),
            (McpArguments.argumentsObject(missing) as McpArgResult.Ok).value.toMap(),
        )
    }

    @Test
    fun needsUserAndTakeOverPauseMcpAutoDrain() {
        assertTrue(McpAutoDrainPolicy.requiresUserHold(TaskStatus.NEEDS_USER))
        assertTrue(McpAutoDrainPolicy.requiresUserHold(TaskStatus.CANCELLED, cancelReason = "take_over"))
        assertTrue(McpAutoDrainPolicy.requiresUserHold(TaskStatus.FAILED, errorCode = "take_over"))
        assertTrue(McpAutoDrainPolicy.requiresUserHold(TaskStatus.FAILED, errorCode = "needs_user"))
        assertTrue(McpAutoDrainPolicy.requiresUserHold(TaskStatus.RUNNING, pendingUserType = "take_over"))
        assertTrue(McpAutoDrainPolicy.requiresUserHold(TaskStatus.RUNNING, pendingUserType = "needs_user"))
        assertFalse(McpAutoDrainPolicy.requiresUserHold(TaskStatus.SUCCEEDED))
        assertFalse(McpAutoDrainPolicy.requiresUserHold(TaskStatus.DONE_UNVERIFIED))
        assertFalse(McpAutoDrainPolicy.requiresUserHold(TaskStatus.FAILED, errorCode = "internal_error"))
        assertFalse(McpAutoDrainPolicy.requiresUserHold(TaskStatus.CANCELLED, cancelReason = "cancelled_by_user"))
    }
}
