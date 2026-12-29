package dev.droidcue.app

import dev.droidcue.app.realtime.GeminiLiveProtocol
import dev.droidcue.app.realtime.GeminiLiveServerEvent
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.RealtimeSessionConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class GeminiLiveProtocolTest {
    private fun config(
        modality: String = "AUDIO",
        model: String = "gemini-live-1",
        systemInstruction: String = "你是测试助手",
    ) = RealtimeSessionConfig(
        apiKey = "key",
        model = model,
        systemInstruction = systemInstruction,
        responseModality = modality,
    )

    @Test
    fun websocketUrlEncodesKeyAndKeepsExistingQuery() {
        assertEquals(
            "wss://example.test/ws?key=abc%2B123%2F%3D",
            GeminiLiveProtocol.websocketUrl("wss://example.test/ws", "abc+123/="),
        )
        assertEquals(
            "wss://example.test/ws?foo=1&key=k",
            GeminiLiveProtocol.websocketUrl("wss://example.test/ws?foo=1", "k"),
        )
        assertEquals(
            "wss://example.test/ws?key=existing",
            GeminiLiveProtocol.websocketUrl("wss://example.test/ws?key=existing", "ignored"),
        )
        assertEquals(
            "${GeminiLiveProtocol.DEFAULT_ENDPOINT}?key=k",
            GeminiLiveProtocol.websocketUrl("", "k"),
        )
    }

    @Test
    fun setupMessageCarriesModelModalityVoiceInstructionAndTools() {
        val setup = GeminiLiveProtocol.setupMessage(config()).jsonObject["setup"]!!.jsonObject
        assertEquals("models/gemini-live-1", setup["model"]!!.jsonPrimitive.content)
        val generation = setup["generationConfig"]!!.jsonObject
        assertEquals("AUDIO", generation["responseModalities"]!!.jsonArray.single().jsonPrimitive.content)
        val voice = generation["speechConfig"]!!.jsonObject["voiceConfig"]!!.jsonObject["prebuiltVoiceConfig"]!!.jsonObject["voiceName"]!!
        assertEquals("Zephyr", voice.jsonPrimitive.content)
        val systemText = setup["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray.single().jsonObject["text"]!!
        assertEquals("你是测试助手", systemText.jsonPrimitive.content)
        assertTrue(setup.containsKey("inputAudioTranscription"))
        assertTrue(setup.containsKey("outputAudioTranscription"))
        val declarations = setup["tools"]!!.jsonArray.single().jsonObject["functionDeclarations"]!!.jsonArray
        assertTrue(declarations.size >= 12)
        val names = declarations.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue(names.containsAll(listOf("tap", "set_toggle", "type", "scroll", "launch_app", "finish")))
        val tapParams = declarations.first { it.jsonObject["name"]!!.jsonPrimitive.content == "tap" }
            .jsonObject["parameters"]!!.jsonObject
        // H3: Live declarations keep snapshotId and require the model to echo the observed version.
        assertTrue(tapParams["properties"]!!.jsonObject.containsKey("snapshotId"))
        assertTrue(tapParams["properties"]!!.jsonObject.containsKey("elementId"))
        val required = tapParams["required"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        assertTrue(required.contains("snapshotId"))
        val setToggleParams = declarations.first { it.jsonObject["name"]!!.jsonPrimitive.content == "set_toggle" }
            .jsonObject["parameters"]!!.jsonObject
        assertEquals(
            listOf("snapshotId", "elementId"),
            setToggleParams["required"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun setupMessageTextModalityOmitsSpeechConfigAndPrefixedModelIsKept() {
        val setup = GeminiLiveProtocol.setupMessage(
            config(modality = "TEXT", model = "models/gemini-3.8-live"),
        ).jsonObject["setup"]!!.jsonObject
        assertEquals("models/gemini-3.8-live", setup["model"]!!.jsonPrimitive.content)
        val generation = setup["generationConfig"]!!.jsonObject
        assertEquals("TEXT", generation["responseModalities"]!!.jsonArray.single().jsonPrimitive.content)
        assertFalse(generation.containsKey("speechConfig"))
    }

    @Test
    fun realtimeInputSerializesAudioVideoAndText() {
        val pcm = byteArrayOf(1, 0, -1, 42)
        val audio = GeminiLiveProtocol.audioInputMessage(pcm).jsonObject["realtimeInput"]!!.jsonObject["audio"]!!.jsonObject
        assertEquals("audio/pcm;rate=16000", audio["mimeType"]!!.jsonPrimitive.content)
        assertArrayEquals(pcm, Base64.getDecoder().decode(audio["data"]!!.jsonPrimitive.content))

        val video = GeminiLiveProtocol.videoFrameMessage("ZmFrZS1qcGVn")
            .jsonObject["realtimeInput"]!!.jsonObject["video"]!!.jsonObject
        assertEquals("image/jpeg", video["mimeType"]!!.jsonPrimitive.content)
        assertEquals("ZmFrZS1qcGVn", video["data"]!!.jsonPrimitive.content)

        val text = GeminiLiveProtocol.textInputMessage("看看当前屏幕").jsonObject["realtimeInput"]!!.jsonObject
        assertEquals("看看当前屏幕", text["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun toolResponseSerializesStructuredFunctionResponses() {
        val ok = LiveToolOutcome(
            callId = "call_1",
            name = "tap",
            ok = true,
            status = LiveToolOutcome.STATUS_OK,
            message = "点击「WLAN」 · 已执行",
            screenSummary = "[界面快照] snapshot_id=A1",
        )
        val stale = LiveToolOutcome(
            callId = "call_2",
            name = "tap",
            ok = false,
            status = LiveToolOutcome.STATUS_SNAPSHOT_STALE,
            message = "界面已变化",
        )
        val message = GeminiLiveProtocol.toolResponseMessage(
            listOf(ok.toFunctionResponse(), stale.toFunctionResponse()),
        )
        val responses = message.jsonObject["toolResponse"]!!.jsonObject["functionResponses"]!!.jsonArray
        assertEquals(2, responses.size)
        val first = responses[0].jsonObject
        assertEquals("call_1", first["id"]!!.jsonPrimitive.content)
        assertEquals("tap", first["name"]!!.jsonPrimitive.content)
        val firstPayload = first["response"]!!.jsonObject
        assertEquals("ok", firstPayload["status"]!!.jsonPrimitive.content)
        assertEquals(false, firstPayload["retryable"]!!.jsonPrimitive.booleanOrNull)
        assertEquals("点击「WLAN」 · 已执行", firstPayload["message"]!!.jsonPrimitive.content)
        assertEquals("[界面快照] snapshot_id=A1", firstPayload["screen_summary"]!!.jsonPrimitive.content)
        val secondPayload = responses[1].jsonObject["response"]!!.jsonObject
        assertEquals("snapshot_stale", secondPayload["status"]!!.jsonPrimitive.content)
        assertEquals(true, secondPayload["retryable"]!!.jsonPrimitive.booleanOrNull)
        assertFalse(secondPayload.containsKey("screen_summary"))
    }

    @Test
    fun parsesSetupCompleteAndServerContent() {
        assertEquals(GeminiLiveServerEvent.SetupComplete, GeminiLiveProtocol.parseServerMessage("""{"setupComplete":{"sessionId":"s1"}}"""))

        val audio = byteArrayOf(9, 8, 7)
        val b64 = Base64.getEncoder().encodeToString(audio)
        val raw = """
            {"serverContent":{
              "modelTurn":{"parts":[
                {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$b64"}},
                {"text":"你好"},
                {"text":"内部思考","thought":true}
              ]},
              "inputTranscription":{"text":"打开设置","finished":true},
              "outputTranscription":{"text":"好的","finished":false},
              "interrupted":true,
              "turnComplete":true,
              "generationComplete":true
            }}
        """.trimIndent()
        val event = GeminiLiveProtocol.parseServerMessage(raw) as GeminiLiveServerEvent.ServerContent
        assertEquals(1, event.audioPcm.size)
        assertArrayEquals(audio, event.audioPcm.single())
        assertEquals("你好", event.text)
        assertEquals("打开设置", event.inputTranscription)
        assertTrue(event.inputTranscriptionFinished)
        assertEquals("好的", event.outputTranscription)
        assertFalse(event.outputTranscriptionFinished)
        assertTrue(event.interrupted)
        assertTrue(event.turnComplete)
        assertTrue(event.generationComplete)
    }

    @Test
    fun parsesToolCallCancellationGoAwayErrorAndMalformed() {
        val toolCall = GeminiLiveProtocol.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"c1","name":"tap","args":{"elementId":3}},{"id":"c2","name":"finish","args":{"summary":"完成"}}]}}""",
        ) as GeminiLiveServerEvent.ToolCall
        assertEquals(2, toolCall.calls.size)
        assertEquals("c1", toolCall.calls[0].id)
        assertEquals("tap", toolCall.calls[0].name)
        assertEquals(3, toolCall.calls[0].arguments["elementId"]!!.jsonPrimitive.intOrNull)
        assertEquals("c2", toolCall.calls[1].id)
        assertEquals("完成", toolCall.calls[1].arguments["summary"]!!.jsonPrimitive.contentOrNull)
        // Missing tool ids/names and duplicate ids are rejected (L4).
        val missingId = GeminiLiveProtocol.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"name":"tap","args":{"elementId":3}}]}}""",
        )
        assertTrue(missingId is GeminiLiveServerEvent.Malformed)
        // M6: duplicate ids reject the whole batch instead of being silently skipped.
        val duplicateBatch = GeminiLiveProtocol.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"c1","name":"tap","args":{}},{"id":"c1","name":"tap","args":{}}]}}""",
        )
        assertTrue(duplicateBatch is GeminiLiveServerEvent.Malformed)

        val cancellation = GeminiLiveProtocol.parseServerMessage(
            """{"toolCallCancellation":{"ids":["c1","c2"]}}""",
        ) as GeminiLiveServerEvent.ToolCallCancellation
        assertEquals(listOf("c1", "c2"), cancellation.ids)

        val goAway = GeminiLiveProtocol.parseServerMessage("""{"goAway":{"timeLeft":"60s"}}""") as GeminiLiveServerEvent.GoAway
        assertEquals("60s", goAway.timeLeft)

        val error = GeminiLiveProtocol.parseServerMessage("""{"error":{"code":400,"message":"API key invalid"}}""") as GeminiLiveServerEvent.ServerError
        assertEquals("API key invalid", error.message)

        assertTrue(GeminiLiveProtocol.parseServerMessage("""{"usageMetadata":{"totalTokenCount":12}}""") is GeminiLiveServerEvent.Other)
        assertNotNull(GeminiLiveProtocol.parseServerMessage("not-json") as? GeminiLiveServerEvent.Malformed)
        assertNull((GeminiLiveProtocol.parseServerMessage("""{"toolCall":{"functionCalls":[]}}""") as? GeminiLiveServerEvent.ToolCall))
    }
}
