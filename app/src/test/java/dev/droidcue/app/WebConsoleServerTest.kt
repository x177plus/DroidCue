package dev.droidcue.app

import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.RecordItem
import dev.droidcue.app.data.RecordKind
import dev.droidcue.app.data.RecordedAction
import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.record.RecordingState
import dev.droidcue.app.task.LiveRouteResult
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.web.AudioRecognitionResult
import dev.droidcue.app.web.ForegroundAppInfo
import dev.droidcue.app.web.LiveLineInfo
import dev.droidcue.app.web.LiveLineStatusMapper
import dev.droidcue.app.web.LiveRequestContext
import dev.droidcue.app.web.LiveStartResult
import dev.droidcue.app.web.LiveState
import dev.droidcue.app.web.LiveStopResult
import dev.droidcue.app.web.LiveSubmitResult
import dev.droidcue.app.web.PendingConfirmationInfo
import dev.droidcue.app.web.RecordingOpResult
import dev.droidcue.app.web.ScreenFrameResult
import dev.droidcue.app.web.SecretKv
import dev.droidcue.app.web.WebConsoleBackend
import dev.droidcue.app.web.WebConsoleSecurity
import dev.droidcue.app.web.WebConsoleServer
import dev.droidcue.app.web.WebLiveAudioEvent
import dev.droidcue.app.web.WebLiveAudioHandle
import dev.droidcue.app.web.WebLiveAudioOpenResult
import dev.droidcue.app.web.WebLiveLinePolicy
import dev.droidcue.app.web.WebTls
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class WebConsoleServerTest {
    private class InMemoryKv : SecretKv {
        private val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
    }

    private class FakeBackend : WebConsoleBackend {
        var device = "测试手机"
        var accessibilityReady = true
        var accessibilityMessage = "无障碍已开启"
        var modelConfigured = true
        var modelName = "gpt-4o-mini"
        var speechReady = true
        var ocrReady = true
        var status: McpTaskStatus? = null
        var statuses: Map<String, McpTaskStatus> = emptyMap()
        var foreground: ForegroundAppInfo? = null
        var pendingConfirmation: PendingConfirmationInfo? = null
        var busy = false
        var recent: List<RecordItem> = emptyList()
        var submitResult: SubmitResult = SubmitResult.Started("t_fake")
        var stopResult = true
        var stopWithReceiptResult: LiveSubmitResult? = null
        var appendResult = true
        var audioResult: AudioRecognitionResult = AudioRecognitionResult.Ok("你好", 1200)
        var screenResult: ScreenFrameResult = ScreenFrameResult.Ok("QUJD", 720, 1600, 1_700_000_000_000L)
        var lastSubmitted: String? = null
        var lastAppended: String? = null
        var confirmResult: LiveSubmitResult = LiveSubmitResult("confirmed", "已确认：允许，任务继续执行")
        var lastConfirmText: String? = null
        var lastConfirmInstanceId: String? = null
        var lastWavSize: Int = -1
        var live: LiveState? = null
        var liveStartResult: LiveStartResult = LiveStartResult(ok = true, message = "已开启实时指令")
        var liveStopResult: LiveStopResult = LiveStopResult(ok = true, message = "已停止实时指令")
        var liveSubmitResult: LiveSubmitResult = LiveSubmitResult("submitted", "已开始执行", "t_live")
        var lastLiveText: String? = null
        var lastLiveInstanceId: String? = null
        var beginLiveContext: LiveRequestContext? = null
        var liveContextResult: LiveSubmitResult? = null
        var lastLiveContext: LiveRequestContext? = null
        var beginLiveCalls: Int = 0
        var recording: RecordingState? = null
        var recordingStartResult: RecordingOpResult = RecordingOpResult(ok = true, message = "已开始录制")
        var recordingStopResult: RecordingOpResult = RecordingOpResult(ok = true, message = "已保存片段")
        var lastRecordingSource: String? = null
        @Volatile var audioOpenHandler: ((emit: (WebLiveAudioEvent) -> Unit) -> WebLiveAudioOpenResult)? = null
        @Volatile var audioOpenCalls: Int = 0
        @Volatile var audioCloseCalls: Int = 0
        @Volatile var activeAudioHandle: WebLiveAudioHandle? = null

        override fun deviceName(): String = device
        override fun accessibilityReady(): Boolean = accessibilityReady
        override fun accessibilityMessage(): String = accessibilityMessage
        override fun modelConfigured(): Boolean = modelConfigured
        override fun modelName(): String = modelName
        override fun speechReady(): Boolean = speechReady
        override fun ocrReady(): Boolean = ocrReady
        override fun statusFor(taskId: String?): McpTaskStatus? =
            if (taskId.isNullOrBlank()) status else statuses[taskId] ?: status?.takeIf { it.taskId == taskId }
        override fun foregroundInfo(): ForegroundAppInfo? = foreground
        override fun pendingConfirmation(): PendingConfirmationInfo? = pendingConfirmation
        override fun isBusy(): Boolean = busy
        override fun recentTasks(limit: Int): List<RecordItem> = recent.take(limit)
        override suspend fun submit(instruction: String): SubmitResult {
            lastSubmitted = instruction
            return submitResult
        }
        override suspend fun stop(): Boolean = stopResult
        override suspend fun stopWithReceipt(): LiveSubmitResult =
            stopWithReceiptResult ?: if (stop()) {
                LiveSubmitResult("stopped", "已终止当前任务", cancelState = "requested")
            } else {
                LiveSubmitResult("rejected", "当前没有正在执行的任务", errorCode = "no_active_task")
            }
        override suspend fun appendInstruction(text: String): Boolean {
            lastAppended = text
            return appendResult
        }
        override suspend fun confirmText(text: String, instanceId: String?): LiveSubmitResult {
            lastConfirmText = text
            lastConfirmInstanceId = instanceId
            return confirmResult
        }
        override suspend fun recognizeAudio(wav: ByteArray): AudioRecognitionResult {
            lastWavSize = wav.size
            return audioResult
        }
        override suspend fun captureScreenFrame(): ScreenFrameResult = screenResult
        override fun liveState(): LiveState? = live
        override suspend fun startWebLive(): LiveStartResult = liveStartResult
        override suspend fun stopWebLive(): LiveStopResult = liveStopResult
        override suspend fun liveText(text: String, instanceId: String?): LiveSubmitResult {
            lastLiveText = text
            lastLiveInstanceId = instanceId
            return liveSubmitResult
        }
        override fun beginLiveTextRequest(): LiveRequestContext {
            beginLiveCalls++
            return beginLiveContext ?: super.beginLiveTextRequest()
        }
        override suspend fun liveTextWithContext(
            text: String,
            instanceId: String?,
            context: LiveRequestContext,
        ): LiveSubmitResult {
            lastLiveText = text
            lastLiveInstanceId = instanceId
            lastLiveContext = context
            return liveContextResult ?: liveSubmitResult
        }
        override fun recordingState(): RecordingState? = recording
        override suspend fun startRecording(source: String): RecordingOpResult {
            lastRecordingSource = source
            return recordingStartResult
        }
        override suspend fun stopRecording(): RecordingOpResult = recordingStopResult
        override fun openWebLiveAudio(emit: (WebLiveAudioEvent) -> Unit): WebLiveAudioOpenResult {
            audioOpenCalls++
            val result = audioOpenHandler?.invoke(emit)
                ?: WebLiveAudioOpenResult.Error("live_not_active", "请先开启实时指令")
            if (result is WebLiveAudioOpenResult.Ok) activeAudioHandle = result.handle
            return result
        }
        override fun closeWebLiveAudio() {
            audioCloseCalls++
            val handle = activeAudioHandle
            activeAudioHandle = null
            runCatching { handle?.close() }
        }
    }

    private data class Resp(
        val status: Int,
        val headers: Map<String, List<String>>,
        val body: String,
        val bytes: ByteArray,
    ) {
        fun header(name: String): List<String> =
            headers.entries.filter { it.key.equals(name, ignoreCase = true) }.flatMap { it.value }

        fun json(): JsonObject = Json.parseToJsonElement(body).jsonObject
    }

    private lateinit var tempDir: File
    private lateinit var backend: FakeBackend
    private lateinit var security: WebConsoleSecurity
    private lateinit var server: WebConsoleServer
    private lateinit var httpClient: OkHttpClient
    private var port: Int = 0

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("droidcue-web-test").toFile()
        backend = FakeBackend()
        security = WebConsoleSecurity(InMemoryKv(), { 1_000_000L }, Random(42))
        val ssl = WebTls.loadOrCreateSslContext(
            certFile = File(tempDir, "web.p12"),
            password = "test-pw".toCharArray(),
            dnsNames = listOf("localhost"),
            ipAddresses = listOf("127.0.0.1"),
        )
        httpClient = trustAllClient()
        server = WebConsoleServer(
            backend = backend,
            security = security,
            sslContextProvider = { ssl },
            htmlProvider = { "<!doctype html><html><head><title>DroidCue 网页控制台</title></head><body>DroidCue</body></html>" },
            logoProvider = { byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) },
            portProvider = { 0 },
            allowLanProvider = { false },
            deviceNameProvider = { backend.deviceName() },
            clock = { 1_000_000L },
        )
        assertTrue("server should start", server.start())
        port = server.state.value.port
        assertTrue("ephemeral port should be assigned", port > 0)
        assertTrue(server.state.value.running)
        assertEquals(false, server.state.value.allowLan)
    }

    @After
    fun tearDown() {
        server.stop()
        tempDir.deleteRecursively()
    }

    private fun request(
        method: String,
        path: String,
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
    ): Resp {
        val builder = Request.Builder().url("https://127.0.0.1:$port$path")
        headers.forEach { (k, v) -> builder.header(k, v) }
        val contentType = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?.toMediaTypeOrNull()
        val requestBody = when {
            body != null -> body.toRequestBody(contentType)
            method == "POST" -> ByteArray(0).toRequestBody(contentType)
            else -> null
        }
        builder.method(method, requestBody)
        httpClient.newCall(builder.build()).execute().use { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            return Resp(
                status = response.code,
                headers = response.headers.toMultimap(),
                body = String(bytes, Charsets.UTF_8),
                bytes = bytes,
            )
        }
    }

    private fun jsonBody(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    private fun pairRequest(code: String): Resp = request(
        "POST",
        "/api/pair",
        jsonBody("""{"code":"$code"}"""),
        mapOf("Content-Type" to "application/json"),
    )

    private fun pairAndGetCookie(): String {
        val pin = security.ensurePin()
        val resp = pairRequest(pin)
        assertEquals(200, resp.status)
        val setCookie = resp.header("Set-Cookie").firstOrNull()
        assertNotNull("Set-Cookie missing", setCookie)
        return setCookie!!.substringBefore(';')
    }

    private fun auth(cookie: String): Map<String, String> = mapOf(
        "Cookie" to cookie,
        "Content-Type" to "application/json",
    )

    @Test
    fun servesHtmlAndFavicon() {
        val html = request("GET", "/")
        assertEquals(200, html.status)
        assertTrue(html.header("Content-Type").any { it.contains("text/html") })
        assertTrue(html.body.contains("DroidCue"))
        assertTrue(html.header("Content-Security-Policy").any { it.contains("default-src 'self'") })
        assertEquals(listOf("DENY"), html.header("X-Frame-Options"))
        assertEquals(listOf("no-store"), html.header("Cache-Control"))
        assertEquals(listOf("nosniff"), html.header("X-Content-Type-Options"))
        assertEquals(listOf("no-referrer"), html.header("Referrer-Policy"))
        assertTrue("must not add CORS headers", html.header("Access-Control-Allow-Origin").isEmpty())

        val logo = request("GET", "/logo.png")
        assertEquals(200, logo.status)
        assertEquals(listOf("image/png"), logo.header("Content-Type"))
        assertEquals(listOf(0x89, 0x50, 0x4E, 0x47), logo.bytes.map { it.toInt() and 0xFF })
        assertEquals(405, request("POST", "/logo.png", "{}".toByteArray()).status)
        val favicon = request("GET", "/favicon.ico")
        assertEquals(204, favicon.status)
        assertEquals(0, favicon.bytes.size)

        val missing = request("GET", "/nope")
        assertEquals(404, missing.status)
        assertEquals("not_found", missing.json()["error"]?.jsonPrimitive?.content)

        val wrongMethod = request("POST", "/", jsonBody("{}"), mapOf("Content-Type" to "application/json"))
        assertEquals(405, wrongMethod.status)
        assertEquals(listOf("GET"), wrongMethod.header("Allow"))
    }

    @Test
    fun unpairedApiIsRejected() {
        val state = request("GET", "/api/state")
        assertEquals(401, state.status)
        assertEquals("unauthorized", state.json()["error"]?.jsonPrimitive?.content)

        val task = request("POST", "/api/task", jsonBody("""{"instruction":"你好"}"""), mapOf("Content-Type" to "application/json"))
        assertEquals(401, task.status)

        val unknownApi = request("GET", "/api/unknown")
        assertEquals(401, unknownApi.status)

        val wrongCode = pairRequest("000000")
        assertEquals(401, wrongCode.status)
        assertEquals("invalid_code", wrongCode.json()["error"]?.jsonPrimitive?.content)

        val nonJson = request("POST", "/api/pair", jsonBody("hello"), mapOf("Content-Type" to "text/plain"))
        assertEquals(400, nonJson.status)
    }

    @Test
    fun pairSuccessSetsCookieAndStateExposesContractFields() {
        val task = McpTaskStatus(
            taskId = "t_1",
            status = "running",
            instruction = "打开设置，把屏幕亮度调到最高",
            progressStep = 2,
            lastAction = "点击「显示」",
            app = "设置",
            summary = null,
            error = null,
            errorCode = null,
            cancelReason = null,
            pendingUserActionType = "password",
            pendingUserMessage = "请输入锁屏密码",
            stepCount = 2,
            elapsedMs = 1500,
            createdAt = 1_690_000_000_000L,
            terminal = false,
        )
        backend.status = task
        backend.busy = true
        backend.recent = listOf(
            RecordItem(
                id = "t_old",
                kind = RecordKind.TASK,
                title = "打开相机",
                status = TaskStatus.SUCCEEDED,
                sourceLabel = "网页",
                createdAt = 1_689_990_000_000L,
                elapsedMs = 2300,
                error = null,
            ),
        )

        val pin = security.ensurePin()
        val resp = pairRequest(pin)
        assertEquals(200, resp.status)
        assertTrue(resp.json()["ok"]?.jsonPrimitive?.boolean == true)
        val setCookie = resp.header("Set-Cookie").firstOrNull()
        assertNotNull(setCookie)
        val raw = setCookie!!
        assertTrue(raw.startsWith("dcweb="))
        assertTrue(raw.contains("HttpOnly"))
        assertTrue(raw.contains("SameSite=Strict"))
        assertTrue(raw.contains("Path=/"))
        assertTrue(raw.contains("Secure"))
        assertTrue(raw.contains("Max-Age=2592000"))
        val cookie = raw.substringBefore(';')

        val stateResp = request("GET", "/api/state", headers = mapOf("Cookie" to cookie))
        assertEquals(200, stateResp.status)
        val root = stateResp.json()
        assertEquals("测试手机", root["device"]?.jsonPrimitive?.content)
        assertEquals(port, root["web_port"]?.jsonPrimitive?.int)
        assertEquals(true, root["accessibility"]?.jsonObject?.get("ready")?.jsonPrimitive?.boolean)
        assertEquals("无障碍已开启", root["accessibility"]?.jsonObject?.get("message")?.jsonPrimitive?.content)
        assertEquals(true, root["model"]?.jsonObject?.get("configured")?.jsonPrimitive?.boolean)
        assertEquals("gpt-4o-mini", root["model"]?.jsonObject?.get("name")?.jsonPrimitive?.content)
        assertEquals(true, root["speech"]?.jsonObject?.get("ready")?.jsonPrimitive?.boolean)
        assertEquals(true, root["ocr"]?.jsonObject?.get("ready")?.jsonPrimitive?.boolean)
        assertEquals(true, root["busy"]?.jsonPrimitive?.boolean)
        assertEquals(1_000_000L, root["server_time"]?.jsonPrimitive?.long)

        val taskJson = root["task"]!!.jsonObject
        assertEquals("t_1", taskJson["task_id"]?.jsonPrimitive?.content)
        assertEquals("running", taskJson["status"]?.jsonPrimitive?.content)
        assertEquals("打开设置，把屏幕亮度调到最高", taskJson["instruction"]?.jsonPrimitive?.content)
        assertEquals(false, taskJson["terminal"]?.jsonPrimitive?.boolean)
        val progress = taskJson["progress"]!!.jsonObject
        assertEquals(2, progress["step"]?.jsonPrimitive?.int)
        assertEquals("点击「显示」", progress["last_action"]?.jsonPrimitive?.content)
        assertEquals("设置", progress["app"]?.jsonPrimitive?.content)
        assertTrue(taskJson["result"] is JsonNull)
        val pending = taskJson["pending_user_action"]!!.jsonObject
        assertEquals("password", pending["type"]?.jsonPrimitive?.content)
        assertEquals("请输入锁屏密码", pending["message"]?.jsonPrimitive?.content)
        assertTrue(taskJson["pending_confirmation"] is JsonNull)
        assertEquals(1_690_000_000_000L, taskJson["created_at"]?.jsonPrimitive?.long)

        val recent = root["recent"]!!.jsonArray
        assertEquals(1, recent.size)
        val item = recent[0].jsonObject
        assertEquals("t_old", item["task_id"]?.jsonPrimitive?.content)
        assertEquals("打开相机", item["title"]?.jsonPrimitive?.content)
        assertEquals("succeeded", item["status"]?.jsonPrimitive?.content)
        assertEquals("网页", item["source"]?.jsonPrimitive?.content)
        assertEquals(1_689_990_000_000L, item["created_at"]?.jsonPrimitive?.long)
        assertEquals(2300L, item["elapsed_ms"]?.jsonPrimitive?.long)

        // Completed task exposes result and clears pending action.
        backend.status = task.copy(
            status = "succeeded",
            terminal = true,
            summary = "亮度已调到最高",
            pendingUserActionType = null,
            pendingUserMessage = null,
            stepCount = 3,
            elapsedMs = 4200,
        )
        val done = request("GET", "/api/state", headers = mapOf("Cookie" to cookie)).json()
        val doneTask = done["task"]!!.jsonObject
        val result = doneTask["result"]!!.jsonObject
        assertEquals("亮度已调到最高", result["summary"]?.jsonPrimitive?.content)
        assertEquals(3, result["steps"]?.jsonPrimitive?.int)
        assertEquals(4200L, result["elapsed_ms"]?.jsonPrimitive?.long)
        assertTrue(doneTask["pending_user_action"] is JsonNull)
        assertTrue(doneTask["pending_confirmation"] is JsonNull)
    }

    @Test
    fun stateExposesPendingConfirmationReadOnly() {
        val cookie = pairAndGetCookie()
        backend.busy = true
        backend.status = McpTaskStatus(
            taskId = "t_confirm",
            status = "running",
            instruction = "打开OrbDrop，给D1159发一条消息，你好",
            progressStep = 6,
            lastAction = "等待确认：点击「发送」",
            app = "OrbDrop",
            summary = null,
            error = null,
            errorCode = null,
            cancelReason = null,
            pendingUserActionType = null,
            pendingUserMessage = null,
            stepCount = 6,
            elapsedMs = 8_000,
            createdAt = 1_690_000_000_000L,
            terminal = false,
        )
        backend.pendingConfirmation = PendingConfirmationInfo(
            instanceId = "ci-request-1",
            title = "要发送这条内容吗？",
            action = "点击「发送」",
            targetApp = "OrbDrop",
            riskLabel = "发送",
            riskNote = "发送类动作需要你手动确认",
            remainingMs = 55_000,
            timeoutMs = 60_000,
        )
        val withConfirm = request("GET", "/api/state", headers = mapOf("Cookie" to cookie))
        assertEquals(200, withConfirm.status)
        val taskJson = withConfirm.json()["task"]!!.jsonObject
        assertEquals("running", taskJson["status"]?.jsonPrimitive?.content)
        val confirm = taskJson["pending_confirmation"]!!.jsonObject
        assertEquals("ci-request-1", confirm["instance_id"]?.jsonPrimitive?.content)
        assertEquals("要发送这条内容吗？", confirm["title"]?.jsonPrimitive?.content)
        assertEquals("点击「发送」", confirm["action"]?.jsonPrimitive?.content)
        assertEquals("OrbDrop", confirm["target_app"]?.jsonPrimitive?.content)
        assertEquals("发送", confirm["risk_label"]?.jsonPrimitive?.content)
        assertEquals("发送类动作需要你手动确认", confirm["risk_note"]?.jsonPrimitive?.content)
        assertEquals(55_000L, confirm["remaining_ms"]?.jsonPrimitive?.long)
        assertEquals(60_000L, confirm["timeout_ms"]?.jsonPrimitive?.long)

        // Confirmation requires an exact phrase; an empty body is rejected.
        val emptyConfirm = request("POST", "/api/confirm", jsonBody("{}"), auth(cookie))
        assertEquals(400, emptyConfirm.status)
        assertEquals("empty_confirmation", emptyConfirm.json()["error"]?.jsonPrimitive?.content)

        backend.pendingConfirmation = null
        val cleared = request("GET", "/api/state", headers = mapOf("Cookie" to cookie)).json()
        assertTrue(cleared["task"]!!.jsonObject["pending_confirmation"] is JsonNull)
    }

    @Test
    fun taskStatusEndpointRequiresAuthAndResolvesExactTaskIds() {
        // Unauthenticated requests are rejected before parsing the body.
        val unpaired = request(
            "POST", "/api/task/status",
            jsonBody("""{"task_id":"t_done"}"""),
            mapOf("Content-Type" to "application/json"),
        )
        assertEquals(401, unpaired.status)
        assertEquals("unauthorized", unpaired.json()["error"]?.jsonPrimitive?.content)

        val cookie = pairAndGetCookie()
        val wrongMethod = request("GET", "/api/task/status", headers = mapOf("Cookie" to cookie))
        assertEquals(405, wrongMethod.status)
        assertEquals(listOf("POST"), wrongMethod.header("Allow"))

        val missing = request("POST", "/api/task/status", jsonBody("""{}"""), auth(cookie))
        assertEquals(400, missing.status)
        assertEquals("missing_task_id", missing.json()["error"]?.jsonPrimitive?.content)

        val queued = McpTaskStatus(
            taskId = "t_queue_alias",
            status = "queued",
            instruction = "打开设置",
            progressStep = 0,
            lastAction = "排队中（第 1 位）",
            errorCode = null,
            createdAt = 1_690_000_000_000L,
            terminal = false,
        )
        val done = McpTaskStatus(
            taskId = "t_done",
            status = "failed",
            instruction = "打开浏览器搜索示例游戏",
            progressStep = 3,
            lastAction = "打开浏览器",
            app = "浏览器",
            summary = "执行异常",
            error = "执行异常",
            errorCode = "internal_error",
            cancelReason = "web_stop",
            stepCount = 3,
            elapsedMs = 1500,
            createdAt = 1_690_000_000_100L,
            terminal = true,
        )
        backend.statuses = mapOf("t_queue_alias" to queued, "t_alias" to queued, "t_done" to done)

        val queuedResp = request(
            "POST", "/api/task/status",
            jsonBody("""{"task_id":"t_queue_alias"}"""),
            auth(cookie),
        )
        assertEquals(200, queuedResp.status)
        val queuedRoot = queuedResp.json()
        assertEquals(true, queuedRoot["ok"]?.jsonPrimitive?.boolean)
        val queuedTask = queuedRoot["task"]!!.jsonObject
        assertEquals("t_queue_alias", queuedTask["task_id"]?.jsonPrimitive?.content)
        assertEquals("queued", queuedTask["status"]?.jsonPrimitive?.content)
        assertEquals("打开设置", queuedTask["instruction"]?.jsonPrimitive?.content)
        assertEquals(false, queuedTask["terminal"]?.jsonPrimitive?.boolean)
        val queuedProgress = queuedTask["progress"]!!.jsonObject
        assertEquals(0, queuedProgress["step"]?.jsonPrimitive?.int)
        assertEquals(30, queuedProgress["max_steps"]?.jsonPrimitive?.int)
        assertEquals("排队中（第 1 位）", queuedProgress["last_action"]?.jsonPrimitive?.content)
        assertTrue(queuedTask["result"] is JsonNull)

        // An external/alias id resolves to the same task while preserving the queried id.
        val aliasResp = request(
            "POST", "/api/task/status",
            jsonBody("""{"task_id":"t_alias"}"""),
            auth(cookie),
        )
        assertEquals(200, aliasResp.status)
        assertEquals("t_queue_alias", aliasResp.json()["task"]!!.jsonObject["task_id"]?.jsonPrimitive?.content)

        // Terminal task exposes summary, error code, cancel reason and max step bound.
        val doneResp = request(
            "POST", "/api/task/status",
            jsonBody("""{"task_id":"t_done"}"""),
            auth(cookie),
        )
        assertEquals(200, doneResp.status)
        val doneTask = doneResp.json()["task"]!!.jsonObject
        assertEquals("failed", doneTask["status"]?.jsonPrimitive?.content)
        assertEquals(true, doneTask["terminal"]?.jsonPrimitive?.boolean)
        assertEquals(30, doneTask["progress"]!!.jsonObject["max_steps"]?.jsonPrimitive?.int)
        val result = doneTask["result"]!!.jsonObject
        assertEquals("执行异常", result["summary"]?.jsonPrimitive?.content)
        assertEquals("internal_error", result["error_code"]?.jsonPrimitive?.content)
        assertEquals("web_stop", result["cancel_reason"]?.jsonPrimitive?.content)
        assertEquals(3, result["steps"]?.jsonPrimitive?.int)
        assertEquals(1500L, result["elapsed_ms"]?.jsonPrimitive?.long)
        assertTrue(doneTask["pending_confirmation"] is JsonNull)
        assertTrue(doneTask["pending_user_action"] is JsonNull)

        val notFound = request(
            "POST", "/api/task/status",
            jsonBody("""{"task_id":"t_missing"}"""),
            auth(cookie),
        )
        assertEquals(404, notFound.status)
        assertEquals("task_not_found", notFound.json()["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun stateExposesForegroundAppInfoAndSelfFlag() {
        val cookie = pairAndGetCookie()

        val noService = request("GET", "/api/state", headers = mapOf("Cookie" to cookie)).json()
        assertTrue("foreground must be null when service is unavailable", noService["foreground"] is JsonNull)

        backend.foreground = ForegroundAppInfo("com.android.settings", "设置", isSelf = false)
        val other = request("GET", "/api/state", headers = mapOf("Cookie" to cookie)).json()
        val otherFg = other["foreground"]!!.jsonObject
        assertEquals("com.android.settings", otherFg["package"]?.jsonPrimitive?.content)
        assertEquals("设置", otherFg["label"]?.jsonPrimitive?.content)
        assertEquals(false, otherFg["is_self"]?.jsonPrimitive?.boolean)

        backend.foreground = ForegroundAppInfo("com.x177plus.droidcue", "DroidCue", isSelf = true)
        val self = request("GET", "/api/state", headers = mapOf("Cookie" to cookie)).json()
        val selfFg = self["foreground"]!!.jsonObject
        assertEquals("com.x177plus.droidcue", selfFg["package"]?.jsonPrimitive?.content)
        assertEquals("DroidCue", selfFg["label"]?.jsonPrimitive?.content)
        assertEquals(true, selfFg["is_self"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun fifthWrongPairAttemptLocksWith429() {
        repeat(4) {
            val resp = pairRequest("000000")
            assertEquals(401, resp.status)
            assertEquals("invalid_code", resp.json()["error"]?.jsonPrimitive?.content)
        }
        val fifth = pairRequest("000000")
        assertEquals(429, fifth.status)
        val body = fifth.json()
        assertEquals("too_many_attempts", body["error"]?.jsonPrimitive?.content)
        assertEquals(60, body["retry_after_s"]?.jsonPrimitive?.int)

        val correctWhileLocked = pairRequest(security.ensurePin())
        assertEquals(429, correctWhileLocked.status)
        assertEquals("too_many_attempts", correctWhileLocked.json()["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun taskSubmitCoversStartedBusyAndError() {
        val cookie = pairAndGetCookie()
        backend.submitResult = SubmitResult.Started("t_abc")
        val started = request(
            "POST", "/api/task",
            jsonBody("""{"instruction":"  打开设置  "}"""),
            auth(cookie),
        )
        assertEquals(202, started.status)
        assertEquals(true, started.json()["ok"]?.jsonPrimitive?.boolean)
        assertEquals("t_abc", started.json()["task_id"]?.jsonPrimitive?.content)
        assertEquals("running", started.json()["status"]?.jsonPrimitive?.content)
        assertEquals("打开设置", backend.lastSubmitted)

        backend.submitResult = SubmitResult.Busy("t_active")
        val busy = request("POST", "/api/task", jsonBody("""{"instruction":"打开相机"}"""), auth(cookie))
        assertEquals(409, busy.status)
        assertEquals("busy", busy.json()["error"]?.jsonPrimitive?.content)
        assertEquals("t_active", busy.json()["active_task_id"]?.jsonPrimitive?.content)

        backend.submitResult = SubmitResult.Error("未配置 API Key")
        val failed = request("POST", "/api/task", jsonBody("""{"instruction":"打开相机"}"""), auth(cookie))
        assertEquals(422, failed.status)
        assertEquals("submit_failed", failed.json()["error"]?.jsonPrimitive?.content)
        assertEquals("未配置 API Key", failed.json()["message"]?.jsonPrimitive?.content)

        val empty = request("POST", "/api/task", jsonBody("""{"instruction":"   "}"""), auth(cookie))
        assertEquals(400, empty.status)
        assertEquals("empty_instruction", empty.json()["error"]?.jsonPrimitive?.content)

        val tooLong = request(
            "POST", "/api/task",
            jsonBody("""{"instruction":"${"a".repeat(2001)}"}"""),
            auth(cookie),
        )
        assertEquals(400, tooLong.status)

        val malformed = request("POST", "/api/task", jsonBody("not json"), auth(cookie))
        assertEquals(400, malformed.status)
    }

    @Test
    fun stopAndInstructionEndpoints() {
        val cookie = pairAndGetCookie()
        backend.stopResult = true
        val stopped = request("POST", "/api/stop", jsonBody("{}"), auth(cookie))
        assertEquals(200, stopped.status)
        assertEquals(true, stopped.json()["ok"]?.jsonPrimitive?.boolean)

        backend.stopResult = false
        val noTask = request("POST", "/api/stop", jsonBody("{}"), auth(cookie))
        assertEquals(409, noTask.status)
        assertEquals("no_active_task", noTask.json()["error"]?.jsonPrimitive?.content)

        backend.appendResult = true
        val appended = request(
            "POST", "/api/instruction",
            jsonBody("""{"text":"  改为最高亮度  "}"""),
            auth(cookie),
        )
        assertEquals(200, appended.status)
        assertEquals(true, appended.json()["ok"]?.jsonPrimitive?.boolean)
        assertEquals("改为最高亮度", backend.lastAppended)

        backend.appendResult = false
        val noActive = request("POST", "/api/instruction", jsonBody("""{"text":"补充"}"""), auth(cookie))
        assertEquals(409, noActive.status)
        assertEquals("no_active_task", noActive.json()["error"]?.jsonPrimitive?.content)

        val blank = request("POST", "/api/instruction", jsonBody("""{"text":"  "}"""), auth(cookie))
        assertEquals(400, blank.status)
    }

    @Test
    fun screenFrameIsOneShotAndPrivacyBlocked() {
        val cookie = pairAndGetCookie()
        val ok = request("POST", "/api/screen/frame", jsonBody("{}"), auth(cookie))
        assertEquals(200, ok.status)
        val okJson = ok.json()
        assertEquals(true, okJson["ok"]?.jsonPrimitive?.boolean)
        assertEquals("data:image/jpeg;base64,QUJD", okJson["image"]?.jsonPrimitive?.content)
        assertEquals(720, okJson["width"]?.jsonPrimitive?.int)
        assertEquals(1600, okJson["height"]?.jsonPrimitive?.int)
        assertEquals(1_700_000_000_000L, okJson["captured_at"]?.jsonPrimitive?.long)
        assertTrue("frame response must not be cached", ok.header("Cache-Control").contains("no-store"))

        backend.screenResult = ScreenFrameResult.Blocked("sensitive_field", "当前页面含密码或验证码输入框，已暂停屏幕查看")
        val blocked = request("POST", "/api/screen/frame", jsonBody("{}"), auth(cookie))
        assertEquals(409, blocked.status)
        assertEquals("sensitive_field", blocked.json()["error"]?.jsonPrimitive?.content)
        assertTrue(blocked.json()["image"] == null)

        backend.screenResult = ScreenFrameResult.Error("screen_capture_failed", "未能获取当前屏幕画面", 500)
        val failed = request("POST", "/api/screen/frame", jsonBody("{}"), auth(cookie))
        assertEquals(500, failed.status)
        assertEquals("screen_capture_failed", failed.json()["error"]?.jsonPrimitive?.content)

        val wrongMethod = request("GET", "/api/screen/frame", headers = mapOf("Cookie" to cookie))
        assertEquals(405, wrongMethod.status)
        val unpaired = request("POST", "/api/screen/frame", jsonBody("{}"), mapOf("Content-Type" to "application/json"))
        assertEquals(401, unpaired.status)
    }

    @Test
    fun audioRecognizeEndpoints() {
        val cookie = pairAndGetCookie()
        val wav = ByteArray(64) { 1 }
        backend.audioResult = AudioRecognitionResult.Ok("你好", 1200)
        val ok = request(
            "POST", "/api/audio/recognize", wav,
            mapOf("Cookie" to cookie, "Content-Type" to "audio/wav"),
        )
        assertEquals(200, ok.status)
        assertEquals("你好", ok.json()["text"]?.jsonPrimitive?.content)
        assertEquals(1200L, ok.json()["duration_ms"]?.jsonPrimitive?.long)
        assertEquals(64, backend.lastWavSize)

        backend.audioResult = AudioRecognitionResult.Error(
            "speech_not_ready",
            "手机上的离线语音模型未安装，请先在手机「设置 → 语音与实时语音」下载（约 104 MB）",
            409,
        )
        val notReady = request(
            "POST", "/api/audio/recognize", wav,
            mapOf("Cookie" to cookie, "Content-Type" to "audio/wav"),
        )
        assertEquals(409, notReady.status)
        assertEquals("speech_not_ready", notReady.json()["error"]?.jsonPrimitive?.content)

        backend.audioResult = AudioRecognitionResult.Error("bad_audio", "需要 16 kHz 单声道 16 位 PCM WAV", 400)
        val bad = request(
            "POST", "/api/audio/recognize", wav,
            mapOf("Cookie" to cookie, "Content-Type" to "audio/wav"),
        )
        assertEquals(400, bad.status)
        assertEquals("bad_audio", bad.json()["error"]?.jsonPrimitive?.content)

        val wrongType = request(
            "POST", "/api/audio/recognize", wav,
            mapOf("Cookie" to cookie, "Content-Type" to "application/octet-stream"),
        )
        assertEquals(400, wrongType.status)
        assertEquals("bad_audio", wrongType.json()["error"]?.jsonPrimitive?.content)

        val unauth = request("POST", "/api/audio/recognize", wav, mapOf("Content-Type" to "audio/wav"))
        assertEquals(401, unauth.status)
    }

    @Test
    fun liveEndpointsRequireAuthAndExposeState() {
        val unauthStart = request("POST", "/api/live/start", jsonBody("{}"), mapOf("Content-Type" to "application/json"))
        assertEquals(401, unauthStart.status)
        val unauthText = request("POST", "/api/live/text", jsonBody("""{"text":"你好"}"""), mapOf("Content-Type" to "application/json"))
        assertEquals(401, unauthText.status)
        val unauthStop = request("POST", "/api/live/stop", jsonBody("{}"), mapOf("Content-Type" to "application/json"))
        assertEquals(401, unauthStop.status)

        val cookie = pairAndGetCookie()
        val initial = request("GET", "/api/state", headers = mapOf("Cookie" to cookie)).json()
        assertTrue(initial["live"] is JsonNull)
        assertTrue(initial["recording"] is JsonNull)

        backend.live = LiveState(
            active = true,
            partial = "正在听",
            lines = listOf(
                LiveLineInfo(
                    "instruction", "打开设置", taskId = "t_1", status = "running",
                    terminal = false, waitingConfirmation = true,
                ),
                LiveLineInfo(
                    "append", "亮度调到最高", taskId = "t_1", status = "failed",
                    terminal = true, errorCode = "loop_detected", summary = "任务失败",
                ),
                LiveLineInfo("stop", "终止操作"),
            ),
            client = "web",
        )
        val state = request("GET", "/api/state", headers = mapOf("Cookie" to cookie)).json()
        val live = state["live"]!!.jsonObject
        assertEquals(true, live["active"]?.jsonPrimitive?.boolean)
        assertEquals("web", live["client"]?.jsonPrimitive?.content)
        assertEquals("正在听", live["partial"]?.jsonPrimitive?.content)
        val lines = live["lines"]!!.jsonArray
        assertEquals(3, lines.size)
        assertEquals("instruction", lines[0].jsonObject["kind"]?.jsonPrimitive?.content)
        assertEquals("打开设置", lines[0].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals("t_1", lines[0].jsonObject["task_id"]?.jsonPrimitive?.content)
        assertEquals("running", lines[0].jsonObject["status"]?.jsonPrimitive?.content)
        assertEquals(false, lines[0].jsonObject["terminal"]?.jsonPrimitive?.boolean)
        assertEquals(true, lines[0].jsonObject["waiting_confirmation"]?.jsonPrimitive?.boolean)
        assertEquals(JsonNull, lines[0].jsonObject["error_code"])
        assertEquals("append", lines[1].jsonObject["kind"]?.jsonPrimitive?.content)
        assertEquals("t_1", lines[1].jsonObject["task_id"]?.jsonPrimitive?.content)
        assertEquals("failed", lines[1].jsonObject["status"]?.jsonPrimitive?.content)
        assertEquals(true, lines[1].jsonObject["terminal"]?.jsonPrimitive?.boolean)
        assertEquals("loop_detected", lines[1].jsonObject["error_code"]?.jsonPrimitive?.content)
        assertEquals("任务失败", lines[1].jsonObject["summary"]?.jsonPrimitive?.content)
        assertEquals(JsonNull, lines[2].jsonObject["task_id"])
        assertEquals(JsonNull, lines[2].jsonObject["status"])
        assertEquals(false, lines[2].jsonObject["waiting_confirmation"]?.jsonPrimitive?.boolean)

        val started = request("POST", "/api/live/start", jsonBody("{}"), auth(cookie))
        assertEquals(200, started.status)
        assertEquals(true, started.json()["ok"]?.jsonPrimitive?.boolean)

        backend.liveStartResult = LiveStartResult(false, "phone_live_active", "手机正在实时指令中")
        val conflict = request("POST", "/api/live/start", jsonBody("{}"), auth(cookie))
        assertEquals(409, conflict.status)
        assertEquals("phone_live_active", conflict.json()["error"]?.jsonPrimitive?.content)
        assertEquals("手机正在实时指令中", conflict.json()["message"]?.jsonPrimitive?.content)

        val stop = request("POST", "/api/live/stop", jsonBody("{}"), auth(cookie))
        assertEquals(200, stop.status)
        assertEquals(true, stop.json()["ok"]?.jsonPrimitive?.boolean)
        assertEquals(false, stop.json()["segment_saved"]?.jsonPrimitive?.boolean)

        val segment = RecordedSegment(
            id = "seg_1",
            title = "打开设置",
            source = "phone",
            instruction = "打开设置",
            startedAt = 1000L,
            endedAt = 2000L,
            createdAt = 2000L,
            actions = listOf(RecordedAction(seq = 1, summary = "点击 WLAN")),
        )
        backend.liveStopResult = LiveStopResult(true, message = "已停止并保存", segment = segment)
        val stopSaved = request("POST", "/api/live/stop", jsonBody("{}"), auth(cookie))
        assertEquals(200, stopSaved.status)
        assertEquals(true, stopSaved.json()["segment_saved"]?.jsonPrimitive?.boolean)
        assertEquals("seg_1", stopSaved.json()["segment_id"]?.jsonPrimitive?.content)
        assertEquals("打开设置", stopSaved.json()["segment_title"]?.jsonPrimitive?.content)
        assertEquals(1, stopSaved.json()["segment_steps"]?.jsonPrimitive?.int)

        backend.liveStopResult = LiveStopResult(false, "live_not_active", "当前没有开启实时指令")
        val stopFail = request("POST", "/api/live/stop", jsonBody("{}"), auth(cookie))
        assertEquals(409, stopFail.status)
        assertEquals("live_not_active", stopFail.json()["error"]?.jsonPrimitive?.content)

        val getStart = request("GET", "/api/live/start", headers = mapOf("Cookie" to cookie))
        assertEquals(405, getStart.status)
        assertEquals(listOf("POST"), getStart.header("Allow"))
    }

    @Test
    fun confirmPhraseEndpointValidatesAuthAndPendingState() {
        val unauth = request("POST", "/api/confirm", jsonBody("""{"text":"允许"}"""), mapOf("Content-Type" to "application/json"))
        assertEquals(401, unauth.status)
        val cookie = pairAndGetCookie()

        // Missing instance_id is rejected and never resolved against the currently pending request.
        val missingInstance = request("POST", "/api/confirm", jsonBody("""{"text":"允许"}"""), auth(cookie))
        assertEquals(400, missingInstance.status)
        assertEquals("missing_instance_id", missingInstance.json()["error"]?.jsonPrimitive?.content)
        assertTrue(backend.lastConfirmInstanceId == null)

        backend.confirmResult = LiveSubmitResult("rejected", "当前没有等待确认的操作")
        val none = request(
            "POST", "/api/confirm",
            jsonBody("""{"text":"允许","instance_id":"ci-none"}"""),
            auth(cookie),
        )
        assertEquals(409, none.status)
        assertEquals("confirmation_rejected", none.json()["error"]?.jsonPrimitive?.content)
        assertEquals("当前没有等待确认的操作", none.json()["message"]?.jsonPrimitive?.content)
        assertEquals("ci-none", backend.lastConfirmInstanceId)

        backend.confirmResult = LiveSubmitResult("confirmed", "已确认：拒绝，任务不再执行该动作")
        val denied = request(
            "POST", "/api/confirm",
            jsonBody("""{"text":"  拒绝  ","instance_id":"ci-request-1"}"""),
            auth(cookie),
        )
        assertEquals(200, denied.status)
        assertEquals("confirmed", denied.json()["action"]?.jsonPrimitive?.content)
        assertEquals("拒绝", backend.lastConfirmText)
        assertEquals("ci-request-1", backend.lastConfirmInstanceId)

        val blank = request("POST", "/api/confirm", jsonBody("""{"text":"  ","instance_id":"ci-request-1"}"""), auth(cookie))
        assertEquals(400, blank.status)
        assertEquals("empty_confirmation", blank.json()["error"]?.jsonPrimitive?.content)

        val tooLong = request(
            "POST", "/api/confirm",
            jsonBody("""{"text":"${"a".repeat(65)}","instance_id":"ci-request-1"}"""),
            auth(cookie),
        )
        assertEquals(400, tooLong.status)
        assertEquals("confirmation_too_long", tooLong.json()["error"]?.jsonPrimitive?.content)

        val getConfirm = request("GET", "/api/confirm", headers = mapOf("Cookie" to cookie))
        assertEquals(405, getConfirm.status)
        assertEquals(listOf("POST"), getConfirm.header("Allow"))
    }

    @Test
    fun cancellationPersistenceFailuresAreNotReportedAsSuccess() {
        val cookie = pairAndGetCookie()
        backend.stopWithReceiptResult = LiveSubmitResult(
            action = "rejected",
            message = "取消尚未持久化，可重试：detail",
            cancelReason = "web_stop",
            errorCode = "persistence_unavailable",
            retryable = true,
            cancelState = "persistence_pending",
        )
        val stop = request("POST", "/api/stop", jsonBody("{}"), auth(cookie))
        assertEquals(503, stop.status)
        assertEquals(false, stop.json()["ok"]?.jsonPrimitive?.boolean)
        assertEquals("persistence_unavailable", stop.json()["error"]?.jsonPrimitive?.content)
        assertEquals(true, stop.json()["retryable"]?.jsonPrimitive?.boolean)
        assertEquals("web_stop", stop.json()["cancel_reason"]?.jsonPrimitive?.content)
        assertEquals("persistence_pending", stop.json()["cancel_state"]?.jsonPrimitive?.content)
        backend.stopWithReceiptResult = null

        backend.live = LiveState(active = true, client = "web")
        backend.liveSubmitResult = LiveSubmitResult(
            action = "rejected",
            message = "取消尚未持久化，可重试：detail",
            cancelReason = "web_stop",
            errorCode = "persistence_unavailable",
            retryable = true,
            cancelState = "persistence_pending",
        )
        val text = request("POST", "/api/live/text", jsonBody("""{"text":"终止操作"}"""), auth(cookie))
        assertEquals(503, text.status)
        assertEquals(false, text.json()["ok"]?.jsonPrimitive?.boolean)
        assertEquals("persistence_unavailable", text.json()["error"]?.jsonPrimitive?.content)
        assertEquals(true, text.json()["retryable"]?.jsonPrimitive?.boolean)
        assertEquals("web_stop", text.json()["cancel_reason"]?.jsonPrimitive?.content)
        assertEquals("persistence_pending", text.json()["cancel_state"]?.jsonPrimitive?.content)

        backend.liveStopResult = LiveStopResult(
            ok = false,
            code = "persistence_unavailable",
            message = "已停止实时指令，但终止当前任务未持久化：detail",
            cancelledTask = false,
            cancelReason = "web_live_exit",
            errorCode = "persistence_unavailable",
            retryable = true,
            cancelState = "persistence_pending",
        )
        val stopLive = request("POST", "/api/live/stop", jsonBody("{}"), auth(cookie))
        assertEquals(409, stopLive.status)
        assertEquals(false, stopLive.json()["ok"]?.jsonPrimitive?.boolean)
        assertEquals("persistence_unavailable", stopLive.json()["error"]?.jsonPrimitive?.content)
        assertEquals(true, stopLive.json()["retryable"]?.jsonPrimitive?.boolean)
        assertEquals("web_live_exit", stopLive.json()["cancel_reason"]?.jsonPrimitive?.content)
        assertEquals("persistence_pending", stopLive.json()["cancel_state"]?.jsonPrimitive?.content)
    }

    @Test
    fun liveTextRequiresActiveSessionAndHandlesAllActions() {
        val cookie = pairAndGetCookie()
        val notActive = request("POST", "/api/live/text", jsonBody("""{"text":"打开设置"}"""), auth(cookie))
        assertEquals(409, notActive.status)
        assertEquals("live_not_active", notActive.json()["error"]?.jsonPrimitive?.content)

        backend.live = LiveState(active = true, client = "phone", partial = "手机中")
        val phoneBusy = request("POST", "/api/live/text", jsonBody("""{"text":"打开设置"}"""), auth(cookie))
        assertEquals(409, phoneBusy.status)
        assertEquals("phone_live_active", phoneBusy.json()["error"]?.jsonPrimitive?.content)

        backend.live = LiveState(active = true, client = "web")
        backend.liveSubmitResult = LiveSubmitResult("submitted", "已开始执行", "t_new")
        val submitted = request("POST", "/api/live/text", jsonBody("""{"text":"  打开设置  "}"""), auth(cookie))
        assertEquals(200, submitted.status)
        assertEquals("submitted", submitted.json()["action"]?.jsonPrimitive?.content)
        assertEquals("t_new", submitted.json()["task_id"]?.jsonPrimitive?.content)
        assertEquals("打开设置", backend.lastLiveText)
        assertTrue(backend.lastLiveInstanceId == null)

        backend.liveSubmitResult = LiveSubmitResult("appended", "已追加到当前任务")
        val appended = request("POST", "/api/live/text", jsonBody("""{"text":"把亮度调到最高"}"""), auth(cookie))
        assertEquals(200, appended.status)
        assertEquals("appended", appended.json()["action"]?.jsonPrimitive?.content)

        backend.liveSubmitResult = LiveSubmitResult("stopped", "已终止当前任务，实时指令仍开启")
        val stopped = request("POST", "/api/live/text", jsonBody("""{"text":"终止操作"}"""), auth(cookie))
        assertEquals(200, stopped.status)
        assertEquals("stopped", stopped.json()["action"]?.jsonPrimitive?.content)

        backend.liveSubmitResult = LiveSubmitResult("confirmed", "已确认：允许，任务继续执行")
        val confirmed = request(
            "POST", "/api/live/text",
            jsonBody("""{"text":"允许","instance_id":"ci-live-1"}"""),
            auth(cookie),
        )
        assertEquals(200, confirmed.status)
        assertEquals("confirmed", confirmed.json()["action"]?.jsonPrimitive?.content)
        assertEquals("已确认：允许，任务继续执行", confirmed.json()["message"]?.jsonPrimitive?.content)
        assertEquals("ci-live-1", backend.lastLiveInstanceId)

        backend.liveSubmitResult = LiveSubmitResult("rejected", "手机正在执行其他任务")
        val rejected = request("POST", "/api/live/text", jsonBody("""{"text":"再试一次"}"""), auth(cookie))
        assertEquals(409, rejected.status)
        assertEquals("live_rejected", rejected.json()["error"]?.jsonPrimitive?.content)
        assertEquals("rejected", rejected.json()["action"]?.jsonPrimitive?.content)

        val blank = request("POST", "/api/live/text", jsonBody("""{"text":"  "}"""), auth(cookie))
        assertEquals(400, blank.status)
        assertEquals("empty_instruction", blank.json()["error"]?.jsonPrimitive?.content)

        val tooLong = request(
            "POST", "/api/live/text",
            jsonBody("""{"text":"${"a".repeat(2001)}"}"""),
            auth(cookie),
        )
        assertEquals(400, tooLong.status)
        assertEquals("instruction_too_long", tooLong.json()["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun recordingEndpointsAndState() {
        val unauthStart = request("POST", "/api/recording/start", jsonBody("{}"), mapOf("Content-Type" to "application/json"))
        assertEquals(401, unauthStart.status)
        val unauthStop = request("POST", "/api/recording/stop", jsonBody("{}"), mapOf("Content-Type" to "application/json"))
        assertEquals(401, unauthStop.status)

        val cookie = pairAndGetCookie()
        backend.recording = RecordingState(active = true, startedAt = 1_234_000L, stepCount = 3, source = "web")
        val state = request("GET", "/api/state", headers = mapOf("Cookie" to cookie)).json()
        val rec = state["recording"]!!.jsonObject
        assertEquals(true, rec["active"]?.jsonPrimitive?.boolean)
        assertEquals(1_234_000L, rec["started_at"]?.jsonPrimitive?.long)
        assertEquals(3, rec["steps"]?.jsonPrimitive?.int)

        val started = request("POST", "/api/recording/start", jsonBody("{}"), auth(cookie))
        assertEquals(200, started.status)
        assertEquals(true, started.json()["ok"]?.jsonPrimitive?.boolean)
        assertEquals("web", backend.lastRecordingSource)
        assertEquals(true, started.json()["recording"]?.jsonObject?.get("active")?.jsonPrimitive?.boolean)

        backend.recordingStartResult = RecordingOpResult(false, "already_recording", "已经在录制中")
        val already = request("POST", "/api/recording/start", jsonBody("{}"), auth(cookie))
        assertEquals(409, already.status)
        assertEquals("already_recording", already.json()["error"]?.jsonPrimitive?.content)

        val segment = RecordedSegment(
            id = "seg_2",
            title = "打开设置",
            source = "web",
            instruction = "打开设置",
            startedAt = 10L,
            endedAt = 20L,
            createdAt = 20L,
            actions = listOf(
                RecordedAction(seq = 1, summary = "打开设置"),
                RecordedAction(seq = 2, summary = "点击 WLAN"),
            ),
        )
        backend.recordingStopResult = RecordingOpResult(ok = true, message = "已保存片段", segment = segment, steps = 2)
        val stopped = request("POST", "/api/recording/stop", jsonBody("{}"), auth(cookie))
        assertEquals(200, stopped.status)
        assertEquals(true, stopped.json()["ok"]?.jsonPrimitive?.boolean)
        assertEquals("seg_2", stopped.json()["segment_id"]?.jsonPrimitive?.content)
        assertEquals("打开设置", stopped.json()["title"]?.jsonPrimitive?.content)
        assertEquals(2, stopped.json()["steps"]?.jsonPrimitive?.int)

        backend.recordingStopResult = RecordingOpResult(false, "no_steps", "未录到可转换的步骤")
        val noSteps = request("POST", "/api/recording/stop", jsonBody("{}"), auth(cookie))
        assertEquals(409, noSteps.status)
        assertEquals("no_steps", noSteps.json()["error"]?.jsonPrimitive?.content)
        assertEquals("未录到可转换的步骤", noSteps.json()["message"]?.jsonPrimitive?.content)

        val getStart = request("GET", "/api/recording/start", headers = mapOf("Cookie" to cookie))
        assertEquals(405, getStart.status)
        assertEquals(listOf("POST"), getStart.header("Allow"))
    }

    @Test
    fun methodMismatchAndUnknownApiPaths() {
        val cookie = pairAndGetCookie()

        val getTask = request("GET", "/api/task", headers = mapOf("Cookie" to cookie))
        assertEquals(405, getTask.status)
        assertEquals(listOf("POST"), getTask.header("Allow"))

        val postState = request("POST", "/api/state", jsonBody("{}"), auth(cookie))
        assertEquals(405, postState.status)
        assertEquals(listOf("GET"), postState.header("Allow"))

        val unknown = request("GET", "/api/does-not-exist", headers = mapOf("Cookie" to cookie))
        assertEquals(404, unknown.status)
        assertEquals("not_found", unknown.json()["error"]?.jsonPrimitive?.content)

        val getPair = request("GET", "/api/pair")
        assertEquals(405, getPair.status)
        assertEquals(listOf("POST"), getPair.header("Allow"))
    }

    @Test
    fun logoutRevokesSessionAndExpiresCookie() {
        val cookie = pairAndGetCookie()
        assertEquals(200, request("GET", "/api/state", headers = mapOf("Cookie" to cookie)).status)

        val logout = request("POST", "/api/logout", jsonBody("{}"), auth(cookie))
        assertEquals(200, logout.status)
        assertEquals(true, logout.json()["ok"]?.jsonPrimitive?.boolean)
        val cleared = logout.header("Set-Cookie").firstOrNull().orEmpty()
        assertTrue(cleared.contains("Max-Age=0"))
        assertTrue(cleared.contains("dcweb="))

        assertEquals(401, request("GET", "/api/state", headers = mapOf("Cookie" to cookie)).status)
        val taskWithOldCookie = request(
            "POST", "/api/task", jsonBody("""{"instruction":"打开设置"}"""), auth(cookie),
        )
        assertEquals(401, taskWithOldCookie.status)

        val logoutNoCookie = request("POST", "/api/logout", jsonBody("{}"), mapOf("Content-Type" to "application/json"))
        assertEquals(401, logoutNoCookie.status)
    }

    private class WsProbe : WebSocketListener() {
        val textMessages = LinkedBlockingQueue<String>()
        val opened = CountDownLatch(1)
        val terminated = CountDownLatch(1)
        @Volatile var closeCode: Int? = null
        @Volatile var failureResponseCode: Int? = null

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.countDown()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            textMessages.offer(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (closeCode == null) closeCode = code
            terminated.countDown()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (closeCode == null) closeCode = code
            terminated.countDown()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            failureResponseCode = response?.code
            terminated.countDown()
        }

        fun awaitJson(timeoutMs: Long = 5000): JsonObject {
            val text = textMessages.poll(timeoutMs, TimeUnit.MILLISECONDS)
                ?: throw AssertionError("timed out waiting for WebSocket message")
            return Json.parseToJsonElement(text).jsonObject
        }
    }

    private fun waitUntil(timeoutMs: Long = 3000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun webSocketLiveAudioRoundTripAndRequiresCookie() {
        val unauthProbe = WsProbe()
        httpClient.newWebSocket(
            Request.Builder().url("wss://127.0.0.1:$port/ws/live").build(),
            unauthProbe,
        )
        assertTrue(unauthProbe.terminated.await(5, TimeUnit.SECONDS))
        assertEquals(401, unauthProbe.failureResponseCode)
        assertEquals(0, backend.audioOpenCalls)

        val cookie = pairAndGetCookie()
        val received = ByteArrayOutputStream()
        val handleClosed = CountDownLatch(1)
        backend.audioOpenHandler = { emit ->
            WebLiveAudioOpenResult.Ok(object : WebLiveAudioHandle {
                override fun feedPcm16(bytes: ByteArray) {
                    synchronized(received) {
                        received.write(bytes)
                        if (received.size() >= 4) {
                            emit(WebLiveAudioEvent.Partial("打开"))
                            emit(WebLiveAudioEvent.Partial("打开设置"))
                            emit(WebLiveAudioEvent.Final("打开设置"))
                            emit(WebLiveAudioEvent.Result("submitted", "已开始执行", "t_ws", "打开设置"))
                            emit(
                                WebLiveAudioEvent.Result(
                                    action = "rejected",
                                    message = "取消尚未持久化，可重试",
                                    taskId = null,
                                    text = "终止操作",
                                    cancelReason = "web_stop",
                                    errorCode = "persistence_unavailable",
                                    retryable = true,
                                    cancelState = "persistence_pending",
                                )
                            )
                        }
                    }
                }

                override fun close() {
                    handleClosed.countDown()
                }
            })
        }
        val probe = WsProbe()
        val ws = httpClient.newWebSocket(
            Request.Builder().url("wss://127.0.0.1:$port/ws/live").header("Cookie", cookie).build(),
            probe,
        )
        assertTrue(probe.opened.await(5, TimeUnit.SECONDS))
        ws.send(byteArrayOf(1, 2, 3, 4).toByteString())

        val p1 = probe.awaitJson()
        assertEquals("partial", p1["type"]?.jsonPrimitive?.content)
        assertEquals("打开", p1["text"]?.jsonPrimitive?.content)
        val p2 = probe.awaitJson()
        assertEquals("partial", p2["type"]?.jsonPrimitive?.content)
        assertEquals("打开设置", p2["text"]?.jsonPrimitive?.content)
        val fin = probe.awaitJson()
        assertEquals("final", fin["type"]?.jsonPrimitive?.content)
        assertEquals("打开设置", fin["text"]?.jsonPrimitive?.content)
        val res = probe.awaitJson()
        assertEquals("result", res["type"]?.jsonPrimitive?.content)
        assertEquals("submitted", res["action"]?.jsonPrimitive?.content)
        assertEquals("已开始执行", res["message"]?.jsonPrimitive?.content)
        assertEquals("t_ws", res["task_id"]?.jsonPrimitive?.content)
        assertEquals("打开设置", res["text"]?.jsonPrimitive?.content)
        val resFields = probe.awaitJson()
        assertEquals("result", resFields["type"]?.jsonPrimitive?.content)
        assertEquals("rejected", resFields["action"]?.jsonPrimitive?.content)
        assertEquals("终止操作", resFields["text"]?.jsonPrimitive?.content)
        assertEquals("web_stop", resFields["cancel_reason"]?.jsonPrimitive?.content)
        assertEquals("persistence_unavailable", resFields["error"]?.jsonPrimitive?.content)
        assertEquals("persistence_unavailable", resFields["error_code"]?.jsonPrimitive?.content)
        assertEquals(true, resFields["retryable"]?.jsonPrimitive?.boolean)
        assertEquals("persistence_pending", resFields["cancel_state"]?.jsonPrimitive?.content)
        assertEquals(4, synchronized(received) { received.size() })
        assertEquals(1, backend.audioOpenCalls)

        ws.close(1000, "done")
        assertTrue(probe.terminated.await(5, TimeUnit.SECONDS))
        assertTrue(handleClosed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun webSocketRejectsSecondConnectionAndLiveStopClosesStream() {
        val cookie = pairAndGetCookie()
        val handleClosed = CountDownLatch(1)
        backend.audioOpenHandler = {
            WebLiveAudioOpenResult.Ok(object : WebLiveAudioHandle {
                override fun feedPcm16(bytes: ByteArray) {}
                override fun close() {
                    handleClosed.countDown()
                }
            })
        }
        val probe1 = WsProbe()
        val ws1 = httpClient.newWebSocket(
            Request.Builder().url("wss://127.0.0.1:$port/ws/live").header("Cookie", cookie).build(),
            probe1,
        )
        assertTrue(probe1.opened.await(5, TimeUnit.SECONDS))
        waitUntil { backend.audioOpenCalls == 1 }

        val probe2 = WsProbe()
        httpClient.newWebSocket(
            Request.Builder().url("wss://127.0.0.1:$port/ws/live").header("Cookie", cookie).build(),
            probe2,
        )
        val busy = probe2.awaitJson()
        assertEquals("error", busy["type"]?.jsonPrimitive?.content)
        assertEquals("busy", busy["code"]?.jsonPrimitive?.content)
        assertEquals("已有网页语音连接", busy["message"]?.jsonPrimitive?.content)
        assertTrue(probe2.terminated.await(5, TimeUnit.SECONDS))
        assertEquals(1008, probe2.closeCode)
        assertEquals(1, backend.audioOpenCalls)

        backend.liveStopResult = LiveStopResult(ok = true, message = "已停止实时指令")
        val stop = request("POST", "/api/live/stop", jsonBody("{}"), auth(cookie))
        assertEquals(200, stop.status)
        val stopped = probe1.awaitJson()
        assertEquals("live_stopped", stopped["type"]?.jsonPrimitive?.content)
        assertTrue(probe1.terminated.await(5, TimeUnit.SECONDS))
        assertEquals(1001, probe1.closeCode)
        assertTrue(handleClosed.await(5, TimeUnit.SECONDS))
        assertTrue(backend.audioCloseCalls >= 1)
        ws1.cancel()
    }

    @Test
    fun serverStopClosesActiveWebSocket() {
        val cookie = pairAndGetCookie()
        val handleClosed = CountDownLatch(1)
        backend.audioOpenHandler = {
            WebLiveAudioOpenResult.Ok(object : WebLiveAudioHandle {
                override fun feedPcm16(bytes: ByteArray) {}
                override fun close() {
                    handleClosed.countDown()
                }
            })
        }
        val probe = WsProbe()
        httpClient.newWebSocket(
            Request.Builder().url("wss://127.0.0.1:$port/ws/live").header("Cookie", cookie).build(),
            probe,
        )
        assertTrue(probe.opened.await(5, TimeUnit.SECONDS))
        waitUntil { backend.audioOpenCalls == 1 }
        server.stop()
        val stopped = probe.awaitJson()
        assertEquals("live_stopped", stopped["type"]?.jsonPrimitive?.content)
        assertTrue(probe.terminated.await(5, TimeUnit.SECONDS))
        assertEquals(1001, probe.closeCode)
        assertTrue(handleClosed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun liveTextRequestFreezesFirstBindingAndDoesNotBorrowNewSession() {
        val cookie = pairAndGetCookie()
        val staleBinding = "web-session-A-binding"
        val context = LiveRequestContext(
            state = LiveState(active = true, client = "web", partial = "会话A"),
            binding = staleBinding,
        )
        backend.beginLiveContext = context
        backend.liveSubmitResult = LiveSubmitResult("rejected", "会话已切换，旧请求不得借用新会话", errorCode = "stale_binding")
        backend.liveContextResult = LiveSubmitResult("submitted", "已开始执行", "t_A")
        // Simulate the HTTP handler's old two-read race: the global live state changes to
        // session B right after beginLiveTextRequest captured session A, while the request is
        // still carrying its frozen context. The server must submit with the frozen A context.
        backend.live = LiveState(active = true, client = "web", partial = "会话A")
        val response = request(
            "POST",
            "/api/live/text",
            jsonBody("""{"text":"旧会话请求"}"""),
            auth(cookie),
        )
        assertEquals(200, response.status)
        assertEquals("submitted", response.json()["action"]?.jsonPrimitive?.content)
        assertEquals("old HTTP entry must freeze once", 1, backend.beginLiveCalls)
        assertEquals("旧会话请求", backend.lastLiveText)
        assertEquals("frozen context must carry the first binding", staleBinding, backend.lastLiveContext?.binding)
        assertEquals("会话A", backend.lastLiveContext?.state?.partial)
    }

    @Test
    fun liveLineStatusMapperCoversQueuedRunningWaitingTerminalAndUnknown() {
        val unbound = LiveLineStatusMapper.map(
            "stop", "终止操作", null, McpTaskStatus(taskId = "t", status = "running"), true,
        )
        assertNull(unbound.taskId)
        assertNull(unbound.status)
        assertNull(unbound.terminal)

        val unknown = LiveLineStatusMapper.map("instruction", "指令", "t_gone", null, false)
        assertEquals("t_gone", unknown.taskId)
        assertEquals("unknown", unknown.status)
        assertEquals(true, unknown.terminal)

        fun status(
            wire: String,
            terminal: Boolean = false,
            error: String? = null,
            errorCode: String? = null,
            summary: String? = null,
            pendingUserType: String? = null,
            pendingUserMessage: String? = null,
        ) = McpTaskStatus(
            taskId = "t_1", status = wire, error = error, errorCode = errorCode, summary = summary,
            pendingUserActionType = pendingUserType, pendingUserMessage = pendingUserMessage,
            terminal = terminal,
        )
        for (wire in listOf("queued", "running", "needs_user", "succeeded", "done_unverified", "failed", "cancelled")) {
            val terminal = wire in setOf("needs_user", "succeeded", "done_unverified", "failed", "cancelled")
            val mapped = LiveLineStatusMapper.map(
                "instruction", "打开设置", "t_1", status(wire, terminal = terminal), true,
            )
            assertEquals(wire, mapped.status)
            assertEquals(terminal, mapped.terminal)
            assertEquals("only non-terminal tasks can show a pending confirmation", !terminal, mapped.waitingConfirmation)
        }
        val failed = LiveLineStatusMapper.map(
            "append", "继续", "t_1",
            status("failed", terminal = true, error = "err", errorCode = "loop_detected", summary = "失败摘要"),
            false,
        )
        assertEquals("loop_detected", failed.errorCode)
        assertEquals("失败摘要", failed.summary)
        val waitingUser = LiveLineStatusMapper.map(
            "instruction", "打开设置", "t_1",
            status("running", pendingUserType = "password", pendingUserMessage = "等待密码"),
            false,
        )
        assertEquals("等待密码", waitingUser.summary)
    }

    @Test
    fun webLiveLinePolicyBindsTaskIdsPerRouteAndStopConfirmStayUnbound() {
        val appended = WebLiveLinePolicy.routeLine("改成蓝色", LiveRouteResult.Appended("t_1", "append"))!!
        assertEquals("append", appended.kind)
        assertEquals("t_1", appended.taskId)
        val replaced = WebLiveLinePolicy.routeLine(
            "返回桌面", LiveRouteResult.Replaced("t_new", "t_old", "heuristic_new_command"),
        )!!
        assertEquals("instruction", replaced.kind)
        assertEquals("t_new", replaced.taskId)
        val started = WebLiveLinePolicy.routeLine("打开设置", LiveRouteResult.Started("t_2", "new_task"))!!
        assertEquals("instruction", started.kind)
        assertEquals("t_2", started.taskId)
        assertNull(WebLiveLinePolicy.routeLine("x", LiveRouteResult.Busy("busy")))
        assertNull(WebLiveLinePolicy.stopLine("终止操作").taskId)
        assertNull(WebLiveLinePolicy.confirmLine("允许").taskId)
        assertEquals("t_3", WebLiveLinePolicy.instructionLine("新任务", "t_3").taskId)

        val oldJson = AppJson.encodeToString(VoiceLine.serializer(), VoiceLine("旧行", "instruction", at = 1L))
        assertFalse("default taskId must stay omitted from persisted JSON", oldJson.contains("taskId"))
        assertNull(AppJson.decodeFromString(VoiceLine.serializer(), oldJson).taskId)
        val roundTrip = AppJson.decodeFromString(
            VoiceLine.serializer(),
            AppJson.encodeToString(VoiceLine.serializer(), VoiceLine("新行", "append", at = 2L, taskId = "t_9")),
        )
        assertEquals("t_9", roundTrip.taskId)
        assertEquals("append", roundTrip.kind)
    }

    private fun trustAllClient(): OkHttpClient {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}
