package dev.droidcue.app

import dev.droidcue.app.provider.AnthropicProvider
import dev.droidcue.app.provider.GeminiProvider
import dev.droidcue.app.provider.ModelException
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.OpenAiCompatibleProvider
import dev.droidcue.app.provider.ToolSpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class ModelCallMetricsTest {
    private lateinit var server: MockWebServer
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private val turn = ModelTurn(
        instruction = "打开设置",
        snapshotPrompt = "界面树",
        lastActionResult = null,
        screenshotBase64 = null,
        screenshotWidth = 0,
        screenshotHeight = 0,
        step = 1,
        maxSteps = 30,
    )

    private val tool = ToolSpec(
        name = "tap",
        description = "点击",
        parameters = Json.parseToJsonElement("""{"type":"object","properties":{}}""").jsonObject,
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun sseResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/event-stream")
            .setBody(body)

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun takeRequestBody(): JsonObject =
        Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject

    private fun newOpenAi(streaming: Boolean): OpenAiCompatibleProvider =
        OpenAiCompatibleProvider(
            client = client,
            baseUrl = server.url("/v1").toString(),
            model = "gpt-4o-mini",
            apiKey = "test-key",
            thinkingMode = "off",
            streaming = streaming,
        )

    @Test
    fun openAiStreamParsesUsageAfterFinishAndReportsTtft() = runBlocking {
        val body = """
            data: {"choices":[{"index":0,"delta":{"content":"准备"}}]}

            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"tap","arguments":"{\"elementId\":"}}]}}]}

            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"3}"}}]}}]}

            data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

            data: {"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":20,"total_tokens":120,"prompt_tokens_details":{"cached_tokens":40},"completion_tokens_details":{"reasoning_tokens":7}}}

            data: [DONE]

        """.trimIndent()
        server.enqueue(sseResponse(body))
        val provider = newOpenAi(streaming = true)
        val decision = provider.decide("系统提示", turn, listOf(tool))

        assertEquals("准备", decision.text)
        assertEquals(1, decision.toolCalls.size)
        assertEquals("tap", decision.toolCalls.single().name)
        assertEquals(3, decision.toolCalls.single().arguments["elementId"]!!.jsonPrimitive.int)

        val metrics = provider.lastCallMetrics()
        assertNotNull(metrics)
        assertTrue(metrics!!.ttftMs != null && metrics.ttftMs!! >= 0L)
        assertEquals(100L, metrics.promptTokens)
        assertEquals(20L, metrics.completionTokens)
        assertEquals(40L, metrics.cachedTokens)
        assertEquals(7L, metrics.reasoningTokens)

        val request = takeRequestBody()
        assertTrue(request["stream"]!!.jsonPrimitive.boolean)
        assertTrue(request["stream_options"]!!.jsonObject["include_usage"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun openAiNonStreamParsesUsageFromJsonWithDeepSeekFallbackFields() = runBlocking {
        server.enqueue(
            jsonResponse(
                """{"choices":[{"message":{"content":"完成"},"finish_reason":"stop"}],"usage":{"prompt_tokens":50,"completion_tokens":8,"prompt_cache_hit_tokens":12,"reasoning_tokens":3}}""",
            ),
        )
        val provider = newOpenAi(streaming = false)
        assertEquals("完成", provider.complete("系统提示", "你好"))

        val metrics = provider.lastCallMetrics()
        assertNotNull(metrics)
        assertNull(metrics!!.ttftMs)
        assertEquals(50L, metrics.promptTokens)
        assertEquals(8L, metrics.completionTokens)
        assertEquals(12L, metrics.cachedTokens)
        assertEquals(3L, metrics.reasoningTokens)

        val request = takeRequestBody()
        assertFalse(request.containsKey("stream"))
        assertFalse(request.containsKey("stream_options"))
    }

    @Test
    fun openAiDirectJsonWhenStreamRequestedHasNoTtftAndParsesUsage() = runBlocking {
        server.enqueue(
            jsonResponse(
                """{"choices":[{"message":{"content":"直返"},"finish_reason":"stop"}],"usage":{"prompt_tokens":9,"completion_tokens":2}}""",
            ),
        )
        val provider = newOpenAi(streaming = true)
        assertEquals("直返", provider.complete("系统提示", "你好"))

        val metrics = provider.lastCallMetrics()
        assertNotNull(metrics)
        assertNull(metrics!!.ttftMs)
        assertEquals(9L, metrics.promptTokens)
        assertEquals(2L, metrics.completionTokens)
        assertNull(metrics.cachedTokens)
        assertNull(metrics.reasoningTokens)

        val request = takeRequestBody()
        assertTrue(request["stream"]!!.jsonPrimitive.boolean)
        assertTrue(request["stream_options"]!!.jsonObject["include_usage"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun openAiStreamSucceedsWithoutUsageAfterFinish() = runBlocking {
        val provider = newOpenAi(streaming = true)
        val withDone = """
            data: {"choices":[{"delta":{"content":"甲"},"finish_reason":"stop"}]}

            data: [DONE]

        """.trimIndent()
        server.enqueue(sseResponse(withDone))
        assertEquals("甲", provider.complete("系统提示", "你好"))
        val doneMetrics = provider.lastCallMetrics()
        assertNotNull(doneMetrics)
        assertTrue(doneMetrics!!.ttftMs != null && doneMetrics.ttftMs!! >= 0L)
        assertNull(doneMetrics.promptTokens)
        assertNull(doneMetrics.completionTokens)
        assertNull(doneMetrics.cachedTokens)
        assertNull(doneMetrics.reasoningTokens)

        server.enqueue(sseResponse("""data: {"choices":[{"delta":{"content":"乙"},"finish_reason":"stop"}]}""" + "\n"))
        assertEquals("乙", provider.complete("系统提示", "你好"))
        val eofMetrics = provider.lastCallMetrics()
        assertNotNull(eofMetrics)
        assertTrue(eofMetrics!!.ttftMs != null && eofMetrics.ttftMs!! >= 0L)
        assertNull(eofMetrics.promptTokens)
        assertNull(eofMetrics.completionTokens)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun anthropicStreamParsesStartAndDeltaUsageAndTtft() = runBlocking {
        val body = """
            event: message_start
            data: {"type":"message_start","message":{"id":"msg_1","usage":{"input_tokens":120,"cache_creation_input_tokens":10,"cache_read_input_tokens":30,"output_tokens":1}}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"你好"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"世界"}}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":25}}

            event: message_stop
            data: {"type":"message_stop"}

        """.trimIndent()
        server.enqueue(sseResponse(body))
        val provider = AnthropicProvider(
            client = client,
            baseUrl = server.url("/").toString(),
            model = "claude-sonnet-4",
            apiKey = "test-key",
            thinkingMode = "off",
            streaming = true,
        )
        assertEquals("你好世界", provider.complete("系统提示", "你好"))

        val metrics = provider.lastCallMetrics()
        assertNotNull(metrics)
        assertTrue(metrics!!.ttftMs != null && metrics.ttftMs!! >= 0L)
        assertEquals(160L, metrics.promptTokens)
        assertEquals(25L, metrics.completionTokens)
        assertEquals(30L, metrics.cachedTokens)
        assertNull(metrics.reasoningTokens)

        server.enqueue(
            jsonResponse(
                """{"content":[{"type":"text","text":"完成"}],"stop_reason":"end_turn","usage":{"input_tokens":11,"cache_creation_input_tokens":2,"cache_read_input_tokens":3,"output_tokens":4}}""",
            ),
        )
        val nonStream = AnthropicProvider(
            client = client,
            baseUrl = server.url("/").toString(),
            model = "claude-sonnet-4",
            apiKey = "test-key",
            thinkingMode = "off",
            streaming = false,
        )
        assertEquals("完成", nonStream.complete("系统提示", "你好"))
        val nonStreamMetrics = nonStream.lastCallMetrics()
        assertNotNull(nonStreamMetrics)
        assertNull(nonStreamMetrics!!.ttftMs)
        assertEquals(16L, nonStreamMetrics.promptTokens)
        assertEquals(4L, nonStreamMetrics.completionTokens)
        assertEquals(3L, nonStreamMetrics.cachedTokens)
    }

    @Test
    fun geminiStreamParsesUsageMetadataAndTtft() = runBlocking {
        val body = """
            data: {"candidates":[{"content":{"parts":[{"text":"你好"}]}}]}

            data: {"candidates":[{"content":{"parts":[{"text":"世界"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":15,"candidatesTokenCount":6,"cachedContentTokenCount":4,"thoughtsTokenCount":2}}

        """.trimIndent()
        server.enqueue(sseResponse(body))
        val provider = GeminiProvider(
            client = client,
            baseUrl = server.url("/").toString(),
            model = "gemini-2.0-flash",
            apiKey = "test-key",
            thinkingMode = "off",
            streaming = true,
        )
        assertEquals("你好世界", provider.complete("系统提示", "你好"))

        val metrics = provider.lastCallMetrics()
        assertNotNull(metrics)
        assertTrue(metrics!!.ttftMs != null && metrics.ttftMs!! >= 0L)
        assertEquals(15L, metrics.promptTokens)
        assertEquals(6L, metrics.completionTokens)
        assertEquals(4L, metrics.cachedTokens)
        assertEquals(2L, metrics.reasoningTokens)

        server.enqueue(
            jsonResponse(
                """{"candidates":[{"content":{"parts":[{"text":"完成"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":9,"candidatesTokenCount":3,"cachedContentTokenCount":1,"thoughtsTokenCount":0}}""",
            ),
        )
        val nonStream = GeminiProvider(
            client = client,
            baseUrl = server.url("/").toString(),
            model = "gemini-2.0-flash",
            apiKey = "test-key",
            thinkingMode = "off",
            streaming = false,
        )
        assertEquals("完成", nonStream.complete("系统提示", "你好"))
        val nonStreamMetrics = nonStream.lastCallMetrics()
        assertNotNull(nonStreamMetrics)
        assertNull(nonStreamMetrics!!.ttftMs)
        assertEquals(9L, nonStreamMetrics.promptTokens)
        assertEquals(3L, nonStreamMetrics.completionTokens)
        assertEquals(1L, nonStreamMetrics.cachedTokens)
        assertEquals(0L, nonStreamMetrics.reasoningTokens)
    }

    @Test
    fun consecutiveCallsDoNotLeakMetrics() = runBlocking {
        val provider = newOpenAi(streaming = true)
        val first = """
            data: {"choices":[{"delta":{"content":"一"},"finish_reason":"stop"}]}

            data: {"choices":[],"usage":{"prompt_tokens":11,"completion_tokens":4}}

            data: [DONE]

        """.trimIndent()
        server.enqueue(sseResponse(first))
        assertEquals("一", provider.complete("系统提示", "你好"))
        val firstMetrics = provider.lastCallMetrics()
        assertNotNull(firstMetrics)
        assertTrue(firstMetrics!!.ttftMs != null && firstMetrics.ttftMs!! >= 0L)
        assertEquals(11L, firstMetrics.promptTokens)
        assertEquals(4L, firstMetrics.completionTokens)

        val second = """
            data: {"choices":[{"delta":{"content":"二"},"finish_reason":"stop"}]}

            data: [DONE]

        """.trimIndent()
        server.enqueue(sseResponse(second))
        assertEquals("二", provider.complete("系统提示", "你好"))
        val secondMetrics = provider.lastCallMetrics()
        assertNotNull(secondMetrics)
        assertTrue(secondMetrics!!.ttftMs != null && secondMetrics.ttftMs!! >= 0L)
        assertNull(secondMetrics.promptTokens)
        assertNull(secondMetrics.completionTokens)
        assertNull(secondMetrics.cachedTokens)
        assertNull(secondMetrics.reasoningTokens)
    }

    @Test
    fun failedCallClearsPreviousMetrics() {
        server.enqueue(
            jsonResponse(
                """{"choices":[{"message":{"content":"完成"},"finish_reason":"stop"}],"usage":{"prompt_tokens":7,"completion_tokens":2}}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"失败"}"""))
        val provider = newOpenAi(streaming = false)
        runBlocking {
            assertEquals("完成", provider.complete("系统提示", "你好"))
            assertNotNull(provider.lastCallMetrics())

            var failed = false
            try {
                provider.complete("系统提示", "你好")
            } catch (e: ModelException) {
                failed = true
            }
            assertTrue(failed)
            assertNull(provider.lastCallMetrics())
        }
    }
}
