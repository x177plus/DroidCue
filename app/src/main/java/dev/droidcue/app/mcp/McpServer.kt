package dev.droidcue.app.mcp

import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.newId
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.McpSubmitResult
import dev.droidcue.app.task.McpTaskLimits
import dev.droidcue.app.task.McpTaskStatus
import dev.droidcue.app.task.TaskEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class McpState(
    val running: Boolean = false,
    val port: Int = 28765,
    val allowLan: Boolean = false,
    val error: String? = null,
)

class McpServer(
    private val db: AppDatabase,
    private val taskEngine: TaskEngine,
    private val settingsStore: SettingsStore,
    private val secureStore: SecureStore,
    /** M-09: shared persistent idempotency ledger (AppContainer passes the TaskEngine instance). */
    private val idempotency: McpIdempotencyStore = McpIdempotencyStore(
        persistence = DbMcpIdempotencyPersistence(db),
    ),
) {
    private val _state = MutableStateFlow(McpState())
    val state: StateFlow<McpState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var acceptThread: Thread? = null
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** H9: clear-all-data resets idempotency state so old task identities cannot be reused. */
    fun clearAllState() {
        idempotency.clear()
    }

    fun ensureToken(): String {
        val existing = secureStore.getSecret(SecureStore.MCP_TOKEN)
        if (!existing.isNullOrBlank()) return existing
        val token = secureStore.generateToken()
        secureStore.putSecret(SecureStore.MCP_TOKEN, token)
        return token
    }

    fun currentToken(): String = ensureToken()

    fun start(): Boolean {
        if (running.get()) return true
        val settings = settingsStore.state.value
        val port = settings.mcpPort.coerceIn(1024, 65535)
        ensureToken()
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(if (settings.mcpAllowLan) "0.0.0.0" else "127.0.0.1", port))
            serverSocket = socket
            running.set(true)
            val pool = Executors.newCachedThreadPool()
            executor = pool
            _state.value = McpState(running = true, port = port, allowLan = settings.mcpAllowLan)
            val thread = Thread {
                while (running.get()) {
                    try {
                        val client = socket.accept()
                        pool.execute { handleConnection(client) }
                    } catch (_: SocketException) {
                        break
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }
            thread.name = "droidcue-mcp-accept"
            acceptThread = thread
            thread.start()
            true
        } catch (e: Exception) {
            _state.value = McpState(running = false, port = port, allowLan = settings.mcpAllowLan, error = "MCP 启动失败：${e.message ?: "端口被占用或权限不足"}")
            false
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        val currentExecutor = executor
        executor = null
        runCatching { currentExecutor?.shutdownNow() }
        // H10-01: allow already accepted synchronous submissions a bounded chance to unwind;
        // the frozen data-clear epoch still rejects them if the clear follows.
        runCatching { currentExecutor?.awaitTermination(1, TimeUnit.SECONDS) }
        acceptThread?.interrupt()
        acceptThread = null
        _state.value = McpState(running = false, port = _state.value.port, allowLan = _state.value.allowLan)
    }

    private fun handleConnection(socket: Socket) {
        socket.use { s ->
            runCatching { s.soTimeout = 15_000 }
            val input = BufferedInputStream(s.getInputStream())
            val output = s.getOutputStream()
            val request = readRequest(input) ?: return@use
            val path = request.path.substringBefore('?')
            if (path != "/mcp") {
                writeResponse(output, 404, "application/json", """{"error":"not found"}""")
                return@use
            }
            if (request.method == "GET") {
                writeResponse(output, 405, "application/json", """{"error":"SSE stream not offered; use POST /mcp"}""", mapOf("Allow" to "POST"))
                return@use
            }
            if (request.method == "OPTIONS") {
                writeResponse(output, 204, "text/plain", "", mapOf("Allow" to "POST, OPTIONS"))
                return@use
            }
            if (request.method != "POST") {
                writeResponse(output, 405, "application/json", """{"error":"method not allowed"}""", mapOf("Allow" to "POST"))
                return@use
            }
            val token = ensureToken()
            val auth = request.headers["authorization"].orEmpty()
            if (auth != "Bearer $token") {
                writeResponse(
                    output,
                    401,
                    "application/json",
                    """{"error":"unauthorized","message":"Bearer token required"}""",
                    mapOf("WWW-Authenticate" to "Bearer"),
                )
                return@use
            }
            val bodyText = request.body.toString(Charsets.UTF_8).trim()
            if (bodyText.isEmpty()) {
                writeResponse(output, 400, "application/json", """{"error":"empty body"}""")
                return@use
            }
            val payload = runCatching { json.parseToJsonElement(bodyText).jsonObject }.getOrNull()
            if (payload == null) {
                writeResponse(
                    output,
                    400,
                    "application/json",
                    errorResponse(JsonNull, -32700, "Parse error"),
                )
                return@use
            }
            val id: JsonElement = payload["id"] ?: JsonNull
            val method = (payload["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (method == null) {
                writeResponse(output, 400, "application/json", errorResponse(id, -32600, "Invalid Request"))
                return@use
            }
            if (!payload.containsKey("id")) {
                // JSON-RPC notification (e.g. notifications/initialized)
                writeResponse(output, 202, "application/json", "")
                return@use
            }
            val params = payload["params"] as? JsonObject ?: JsonObject(emptyMap())
            val clientName = request.headers["x-client-name"]?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) } ?: "MCP"
            if (!running.get()) {
                writeResponse(output, 503, "application/json", errorResponse(id, -32000, "MCP server stopped"))
                return@use
            }
            val responseBody = try {
                dispatch(id, method, params, clientName, request.sessionId)
            } catch (e: Exception) {
                errorResponse(id, -32603, "Internal error: ${e.message ?: "unknown"}")
            }
            val headers = mutableMapOf<String, String>()
            if (method == "initialize") headers["Mcp-Session-Id"] = request.sessionId ?: UUID.randomUUID().toString()
            writeResponse(output, 200, "application/json", responseBody, headers)
        }
    }

    private fun dispatch(
        id: JsonElement,
        method: String,
        params: JsonObject,
        clientName: String,
        sessionId: String?,
    ): String {
        return when (method) {
            "initialize" -> {
                val requested = params["protocolVersion"]?.jsonPrimitive?.contentOrNull
                val version = if (requested in SUPPORTED_VERSIONS) requested!! else "2025-03-26"
                val result = buildJsonObject {
                    put("protocolVersion", version)
                    putJsonObject("capabilities") {
                        putJsonObject("tools") { put("listChanged", false) }
                    }
                    putJsonObject("serverInfo") {
                        put("name", "droidcue")
                        put("version", "0.0.1")
                    }
                    put("instructions", "DroidCue controls this Android phone through task-level tools. Tasks are asynchronous: run_task returns a task_id, poll get_task, stop with stop_task. Confirmations must be completed by the user on the phone (buttons/voice) or the paired web console (text/voice); MCP cannot approve them. WeChat (com.tencent.mm) is hard-protected.")
                }
                successResponse(id, result)
            }
            "ping" -> successResponse(id, buildJsonObject { })
            "tools/list" -> successResponse(id, buildJsonObject {
                putJsonArray("tools") { tools().forEach { add(it) } }
            })
            "tools/call" -> handleToolCall(id, params, clientName)
            "resources/list" -> successResponse(id, buildJsonObject { put("resources", JsonArray(emptyList())) })
            "prompts/list" -> successResponse(id, buildJsonObject { put("prompts", JsonArray(emptyList())) })
            else -> errorResponse(id, -32601, "Method not found: $method")
        }
    }

    private fun tools(): List<JsonObject> = listOf(
        buildJsonObject {
            put("name", "run_task")
            put("description", "在手机上异步执行一个自然语言任务。返回 task_id，可用 get_task 查询进度/结果。设备忙时默认排队等待（on_busy=\"queue\"），也可 on_busy=\"reject\" 立即拒绝；排队上限在手机设置中配置。高风险确认可由用户在手机（按钮/语音）或已配对网页控制台（文字/语音）完成，MCP 无法代确认。")
            put("inputSchema", buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    put("instruction", buildJsonObject {
                        put("type", "string"); put("description", "自然语言任务目标")
                    })
                    put("context", buildJsonObject {
                        put("type", "string"); put("description", "可选附加上下文")
                    })
                    put("max_duration_ms", buildJsonObject {
                        put("type", "integer")
                        put("default", DEFAULT_MAX_DURATION_MS)
                        put("minimum", MIN_MAX_DURATION_MS)
                        put("maximum", MAX_MAX_DURATION_MS)
                    })
                    put("idempotency_key", buildJsonObject {
                        put("type", "string"); put("description", "24h 内相同 key 复用同一 task_id")
                    })
                    put("wait_seconds", buildJsonObject {
                        put("type", "integer"); put("default", 0); put("minimum", 0); put("maximum", 30)
                    })
                    put("on_busy", buildJsonObject {
                        put("type", "string")
                        put("description", "设备忙时：queue 排队等待（默认），reject 立即拒绝")
                        put("default", "queue")
                        putJsonArray("enum") {
                            add(JsonPrimitive("queue"))
                            add(JsonPrimitive("reject"))
                        }
                    })
                }
                putJsonArray("required") { add(JsonPrimitive("instruction")) }
                put("additionalProperties", false)
            })
        },
        buildJsonObject {
            put("name", "get_task")
            put("description", "查询任务状态与结果（含排队中 queued），支持最长 30 秒长轮询。省略 task_id 时查询当前或最近任务。")
            put("inputSchema", buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    put("task_id", buildJsonObject { put("type", "string") })
                    put("wait_seconds", buildJsonObject {
                        put("type", "integer"); put("default", 20); put("minimum", 0); put("maximum", 30)
                    })
                }
            })
        },
        buildJsonObject {
            put("name", "stop_task")
            put("description", "停止指定或当前任务，也可取消排队中的任务；1 秒内生效。")
            put("inputSchema", buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    put("task_id", buildJsonObject { put("type", "string") })
                }
            })
        },
        buildJsonObject {
            put("name", "send_instruction")
            put("description", "向当前运行中任务追加或修正指令。")
            put("inputSchema", buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    put("task_id", buildJsonObject { put("type", "string") })
                    put("text", buildJsonObject { put("type", "string") })
                }
                putJsonArray("required") { add(JsonPrimitive("text")) }
            })
        },
    )

    private fun handleToolCall(id: JsonElement, params: JsonObject, clientName: String): String {
        if (!running.get()) return errorResponse(id, -32000, "MCP server stopped")
        val name = when (val parsed = McpArguments.requiredString(params, "name")) {
            is McpArgResult.Ok -> parsed.value
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        val args = when (val parsed = McpArguments.argumentsObject(params)) {
            is McpArgResult.Ok -> parsed.value
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        return try {
            when (name) {
                "run_task" -> callRunTask(id, args, clientName)
                "get_task" -> callGetTask(id, args)
                "stop_task" -> callStopTask(id, args)
                "send_instruction" -> callSendInstruction(id, args)
                else -> errorResponse(id, -32602, "Unknown tool: $name")
            }
        } catch (e: IllegalArgumentException) {
            errorResponse(id, -32602, "Invalid params: ${e.message ?: "malformed arguments"}")
        }
    }

    private sealed class RunTaskOutcome {
        data class Submitted(val result: McpSubmitResult) : RunTaskOutcome()
        data class Reused(val taskId: String, val status: McpTaskStatus) : RunTaskOutcome()
        data class Unavailable(val taskId: String) : RunTaskOutcome()
    }

    private fun recoveryUnavailableResult(id: JsonElement, reason: String, now: Long): String =
        toolResult(
            id,
            buildJsonObject {
                put("task_id", JsonNull)
                put("status", "failed")
                put("progress", buildJsonObject {
                    put("step", 0)
                    put("last_action", "启动恢复未完成")
                    put("app", JsonNull)
                })
                putJsonObject("result") {
                    put("summary", "启动恢复未完成，任务状态暂不可用：$reason")
                    put("steps", 0)
                    put("elapsed_ms", 0L)
                    put("error_code", "startup_recovery_unavailable")
                    put("cancel_reason", JsonNull)
                }
                put("pending_user_action", JsonNull)
                put("called_at", now)
            },
        )

    /** M12-02: status lookups never let SQLite/alias exceptions escape as JSON-RPC -32603. */
    private fun safeStatusFor(taskId: String?): Result<McpTaskStatus?> =
        runCatching { taskEngine.statusFor(taskId) }

    private fun safePendingCompensationStatus(taskId: String?): McpTaskStatus? =
        taskId?.takeIf { it.isNotBlank() }?.let {
            runCatching { taskEngine.pendingCompensationStatusFor(it) }.getOrNull()
        }

    private fun safeCompensationPending(taskId: String?): Boolean =
        taskId?.takeIf { it.isNotBlank() }?.let {
            runCatching { taskEngine.isCompensationPendingFor(it) }.getOrDefault(false)
        } == true

    private fun safePendingCancelReason(taskId: String?): String? =
        taskId?.takeIf { it.isNotBlank() }?.let {
            runCatching { taskEngine.pendingCompensationCancelReasonFor(it) }.getOrNull()
        }

    /**
     * M12-02: unified unavailable fallback with the exact statusJson shape (progress object,
     * result.summary/steps/elapsed_ms/error_code/cancel_reason and optional compensation_pending).
     */
    private fun unavailableTaskStatus(
        taskId: String?,
        message: String,
        cancelReason: String?,
        compensationPending: Boolean,
        errorCode: String,
        status: String = "failed",
        lastAction: String,
        terminal: Boolean = false,
    ): McpTaskStatus = McpTaskStatus(
        taskId = taskId ?: "",
        status = status,
        instruction = "",
        progressStep = 0,
        lastAction = lastAction,
        app = null,
        summary = message,
        error = if (errorCode == "persistence_unavailable") "持久化不可用" else message,
        errorCode = errorCode,
        cancelReason = cancelReason,
        pendingUserActionType = null,
        pendingUserMessage = null,
        stepCount = 0,
        elapsedMs = 0L,
        createdAt = System.currentTimeMillis(),
        terminal = terminal,
        compensationPending = compensationPending,
    )

    private fun callRunTask(id: JsonElement, args: JsonObject, clientName: String): String {
        taskEngine.startupRecoveryUnavailable()?.let { reason ->
            return recoveryUnavailableResult(id, reason, System.currentTimeMillis())
        }
        val instruction = when (val parsed = McpArguments.requiredString(args, "instruction")) {
            is McpArgResult.Ok -> parsed.value.trim()
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        if (instruction.isBlank()) return errorResponse(id, -32602, "instruction is required")
        val onBusy = when (val parsed = McpArguments.optionalEnum(args, "on_busy", "queue", setOf("queue", "reject"))) {
            is McpArgResult.Ok -> parsed.value
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        val waitSeconds = when (val parsed = McpArguments.optionalInt(args, "wait_seconds", 0, 0..30)) {
            is McpArgResult.Ok -> parsed.value
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        val maxDurationMs = when (val parsed = McpArguments.optionalInt(
            args,
            "max_duration_ms",
            DEFAULT_MAX_DURATION_MS,
            MIN_MAX_DURATION_MS..MAX_MAX_DURATION_MS,
            strictRange = true,
        )) {
            is McpArgResult.Ok -> parsed.value.toLong()
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        val idemKey = when (val parsed = McpArguments.optionalString(args, "idempotency_key")) {
            is McpArgResult.Ok -> parsed.value?.trim()?.takeIf { it.isNotEmpty() }
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        val now = System.currentTimeMillis()
        val outcome = try {
            idempotency.runReserved(
                key = idemKey,
                submit = { preferredTaskId ->
                    RunTaskOutcome.Submitted(
                        taskEngine.submitMcp(
                            instruction,
                            clientName = clientName,
                            queueIfBusy = onBusy == "queue",
                            maxDurationMs = maxDurationMs,
                            idempotencyKey = idemKey,
                            preferredTaskId = preferredTaskId,
                        )
                    )
                },
                taskIdOf = { outcome ->
                    (outcome as? RunTaskOutcome.Submitted)?.result?.let { result ->
                        when (result) {
                            is McpSubmitResult.Started -> result.taskId
                            is McpSubmitResult.Queued -> result.taskId
                            is McpSubmitResult.Cancelled -> result.taskId
                            is McpSubmitResult.PersistenceUnavailable -> result.taskId
                            else -> null
                        }
                    }
                },
                findStatus = { taskId -> taskEngine.statusFor(taskId) },
                onReuse = { taskId, status -> RunTaskOutcome.Reused(taskId, status) },
                onUnavailable = { taskId -> RunTaskOutcome.Unavailable(taskId) },
            )
        } catch (e: McpIdempotencyPersistenceException) {
            // N3-H01/M-09: persistence failure before any side effect -> explicit failure, no submit.
            return toolResult(
                id,
                buildJsonObject {
                    put("task_id", JsonNull)
                    put("status", "failed")
                    put("progress", JsonNull)
                    putJsonObject("result") {
                        put("summary", "幂等记录持久化失败，未执行任务：${e.message ?: "未知错误"}")
                        put("error_code", "idempotency_persistence_failed")
                    }
                    put("pending_user_action", JsonNull)
                    put("called_at", now)
                },
            )
        }
        return when (outcome) {
            is RunTaskOutcome.Reused -> toolResult(id, statusJson(outcome.status))
            is RunTaskOutcome.Unavailable -> toolResult(
                id,
                buildJsonObject {
                    put("task_id", outcome.taskId)
                    put("status", "failed")
                    put("progress", JsonNull)
                    putJsonObject("result") {
                        put("summary", "相同 idempotency_key 的任务身份仍在有效期内，但当前状态已不可查询；为避免重复执行，本次未重新提交")
                        put("error_code", "idempotency_state_unavailable")
                    }
                    put("pending_user_action", JsonNull)
                    put("called_at", now)
                },
            )
            is RunTaskOutcome.Submitted -> when (val submitted = outcome.result) {
                is McpSubmitResult.Started -> {
                    val status = runBlocking {
                        if (waitSeconds > 0) taskEngine.awaitStatus(submitted.taskId, waitSeconds)
                        else taskEngine.statusFor(submitted.taskId)
                    } ?: return errorResponse(id, -32603, "Task started but status unavailable")
                    toolResult(id, statusJson(status))
                }
                is McpSubmitResult.Queued -> {
                    val status = runBlocking {
                        if (waitSeconds > 0) taskEngine.awaitStatus(submitted.taskId, waitSeconds)
                        else taskEngine.statusFor(submitted.taskId)
                    } ?: return errorResponse(id, -32603, "Task queued but status unavailable")
                    toolResult(id, statusJson(status))
                }
                is McpSubmitResult.Busy -> toolResult(
                    id,
                    buildJsonObject {
                        put("task_id", JsonNull)
                        put("status", "failed")
                        put("progress", JsonNull)
                        putJsonObject("result") {
                            val blocker = submitted.blockerId.takeIf { it.isNotBlank() && it != submitted.activeTaskId }
                                ?: submitted.activeTaskId
                            put("summary", "手机当前正忙或等待用户接管（$blocker），本次任务未排队")
                            put("error_code", "busy")
                        }
                        put("pending_user_action", JsonNull)
                        put("called_at", now)
                    },
                )
                is McpSubmitResult.QueueFull -> toolResult(
                    id,
                    buildJsonObject {
                        put("task_id", JsonNull)
                        put("status", "failed")
                        put("progress", JsonNull)
                        putJsonObject("result") {
                            put("summary", "排队已满（上限 ${submitted.limit} 个任务），本次任务未排队；请等待当前任务结束或调大 MCP 排队上限")
                            put("error_code", "queue_full")
                        }
                        put("pending_user_action", JsonNull)
                        put("called_at", now)
                    },
                )
                is McpSubmitResult.PersistenceUnavailable -> {
                    // M12-02/M10-03 residual: unify the first-submit compensation receipt with
                    // get_task/await/stop_task/statusFor (same field structure, real cancel_reason).
                    // Memory compensation lookup runs even when alias SQLite reads fail; statusFor
                    // is allowed to retry compensation and return null when cleanup completed.
                    val taskId = submitted.taskId?.takeIf { it.isNotBlank() }
                    val lookup = taskId?.let { safeStatusFor(it) }
                    val status = lookup?.getOrNull()
                        ?: safePendingCompensationStatus(taskId)
                    if (status != null) {
                        toolResult(id, statusJson(status))
                    } else {
                        val pending = safeCompensationPending(taskId)
                        val lookupFailed = lookup?.isFailure == true
                        val cancelReason = submitted.cancelReason ?: safePendingCancelReason(taskId)
                        val message = if (!pending && !lookupFailed) {
                            "任务未启动，持久化回滚已完成（${submitted.message}）"
                        } else {
                            submitted.message
                        }
                        val fallback = unavailableTaskStatus(
                            taskId = taskId ?: submitted.taskId,
                            message = message,
                            cancelReason = cancelReason,
                            compensationPending = pending,
                            errorCode = "persistence_unavailable",
                            status = "failed",
                            lastAction = when {
                                pending -> "补偿清理未完成"
                                lookupFailed -> "任务状态暂不可用"
                                else -> "已回滚/已完成"
                            },
                        )
                        toolResult(id, statusJson(fallback))
                    }
                }
                is McpSubmitResult.Cancelled -> {
                    // H8-02: explicit pre-start cancellation keeps the original external task id;
                    // the idempotency occupancy remains and retries/waiters observe the same state.
                    val status = runBlocking {
                        if (waitSeconds > 0) taskEngine.awaitStatus(submitted.taskId, waitSeconds)
                        else taskEngine.statusFor(submitted.taskId)
                    } ?: McpTaskStatus(
                        taskId = submitted.taskId,
                        status = "cancelled",
                        instruction = instruction,
                        progressStep = 0,
                        lastAction = submitted.message,
                        app = null,
                        summary = submitted.message,
                        error = null,
                        errorCode = null,
                        cancelReason = submitted.cancelReason,
                        pendingUserActionType = null,
                        pendingUserMessage = null,
                        stepCount = 0,
                        elapsedMs = 0L,
                        createdAt = now,
                        terminal = true,
                    )
                    toolResult(id, statusJson(status))
                }
                is McpSubmitResult.Error -> errorResponse(id, -32602, submitted.message)
            }
        }
    }

    private fun callGetTask(id: JsonElement, args: JsonObject): String {
        taskEngine.startupRecoveryUnavailable()?.let { reason ->
            return recoveryUnavailableResult(id, reason, System.currentTimeMillis())
        }
        val taskId = when (val parsed = McpArguments.optionalString(args, "task_id")) {
            is McpArgResult.Ok -> parsed.value?.takeIf { it.isNotBlank() }
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        val waitSeconds = when (val parsed = McpArguments.optionalInt(args, "wait_seconds", 20, 0..30)) {
            is McpArgResult.Ok -> parsed.value
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        val lookup = runCatching { runBlocking { taskEngine.awaitStatus(taskId, waitSeconds) } }
        val status = lookup.getOrNull() ?: safePendingCompensationStatus(taskId)
        if (status != null) return toolResult(id, statusJson(status))
        if (lookup.isFailure) {
            val pending = safeCompensationPending(taskId)
            val fallback = unavailableTaskStatus(
                taskId = taskId,
                message = "任务状态暂不可用：${lookup.exceptionOrNull()?.message ?: "未知错误"}",
                cancelReason = safePendingCancelReason(taskId),
                compensationPending = pending,
                errorCode = if (pending) "persistence_unavailable" else "status_unavailable",
                status = if (pending) "failed" else "unknown",
                lastAction = if (pending) "补偿清理未完成" else "任务状态暂不可用",
            )
            return toolResult(id, statusJson(fallback))
        }
        return errorResponse(id, -32602, "Unknown task_id: ${taskId ?: "(current)"}")
    }

    /** Test seam: exercises the real stop_task JSON receipt path without a network socket. */
    internal fun stopTaskForTest(taskId: String? = null): String {
        val args = buildJsonObject {
            if (taskId != null) put("task_id", taskId)
        }
        return callStopTask(JsonPrimitive("test"), args)
    }

    /** Test seam: exercises the real run_task/idempotency/submit receipt path. */
    internal fun runTaskForTest(args: JsonObject, clientName: String = "test"): String =
        callRunTask(JsonPrimitive("test"), args, clientName)

    /** Test seam: exercises the real get_task/await receipt path. */
    internal fun getTaskForTest(taskId: String? = null, waitSeconds: Int = 0): String {
        val args = buildJsonObject {
            if (taskId != null) put("task_id", taskId)
            put("wait_seconds", waitSeconds)
        }
        return callGetTask(JsonPrimitive("test"), args)
    }

    private fun callStopTask(id: JsonElement, args: JsonObject): String {
        val taskId = when (val parsed = McpArguments.optionalString(args, "task_id")) {
            is McpArgResult.Ok -> parsed.value?.takeIf { it.isNotBlank() }
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        // M18-02: before any potentially blocking recovery/compensation retry, read a lock-free
        // failed/in-progress snapshot for the frozen target and return its receipt directly.
        taskEngine.inProgressStopStatusFor(taskId)?.let { fast ->
            return toolResult(
                id,
                buildJsonObject {
                    put("ok", false)
                    put("cancel_accepted", false)
                    put("terminal", fast.terminal)
                    statusJson(fast).forEach { (key, value) -> put(key, value) }
                },
            )
        }
        taskEngine.startupRecoveryUnavailable()?.let { reason ->
            return recoveryUnavailableResult(id, reason, System.currentTimeMillis())
        }
        val beforeLookup = safeStatusFor(taskId)
        val before = beforeLookup.getOrNull() ?: safePendingCompensationStatus(taskId)
        if (before == null) {
            if (beforeLookup.isFailure) {
                val pending = safeCompensationPending(taskId)
                val fallback = unavailableTaskStatus(
                    taskId = taskId,
                    message = "任务状态暂不可用：${beforeLookup.exceptionOrNull()?.message ?: "未知错误"}",
                    cancelReason = safePendingCancelReason(taskId),
                    compensationPending = pending,
                    errorCode = if (pending) "persistence_unavailable" else "status_unavailable",
                    status = if (pending) "failed" else "unknown",
                    lastAction = if (pending) "补偿清理未完成" else "任务状态暂不可用",
                )
                return toolResult(
                    id,
                    buildJsonObject {
                        put("ok", false)
                        put("cancel_accepted", false)
                        put("terminal", false)
                        statusJson(fallback).forEach { (key, value) -> put(key, value) }
                    },
                )
            }
            return errorResponse(id, -32602, "Unknown task_id: ${taskId ?: "(current)"}")
        }
        // Bind cancellation to the exact instance resolved before the call so an automatic task
        // switch between lookup and cancel can never cancel the wrong newer task.
        val cancelReceipt = taskEngine.cancelTaskByIdWithReceipt(before.taskId, "mcp_stop")
        val accepted = cancelReceipt.accepted
        val afterLookup = safeStatusFor(before.taskId)
        val after = afterLookup.getOrNull()
            ?: safePendingCompensationStatus(before.taskId)
        val pendingAfter = safeCompensationPending(before.taskId)
        val effectiveAfter = after ?: unavailableTaskStatus(
            taskId = before.taskId,
            message = before.summary ?: before.error ?: "任务状态暂不可用",
            cancelReason = safePendingCancelReason(before.taskId) ?: before.cancelReason,
            compensationPending = pendingAfter,
            errorCode = if (pendingAfter) "persistence_unavailable" else "status_unavailable",
            status = if (pendingAfter) "failed" else "unknown",
            lastAction = if (pendingAfter) "补偿清理未完成" else "任务状态暂不可用",
            terminal = before.terminal,
        )
        // N3-M02: distinguish "cancel request accepted" from "reached terminal cancelled state".
        // Report the actually observed state instead of echoing ok as status=cancelled.
        // M10-03/M12-02 residual: stop_task shares the full status/compensation receipt shape with
        // get_task/await/run_task (progress/result/error_code/summary/compensation_pending/cancel_reason).
        val result = buildJsonObject {
            put("ok", accepted)
            put("cancel_accepted", accepted)
            put("terminal", effectiveAfter.terminal)
            statusJson(effectiveAfter).forEach { (key, value) -> put(key, value) }
        }
        return toolResult(id, result)
    }

    private fun callSendInstruction(id: JsonElement, args: JsonObject): String {
        taskEngine.startupRecoveryUnavailable()?.let { reason ->
            return recoveryUnavailableResult(id, reason, System.currentTimeMillis())
        }
        val text = when (val parsed = McpArguments.requiredString(args, "text")) {
            is McpArgResult.Ok -> parsed.value.trim()
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        if (text.isBlank()) return errorResponse(id, -32602, "text is required")
        val taskId = when (val parsed = McpArguments.optionalString(args, "task_id")) {
            is McpArgResult.Ok -> parsed.value?.takeIf { it.isNotBlank() }
            is McpArgResult.Error -> return errorResponse(id, -32602, parsed.message)
        }
        val accepted = taskEngine.appendInstruction(taskId, text)
        return toolResult(id, buildJsonObject {
            put("ok", accepted)
            put("accepted", accepted)
            if (!accepted) put("message", "任务已结束或不可追加")
        })
    }

    private fun statusJson(status: McpTaskStatus): JsonObject = buildJsonObject {
        put("task_id", status.taskId)
        put("status", status.status)
        putJsonObject("progress") {
            put("step", status.progressStep)
            put("last_action", status.lastAction)
            put("app", status.app)
        }
        if (status.summary != null || status.error != null || status.errorCode != null ||
            status.compensationPending
        ) {
            putJsonObject("result") {
                put("summary", status.summary ?: status.error ?: "")
                put("steps", status.stepCount)
                put("elapsed_ms", status.elapsedMs)
                put("error_code", status.errorCode)
                put("cancel_reason", status.cancelReason)
                if (status.compensationPending) put("compensation_pending", true)
            }
        } else {
            put("result", JsonNull)
        }
        if (status.pendingUserActionType != null) {
            putJsonObject("pending_user_action") {
                put("type", status.pendingUserActionType)
                put("message", status.pendingUserMessage ?: "请在手机上处理")
            }
        } else {
            val awaiting = pendingConfirmationFor(status)
            if (awaiting != null) {
                putJsonObject("pending_user_action") {
                    put("type", "confirmation")
                    put("message", "等待你确认：${awaiting.action}")
                }
            } else {
                put("pending_user_action", JsonNull)
            }
        }
        put("called_at", System.currentTimeMillis())
    }

    /**
     * Active confirmation wait (phone/web only) for this exact running task. Terminal needs_user
     * states carry their own pending_user_action; this covers the in-flight block so an MCP host
     * can tell the task is waiting on the user instead of parsing progress text.
     */
    private fun pendingConfirmationFor(status: McpTaskStatus): ConfirmationRequest? {
        if (status.terminal) return null
        val pending = runCatching { taskEngine.confirmationManager.pending.value }.getOrNull() ?: return null
        return pending.takeIf { it.taskId.isNotBlank() && it.taskId == status.taskId }
    }

    private fun toolResult(id: JsonElement, structured: JsonObject): String {
        val text = json.encodeToString(JsonObject.serializer(), structured)
        val result = buildJsonObject {
            putJsonArray("content") {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", text)
                })
            }
            put("structuredContent", structured)
            put("isError", false)
        }
        return successResponse(id, result)
    }

    private fun successResponse(id: JsonElement, result: JsonElement): String =
        json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        })

    private fun errorResponse(id: JsonElement, code: Int, message: String): String =
        json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        })

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
        val sessionId: String?,
    )

    private fun readRequest(input: InputStream): HttpRequest? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(" ")
        if (parts.size < 2) return null
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 1_000_000) ?: 0
        val body = if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            readChunked(input)
        } else if (length > 0) {
            val bytes = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(bytes, read, length - read)
                if (n < 0) break
                read += n
            }
            bytes.copyOf(read)
        } else {
            ByteArray(0)
        }
        return HttpRequest(
            method = parts[0].uppercase(),
            path = parts[1],
            headers = headers,
            body = body,
            sessionId = headers["mcp-session-id"],
        )
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (out.size() == 0) return null
                break
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                return if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) String(bytes, 0, bytes.size - 1, Charsets.UTF_8)
                else String(bytes, Charsets.UTF_8)
            }
            out.write(b)
            prev = b
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input) ?: break
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size == 0) {
                readLine(input)
                break
            }
            val buf = ByteArray(size)
            var read = 0
            while (read < size) {
                val n = input.read(buf, read, size - read)
                if (n < 0) break
                read += n
            }
            out.write(buf, 0, read)
            readLine(input) // trailing CRLF
            if (out.size() > 1_000_000) break
        }
        return out.toByteArray()
    }

    private fun writeResponse(
        output: OutputStream,
        status: Int,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
            append("\r\n")
        }
        runCatching {
            output.write(head.toByteArray(Charsets.UTF_8))
            if (bytes.isNotEmpty()) output.write(bytes)
            output.flush()
        }
    }

    companion object {
        private val SUPPORTED_VERSIONS = setOf("2025-03-26", "2025-06-18", "2024-11-05")
        const val DEFAULT_MAX_DURATION_MS = McpTaskLimits.DEFAULT_MAX_DURATION_MS.toInt()
        const val MIN_MAX_DURATION_MS = McpTaskLimits.MIN_MAX_DURATION_MS.toInt()
        const val MAX_MAX_DURATION_MS = McpTaskLimits.MAX_MAX_DURATION_MS.toInt()
    }
}
