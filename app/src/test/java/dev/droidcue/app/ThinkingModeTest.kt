package dev.droidcue.app

import dev.droidcue.app.provider.AnthropicProvider
import dev.droidcue.app.provider.GeminiProvider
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

class ThinkingModeTest {
    private lateinit var server: MockWebServer
    private val client = OkHttpClient()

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
        name = "finish",
        description = "结束任务",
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

    private fun enqueueOpenAi() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"content":"OK"}}]}"""),
        )
    }

    private fun enqueueAnthropic() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"content":[{"type":"text","text":"OK"}]}"""),
        )
    }

    private fun enqueueGemini(parts: String = """[{"text":"OK"}]""") {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"candidates":[{"content":{"parts":$parts}}]}"""),
        )
    }

    private fun takeRequestBody(): JsonObject {
        val body = server.takeRequest().body.readUtf8()
        return Json.parseToJsonElement(body).jsonObject
    }

    private fun geminiRequest(
        model: String,
        thinkingMode: String,
        decide: Boolean = false,
        parts: String = """[{"text":"OK"}]""",
    ): Pair<JsonObject, String?> {
        enqueueGemini(parts)
        val provider = GeminiProvider(client, server.url("/").toString(), model, "test-key", thinkingMode)
        val result = runBlocking {
            if (decide) provider.decide("系统提示", turn, listOf(tool)).text
            else provider.complete("系统提示", "你好")
        }
        return takeRequestBody() to result
    }

    private fun openAiRequest(
        baseUrl: String,
        model: String,
        thinkingMode: String,
        decide: Boolean = false,
    ): JsonObject {
        enqueueOpenAi()
        val provider = OpenAiCompatibleProvider(client, baseUrl, model, "test-key", thinkingMode)
        runBlocking {
            if (decide) provider.decide("系统提示", turn, listOf(tool))
            else provider.complete("系统提示", "你好")
        }
        return takeRequestBody()
    }

    // -----------------------------------------------------------------------
    // Gemini
    // -----------------------------------------------------------------------

    @Test
    fun geminiOffMapsThinkingConfigByModel() {
        val flash = geminiRequest("gemini-2.5-flash", "off").first
            .thinkingConfig()
        assertEquals(0, flash["thinkingBudget"]!!.jsonPrimitive.int)
        assertFalse(flash.containsKey("thinkingLevel"))

        val pro = geminiRequest("gemini-2.5-pro", "off").first
            .thinkingConfig()
        assertEquals(128, pro["thinkingBudget"]!!.jsonPrimitive.int)
        assertFalse(pro.containsKey("thinkingLevel"))

        val g3Flash = geminiRequest("gemini-3-flash", "off").first
            .thinkingConfig()
        assertEquals("minimal", g3Flash["thinkingLevel"]!!.jsonPrimitive.content)
        assertFalse(g3Flash.containsKey("thinkingBudget"))

        val g3Pro = geminiRequest("GEMINI-3-PRO", "off").first
            .thinkingConfig()
        assertEquals("low", g3Pro["thinkingLevel"]!!.jsonPrimitive.content)
    }

    @Test
    fun geminiCompleteUsesSameThinkingConfigAsDecide() {
        val complete = geminiRequest("gemini-2.5-flash", "off", decide = false).first
            .thinkingConfig()
        assertEquals(0, complete["thinkingBudget"]!!.jsonPrimitive.int)

        val decide = geminiRequest("gemini-2.5-flash", "off", decide = true).first
            .thinkingConfig()
        assertEquals(0, decide["thinkingBudget"]!!.jsonPrimitive.int)
    }

    @Test
    fun geminiOffOmitsThinkingConfigForModelsWithoutThinkingControl() {
        val complete = geminiRequest("gemini-2.0-flash", "off", decide = false).first
        assertFalse(complete["generationConfig"]!!.jsonObject.containsKey("thinkingConfig"))
        assertEquals(
            setOf("systemInstruction", "contents", "generationConfig"),
            complete.keys,
        )

        val decide = geminiRequest("gemini-2.0-flash", "off", decide = true).first
        assertFalse(decide["generationConfig"]!!.jsonObject.containsKey("thinkingConfig"))
        assertEquals(
            setOf("systemInstruction", "contents", "tools", "generationConfig"),
            decide.keys,
        )

        for (model in listOf("gemini-1.5-pro", "gemini-pro")) {
            val body = geminiRequest(model, "off").first
            assertFalse(body["generationConfig"]!!.jsonObject.containsKey("thinkingConfig"))
        }
    }

    @Test
    fun geminiAutoOmitsThinkingConfig() {
        val complete = geminiRequest("gemini-2.5-flash", "auto").first
        val generationConfig = complete["generationConfig"]!!.jsonObject
        assertFalse(generationConfig.containsKey("thinkingConfig"))
        assertEquals(0.1, generationConfig["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0)
        assertEquals(
            setOf("systemInstruction", "contents", "generationConfig"),
            complete.keys,
        )

        val decide = geminiRequest("gemini-3-pro", "auto", decide = true).first
        assertFalse(decide["generationConfig"]!!.jsonObject.containsKey("thinkingConfig"))
        assertEquals(
            setOf("systemInstruction", "contents", "tools", "generationConfig"),
            decide.keys,
        )
    }

    @Test
    fun geminiThoughtPartsAreExcludedFromDecisionText() {
        val parts = """[{"text":"内部思考摘要","thought":true},{"text":"最终回答"}]"""
        val (_, decisionText) = geminiRequest("gemini-2.5-flash", "off", decide = true, parts = parts)
        assertEquals("最终回答", decisionText)

        val (_, completeText) = geminiRequest("gemini-2.5-flash", "off", decide = false, parts = parts)
        assertEquals("最终回答", completeText)
    }

    @Test
    fun geminiThoughtOnlyPartProducesNullDecisionText() {
        val parts = """[{"text":"只有思考","thought":true}]"""
        val (_, decisionText) = geminiRequest("gemini-2.5-flash", "off", decide = true, parts = parts)
        assertNull(decisionText)
    }

    // -----------------------------------------------------------------------
    // OpenAI-compatible
    // -----------------------------------------------------------------------

    @Test
    fun openAiOffDisablesQwenThinking() {
        val byModel = openAiRequest(server.url("/v1").toString(), "qwen3-32b", "off")
        assertFalse(byModel["enable_thinking"]!!.jsonPrimitive.boolean)

        val byBaseUrl = openAiRequest(server.url("/dashscope/compatible-mode/v1").toString(), "custom-model", "off")
        assertFalse(byBaseUrl["enable_thinking"]!!.jsonPrimitive.boolean)

        val byAliyuncs = openAiRequest(server.url("/aliyuncs/v1").toString(), "custom-model", "off")
        assertFalse(byAliyuncs["enable_thinking"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun openAiOffDisablesGlmThinking() {
        val byModel = openAiRequest(server.url("/v1").toString(), "GLM-4.5", "off")
        assertEquals("disabled", byModel["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val byBaseUrl = openAiRequest(server.url("/bigmodel/v4").toString(), "custom-model", "off")
        assertEquals("disabled", byBaseUrl["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun openAiOffDisablesDoubaoThinking() {
        val byDoubao = openAiRequest(server.url("/v1").toString(), "doubao-1.6-pro", "off")
        assertEquals("disabled", byDoubao["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val bySeed = openAiRequest(server.url("/v1").toString(), "Seed-1.6", "off")
        assertEquals("disabled", bySeed["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val byVolces = openAiRequest(server.url("/volces/api/v3").toString(), "custom-model", "off")
        assertEquals("disabled", byVolces["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun openAiOffDisablesOpenRouterReasoning() {
        val body = openAiRequest(
            server.url("/openrouter.ai/api/v1").toString(),
            "deepseek/deepseek-r1",
            "off",
        )
        assertFalse(body["reasoning"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(0.1, body["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0)
    }

    @Test
    fun openAiOffDisablesDeepSeekReasoningOnCompatibleGateways() {
        val body = openAiRequest(server.url("/v1").toString(), "deepseek-v4.1-flash-1214", "off")
        assertEquals("none", body["reasoning_effort"]!!.jsonPrimitive.content)
        assertEquals(0.1, body["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0)

        val auto = openAiRequest(server.url("/v1").toString(), "deepseek-v4.1-flash-1214", "auto")
        assertFalse(auto.containsKey("reasoning_effort"))
    }

    @Test
    fun openAiOffReasoningModelsOmitTemperature() {
        val o3 = openAiRequest(server.url("/v1").toString(), "o3-mini", "off")
        assertFalse(o3.containsKey("temperature"))
        assertEquals("low", o3["reasoning_effort"]!!.jsonPrimitive.content)

        val o1 = openAiRequest(server.url("/v1").toString(), "o1-preview", "off")
        assertFalse(o1.containsKey("temperature"))
        assertEquals("low", o1["reasoning_effort"]!!.jsonPrimitive.content)

        val o4 = openAiRequest(server.url("/v1").toString(), "o4-mini", "off")
        assertFalse(o4.containsKey("temperature"))
        assertEquals("low", o4["reasoning_effort"]!!.jsonPrimitive.content)

        val gpt5 = openAiRequest(server.url("/v1").toString(), "gpt-5", "off")
        assertFalse(gpt5.containsKey("temperature"))
        assertEquals("minimal", gpt5["reasoning_effort"]!!.jsonPrimitive.content)

        val gpt51 = openAiRequest(server.url("/v1").toString(), "gpt-5.1", "off")
        assertFalse(gpt51.containsKey("temperature"))
        assertEquals("none", gpt51["reasoning_effort"]!!.jsonPrimitive.content)

        val gpt52 = openAiRequest(server.url("/v1").toString(), "gpt-5.2-mini", "off")
        assertFalse(gpt52.containsKey("temperature"))
        assertEquals("none", gpt52["reasoning_effort"]!!.jsonPrimitive.content)

        val codex = openAiRequest(server.url("/v1").toString(), "gpt-5-codex", "off")
        assertFalse(codex.containsKey("temperature"))
        assertEquals("none", codex["reasoning_effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun openAiOffKeepsPlainModelsUnchanged() {
        val body = openAiRequest(server.url("/v1").toString(), "gpt-4o", "off")
        assertEquals(0.1, body["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0)
        assertEquals(
            setOf("model", "temperature", "messages"),
            body.keys,
        )
    }

    @Test
    fun openAiDecideAndCompleteShareThinkingFields() {
        val complete = openAiRequest(server.url("/v1").toString(), "qwen3-32b", "off", decide = false)
        val decide = openAiRequest(server.url("/v1").toString(), "qwen3-32b", "off", decide = true)
        assertFalse(complete["enable_thinking"]!!.jsonPrimitive.boolean)
        assertFalse(decide["enable_thinking"]!!.jsonPrimitive.boolean)
        assertNotNull(decide["tools"])
    }

    @Test
    fun openAiAutoKeepsLegacyPayload() {
        val complete = openAiRequest(
            server.url("/openrouter.ai/api/v1").toString(),
            "gpt-5.1",
            "auto",
        )
        assertEquals(
            setOf("model", "temperature", "messages"),
            complete.keys,
        )
        assertEquals(0.1, complete["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0)

        val decide = openAiRequest(
            server.url("/v1").toString(),
            "qwen3-32b",
            "auto",
            decide = true,
        )
        assertEquals(
            setOf("model", "temperature", "messages", "tools", "tool_choice"),
            decide.keys,
        )
        assertEquals(0.1, decide["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0)
    }

    // -----------------------------------------------------------------------
    // Anthropic
    // -----------------------------------------------------------------------

    @Test
    fun providerOutputTokenCapsAreSentWhenSpecified() {
        enqueueOpenAi()
        val openAi = OpenAiCompatibleProvider(client, server.url("/v1").toString(), "qwen3-32b", "test-key", "off")
        runBlocking { openAi.complete("系统提示", "你好", maxOutputTokens = 512) }
        assertEquals(512, takeRequestBody()["max_tokens"]!!.jsonPrimitive.int)

        enqueueOpenAi()
        val reasoning = OpenAiCompatibleProvider(client, server.url("/v1").toString(), "o3-mini", "test-key", "off")
        runBlocking { reasoning.decide("系统提示", turn, listOf(tool), maxOutputTokens = 256) }
        val reasoningBody = takeRequestBody()
        assertEquals(256, reasoningBody["max_completion_tokens"]!!.jsonPrimitive.int)
        assertFalse(reasoningBody.containsKey("max_tokens"))

        enqueueGemini()
        val gemini = GeminiProvider(client, server.url("/").toString(), "gemini-2.5-flash", "test-key", "off")
        runBlocking { gemini.decide("系统提示", turn, listOf(tool), maxOutputTokens = 256) }
        assertEquals(
            256,
            takeRequestBody()["generationConfig"]!!.jsonObject["maxOutputTokens"]!!.jsonPrimitive.int,
        )

        enqueueAnthropic()
        val anthropic = AnthropicProvider(client, server.url("/").toString(), "claude-sonnet-4", "test-key", "off")
        runBlocking { anthropic.complete("系统提示", "你好", maxOutputTokens = 64) }
        assertEquals(64, takeRequestBody()["max_tokens"]!!.jsonPrimitive.int)
    }

    @Test
    fun anthropicOffSendsNoThinkingField() {
        enqueueAnthropic()
        val provider = AnthropicProvider(client, server.url("/").toString(), "claude-sonnet-4", "test-key", "off")
        runBlocking { provider.decide("系统提示", turn, listOf(tool)) }
        val decide = takeRequestBody()
        assertFalse(decide.containsKey("thinking"))
        assertEquals(
            setOf("model", "max_tokens", "temperature", "system", "messages", "tools"),
            decide.keys,
        )

        enqueueAnthropic()
        runBlocking { provider.complete("系统提示", "你好") }
        val complete = takeRequestBody()
        assertFalse(complete.containsKey("thinking"))
        assertEquals(
            setOf("model", "max_tokens", "temperature", "system", "messages"),
            complete.keys,
        )
    }

    private fun JsonObject.thinkingConfig(): JsonObject =
        this["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
}
