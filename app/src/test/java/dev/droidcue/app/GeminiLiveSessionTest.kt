package dev.droidcue.app

import dev.droidcue.app.realtime.GeminiLiveProtocol
import dev.droidcue.app.realtime.GeminiLiveSession
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.RealtimeConnectionState
import dev.droidcue.app.realtime.RealtimeSessionConfig
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.realtime.RealtimeTranscriptRole
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class GeminiLiveSessionTest {
    private fun wsEndpoint(server: MockWebServer): String =
        server.url("/ws/test").toString().replaceFirst("http://", "ws://")

    private fun config(server: MockWebServer) = RealtimeSessionConfig(
        apiKey = "test-key",
        model = "gemini-live-1",
        systemInstruction = "sys",
        endpoint = wsEndpoint(server),
    )

    private fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private fun parse(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun connectsStreamsInputsHandlesServerEventsAndCloses() {
        val server = MockWebServer()
        val received = LinkedBlockingQueue<String>()
        val serverSocket = AtomicReference<WebSocket?>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSocket.set(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    received.offer(text)
                    val obj = parse(text)
                    if (obj.containsKey("setup")) {
                        webSocket.send("""{"setupComplete":{"sessionId":"s1"}}""")
                    }
                }
            }),
        )
        server.start()
        val connected = CountDownLatch(1)
        val audioLatch = CountDownLatch(1)
        val transcripts = CountDownLatch(2)
        val textLatch = CountDownLatch(1)
        val toolLatch = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val turnComplete = CountDownLatch(1)
        val states = CopyOnWriteArrayList<RealtimeConnectionState>()
        val audioOut = CopyOnWriteArrayList<ByteArray>()
        val transcriptOut = CopyOnWriteArrayList<Triple<RealtimeTranscriptRole, String, Boolean>>()
        val textOut = CopyOnWriteArrayList<String>()
        val toolCalls = CopyOnWriteArrayList<RealtimeToolCall>()
        val errors = CopyOnWriteArrayList<Pair<String, Boolean>>()

        val listener = object : dev.droidcue.app.realtime.RealtimeSession.Listener {
            override fun onStateChanged(state: RealtimeConnectionState) {
                states += state
                if (state == RealtimeConnectionState.CONNECTED) connected.countDown()
            }

            override fun onAudio(pcm16: ByteArray) {
                audioOut += pcm16
                audioLatch.countDown()
            }

            override fun onTranscript(role: RealtimeTranscriptRole, text: String, finished: Boolean) {
                transcriptOut += Triple(role, text, finished)
                transcripts.countDown()
            }

            override fun onText(text: String) {
                textOut += text
                textLatch.countDown()
            }

            override fun onToolCall(calls: List<RealtimeToolCall>) {
                toolCalls += calls
                toolLatch.countDown()
            }

            override fun onInterrupted() {
                interrupted.countDown()
            }

            override fun onTurnComplete() {
                turnComplete.countDown()
            }

            override fun onError(message: String, fatal: Boolean) {
                errors += message to fatal
            }
        }

        val session = GeminiLiveSession(client(), config(server), listener)
        try {
            session.connect()
            assertTrue("session should connect", connected.await(5, TimeUnit.SECONDS))
            assertEquals(RealtimeConnectionState.CONNECTED, session.state.value)
            assertTrue(states.contains(RealtimeConnectionState.CONNECTING))

            val setupRaw = received.poll(2, TimeUnit.SECONDS)
            assertNotNull(setupRaw)
            val setup = parse(setupRaw!!)["setup"]!!.jsonObject
            assertEquals("models/gemini-live-1", setup["model"]!!.jsonPrimitive.content)
            val declarations = setup["tools"]!!.jsonArray.single().jsonObject["functionDeclarations"]!!.jsonArray
            assertTrue(declarations.isNotEmpty())

            val pcm = byteArrayOf(1, 2, 3, 4)
            assertTrue(session.sendAudio(pcm))
            val audioMsg = parse(received.poll(2, TimeUnit.SECONDS)!!)
            val audioBlob = audioMsg["realtimeInput"]!!.jsonObject["audio"]!!.jsonObject
            assertEquals(GeminiLiveProtocol.INPUT_AUDIO_MIME, audioBlob["mimeType"]!!.jsonPrimitive.content)
            assertArrayEquals(pcm, Base64.getDecoder().decode(audioBlob["data"]!!.jsonPrimitive.content))

            assertTrue(session.sendFrame("JPEGDATA"))
            val frameMsg = parse(received.poll(2, TimeUnit.SECONDS)!!)
            val videoBlob = frameMsg["realtimeInput"]!!.jsonObject["video"]!!.jsonObject
            assertEquals("image/jpeg", videoBlob["mimeType"]!!.jsonPrimitive.content)
            assertEquals("JPEGDATA", videoBlob["data"]!!.jsonPrimitive.content)

            val outcome = LiveToolOutcome("c1", "tap", true, "ok", "已执行", "[界面快照] A2")
            assertTrue(session.sendToolResponse(listOf(outcome.toFunctionResponse())))
            val toolMsg = parse(received.poll(2, TimeUnit.SECONDS)!!)
            val functionResponse = toolMsg["toolResponse"]!!.jsonObject["functionResponses"]!!.jsonArray.single().jsonObject
            assertEquals("c1", functionResponse["id"]!!.jsonPrimitive.content)
            assertEquals("ok", functionResponse["response"]!!.jsonObject["status"]!!.jsonPrimitive.content)
            assertEquals(false, functionResponse["response"]!!.jsonObject["retryable"]!!.jsonPrimitive.booleanOrNull)

            assertTrue(session.sendText("[界面快照] A1"))
            val textMsg = parse(received.poll(2, TimeUnit.SECONDS)!!)
            assertEquals("[界面快照] A1", textMsg["realtimeInput"]!!.jsonObject["text"]!!.jsonPrimitive.content)

            val audioBytes = byteArrayOf(7, 8, 9)
            val b64 = Base64.getEncoder().encodeToString(audioBytes)
            val socket = serverSocket.get()!!
            socket.send(
                """
                {"serverContent":{
                  "modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$b64"}},{"text":"你好"}]},
                  "inputTranscription":{"text":"打开设置","finished":true},
                  "outputTranscription":{"text":"好的","finished":true},
                  "interrupted":true,
                  "turnComplete":true
                }}
                """.trimIndent(),
            )
            assertTrue(audioLatch.await(2, TimeUnit.SECONDS))
            assertArrayEquals(audioBytes, audioOut.single())
            assertTrue(transcripts.await(2, TimeUnit.SECONDS))
            assertEquals(RealtimeTranscriptRole.USER, transcriptOut[0].first)
            assertEquals("打开设置", transcriptOut[0].second)
            assertTrue(transcriptOut[0].third)
            assertEquals(RealtimeTranscriptRole.MODEL, transcriptOut[1].first)
            assertEquals("好的", transcriptOut[1].second)
            assertTrue(textLatch.await(2, TimeUnit.SECONDS))
            assertEquals("你好", textOut.single())
            assertTrue(interrupted.await(2, TimeUnit.SECONDS))
            assertTrue(turnComplete.await(2, TimeUnit.SECONDS))

            socket.send("""{"toolCall":{"functionCalls":[{"id":"call_9","name":"tap","args":{"elementId":2}}]}}""")
            assertTrue(toolLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, toolCalls.size)
            assertEquals("call_9", toolCalls.single().id)
            assertEquals("tap", toolCalls.single().name)
            assertEquals("2", toolCalls.single().arguments["elementId"]!!.jsonPrimitive.content)
            assertTrue(errors.isEmpty())

            session.close()
            assertEquals(RealtimeConnectionState.CLOSED, session.state.value)
            // Sends after close are ignored.
            assertFalse(session.sendAudio(pcm))
        } finally {
            session.close()
            runCatching { serverSocket.get()?.close(1000, null) }
            server.shutdown()
        }
    }

    @Test
    fun serverErrorReportsFatalFailure() {
        val server = MockWebServer()
        val errorLatch = CountDownLatch(1)
        val failedLatch = CountDownLatch(1)
        val serverSocket = AtomicReference<WebSocket?>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSocket.set(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (parse(text).containsKey("setup")) {
                        webSocket.send("""{"error":{"code":400,"message":"API key not valid"}}""")
                    }
                }
            }),
        )
        server.start()
        val fatalErrors = CopyOnWriteArrayList<String>()
        val listener = object : dev.droidcue.app.realtime.RealtimeSession.Listener {
            override fun onError(message: String, fatal: Boolean) {
                if (fatal) {
                    fatalErrors += message
                    errorLatch.countDown()
                }
            }

            override fun onStateChanged(state: RealtimeConnectionState) {
                if (state == RealtimeConnectionState.FAILED) failedLatch.countDown()
            }
        }
        val session = GeminiLiveSession(client(), config(server), listener)
        try {
            session.connect()
            assertTrue(errorLatch.await(5, TimeUnit.SECONDS))
            assertTrue(failedLatch.await(5, TimeUnit.SECONDS))
            assertEquals(RealtimeConnectionState.FAILED, session.state.value)
            assertTrue(fatalErrors.single().contains("API key not valid"))
        } finally {
            session.close()
            runCatching { serverSocket.get()?.close(1000, null) }
            server.shutdown()
        }
    }

    @Test
    fun sendsAreDroppedUntilSetupComplete() {
        val server = MockWebServer()
        val setupLatch = CountDownLatch(1)
        val serverSocket = AtomicReference<WebSocket?>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSocket.set(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (parse(text).containsKey("setup")) setupLatch.countDown()
                }
            }),
        )
        server.start()
        val session = GeminiLiveSession(client(), config(server), object : dev.droidcue.app.realtime.RealtimeSession.Listener {})
        try {
            session.connect()
            assertTrue(setupLatch.await(5, TimeUnit.SECONDS))
            assertEquals(RealtimeConnectionState.CONNECTING, session.state.value)
            assertFalse(session.sendAudio(byteArrayOf(1, 2)))
            assertFalse(session.sendFrame("JPEG"))
            assertFalse(session.sendText("hi"))
            assertFalse(session.sendToolResponse(listOf(JsonObject(emptyMap()))))
            session.close()
            assertEquals(RealtimeConnectionState.CLOSED, session.state.value)
        } finally {
            session.close()
            runCatching { serverSocket.get()?.close(1000, null) }
            server.shutdown()
        }
    }

    @Test
    fun acceptsBinaryWebSocketFramesForSetupContentToolCallsAndMalformedFrames() {
        val server = MockWebServer()
        val serverSocket = AtomicReference<WebSocket?>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSocket.set(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (parse(text).containsKey("setup")) {
                        // H12: real endpoint may deliver UTF-8 JSON in binary frames.
                        webSocket.send("""{"setupComplete":{"sessionId":"s1"}}""".toByteArray().toByteString())
                    }
                }
            }),
        )
        server.start()
        val connected = CountDownLatch(1)
        val textLatch = CountDownLatch(1)
        val toolLatch = CountDownLatch(1)
        val malformed = CountDownLatch(1)
        val textOut = CopyOnWriteArrayList<String>()
        val toolOut = CopyOnWriteArrayList<RealtimeToolCall>()
        val listener = object : dev.droidcue.app.realtime.RealtimeSession.Listener {
            override fun onStateChanged(state: RealtimeConnectionState) {
                if (state == RealtimeConnectionState.CONNECTED) connected.countDown()
            }
            override fun onText(text: String) {
                textOut += text
                textLatch.countDown()
            }
            override fun onToolCall(calls: List<RealtimeToolCall>) {
                toolOut += calls
                toolLatch.countDown()
            }
            override fun onError(message: String, fatal: Boolean) {
                if (!fatal) malformed.countDown()
            }
        }
        val session = GeminiLiveSession(client(), config(server), listener)
        try {
            session.connect()
            assertTrue("binary setupComplete should connect", connected.await(5, TimeUnit.SECONDS))
            val socket = serverSocket.get()!!
            socket.send(
                """{"serverContent":{"modelTurn":{"parts":[{"text":"二进制文本"}]}}}""".toByteArray().toByteString(),
            )
            assertTrue(textLatch.await(2, TimeUnit.SECONDS))
            assertEquals("二进制文本", textOut.single())
            socket.send(
                """{"toolCall":{"functionCalls":[{"id":"bin_1","name":"tap","args":{"elementId":1}}]}}""".toByteArray().toByteString(),
            )
            assertTrue(toolLatch.await(2, TimeUnit.SECONDS))
            assertEquals("bin_1", toolOut.single().id)
            socket.send(byteArrayOf(0x7B, 0xFF.toByte(), 0x7D).toByteString())
            assertTrue("malformed binary frame should be non-fatal", malformed.await(2, TimeUnit.SECONDS))
            assertEquals(RealtimeConnectionState.CONNECTED, session.state.value)
        } finally {
            session.close()
            runCatching { serverSocket.get()?.close(1000, null) }
            server.shutdown()
        }
    }

    @Test
    fun closeCancelsConnectionImmediatelyWithoutWaitingForGracefulClose() {
        val server = MockWebServer()
        val serverClosed = CountDownLatch(1)
        val serverSocket = AtomicReference<WebSocket?>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSocket.set(webSocket)
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (parse(text).containsKey("setup")) {
                        webSocket.send("""{"setupComplete":{}}""")
                    }
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    serverClosed.countDown()
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    serverClosed.countDown()
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    serverClosed.countDown()
                }
            }),
        )
        server.start()
        val connected = CountDownLatch(1)
        val listener = object : dev.droidcue.app.realtime.RealtimeSession.Listener {
            override fun onStateChanged(state: RealtimeConnectionState) {
                if (state == RealtimeConnectionState.CONNECTED) connected.countDown()
            }
        }
        val session = GeminiLiveSession(client(), config(server), listener)
        try {
            session.connect()
            assertTrue(connected.await(5, TimeUnit.SECONDS))
            session.close()
            assertEquals(RealtimeConnectionState.CLOSED, session.state.value)
            assertTrue("server socket should be cancelled promptly", serverClosed.await(2, TimeUnit.SECONDS))
            assertFalse(session.sendAudio(byteArrayOf(1)))
        } finally {
            session.close()
            runCatching { serverSocket.get()?.close(1000, null) }
            server.shutdown()
        }
    }
}
