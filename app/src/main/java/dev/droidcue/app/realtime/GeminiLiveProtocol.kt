package dev.droidcue.app.realtime

import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.provider.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64

sealed class GeminiLiveServerEvent {
    data object SetupComplete : GeminiLiveServerEvent()

    data class ServerContent(
        val audioPcm: List<ByteArray> = emptyList(),
        val text: String? = null,
        val inputTranscription: String? = null,
        val inputTranscriptionFinished: Boolean = false,
        val outputTranscription: String? = null,
        val outputTranscriptionFinished: Boolean = false,
        val interrupted: Boolean = false,
        val turnComplete: Boolean = false,
        val generationComplete: Boolean = false,
        val turnCompleteReason: String? = null,
    ) : GeminiLiveServerEvent()

    data class ToolCall(val calls: List<RealtimeToolCall>) : GeminiLiveServerEvent()
    data class ToolCallCancellation(val ids: List<String>) : GeminiLiveServerEvent()
    data class GoAway(val timeLeft: String?) : GeminiLiveServerEvent()
    data class ServerError(val message: String) : GeminiLiveServerEvent()
    data class Malformed(val message: String) : GeminiLiveServerEvent()
    data object Other : GeminiLiveServerEvent()
}

/**
 * Wire protocol codec for Gemini Live `BidiGenerateContent` over raw WebSocket.
 * Follows the current official developer API docs:
 * - endpoint: wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=...
 * - setup (first frame, wait for setupComplete before any input)
 * - realtimeInput.audio ({mimeType:"audio/pcm;rate=16000", data}), realtimeInput.video ({mimeType:"image/jpeg", data}),
 *   realtimeInput.text (the older mediaChunks field is deprecated by the official docs and not sent)
 * - toolResponse.functionResponses with structured {status, retryable, message}
 * - serverContent (modelTurn audio/text, input/outputTranscription, interrupted, turnComplete)
 */
object GeminiLiveProtocol {
    const val DEFAULT_ENDPOINT: String =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    /**
     * No default Live model is hard-coded: official Gemini Live model names change and could not be
     * verified online here. The user must configure an explicit model name in Settings.
     */
    const val DEFAULT_MODEL: String = ""
    const val DEFAULT_VOICE: String = "Zephyr"
    const val MODALITY_AUDIO: String = "AUDIO"
    const val MODALITY_TEXT: String = "TEXT"
    const val INPUT_AUDIO_MIME: String = "audio/pcm;rate=16000"
    const val OUTPUT_AUDIO_MIME: String = "audio/pcm;rate=24000"
    const val IMAGE_MIME: String = "image/jpeg"
    /** Resource budgets: reject oversized single tool args, batches, cancellations and audio chunks. */
    const val MAX_TOOL_CALLS_PER_BATCH: Int = 16
    const val MAX_CANCEL_IDS: Int = 128
    const val MAX_TOOL_ARGS_CHARS: Int = 64 * 1024
    const val MAX_TOOL_BATCH_CHARS: Int = 256 * 1024
    const val MAX_TOOL_ID_CHARS: Int = 128
    const val MAX_TOOL_NAME_CHARS: Int = 64
    const val MAX_CANCEL_ID_CHARS: Int = 128
    const val MAX_AUDIO_CHUNK_BYTES: Int = 32 * 1024
    const val MAX_AUDIO_BYTES_PER_MESSAGE: Int = 256 * 1024

    private val JSON = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    private val EXCLUSIVE_EVENTS = listOf(
        "setupComplete", "serverContent", "toolCall", "toolCallCancellation", "goAway", "error",
    )

    fun websocketUrl(endpoint: String, apiKey: String): String {
        val base = endpoint.trim().ifBlank { DEFAULT_ENDPOINT }
        if (base.contains("key=", ignoreCase = true)) return base
        val separator = if (base.contains("?")) "&" else "?"
        val encodedKey = URLEncoder.encode(apiKey, StandardCharsets.UTF_8.name())
        return "$base$separator" + "key=$encodedKey"
    }

    /** Validates an explicitly configured Live model name; returns an error message or null. */
    fun validateModelName(model: String): String? {
        val trimmed = model.trim()
        if (trimmed.isEmpty()) {
            return "未配置 Live 模型名。请在「设置 → 实时会话（Live）」填写 Google 官方 Gemini Live 模型名（以官方文档为准，本版本未联网预置默认模型）。"
        }
        val bare = trimmed.removePrefix("models/")
        if (bare.isBlank() || !bare.matches(Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$"))) {
            return "Live 模型名格式不正确：只允许字母、数字、点、下划线和短横线（例如官方 models/ 后的模型标识）"
        }
        return null
    }

    fun modelResource(model: String): String {
        val trimmed = model.trim()
        return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
    }

    fun setupMessage(
        config: RealtimeSessionConfig,
        tools: List<ToolSpec> = AgentTools.specs,
    ): JsonObject {
        val modality = config.responseModality
            .takeIf { it.equals(MODALITY_TEXT, ignoreCase = true) || it.equals(MODALITY_AUDIO, ignoreCase = true) }
            ?.uppercase()
            ?: MODALITY_AUDIO
        return buildJsonObject {
        putJsonObject("setup") {
            put("model", modelResource(config.model))
            putJsonObject("generationConfig") {
                put("responseModalities", buildJsonArray { add(JsonPrimitive(modality)) })
                if (modality == MODALITY_AUDIO) {
                    putJsonObject("speechConfig") {
                        putJsonObject("voiceConfig") {
                            putJsonObject("prebuiltVoiceConfig") {
                                put("voiceName", config.voiceName.trim().ifBlank { DEFAULT_VOICE })
                            }
                        }
                    }
                }
            }
            if (config.systemInstruction.isNotBlank()) {
                putJsonObject("systemInstruction") {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", config.systemInstruction) })
                    })
                }
            }
            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    add(buildJsonObject {
                        put("functionDeclarations", LiveToolSchema.functionDeclarations(tools))
                    })
                })
            }
            putJsonObject("inputAudioTranscription") { }
            if (modality == MODALITY_AUDIO) {
                putJsonObject("outputAudioTranscription") { }
            }
        }
        }
    }

    fun audioInputMessage(pcm16: ByteArray): JsonObject = buildJsonObject {
        putJsonObject("realtimeInput") {
            putJsonObject("audio") {
                put("mimeType", INPUT_AUDIO_MIME)
                put("data", Base64.getEncoder().encodeToString(pcm16))
            }
        }
    }

    fun videoFrameMessage(jpegBase64: String): JsonObject = buildJsonObject {
        putJsonObject("realtimeInput") {
            putJsonObject("video") {
                put("mimeType", IMAGE_MIME)
                put("data", jpegBase64)
            }
        }
    }

    fun textInputMessage(text: String): JsonObject = buildJsonObject {
        putJsonObject("realtimeInput") { put("text", text) }
    }

    fun toolResponseMessage(functionResponses: List<JsonObject>): JsonObject = buildJsonObject {
        putJsonObject("toolResponse") {
            put("functionResponses", JsonArray(functionResponses))
        }
    }

    fun parseServerMessage(raw: String): GeminiLiveServerEvent {
        val obj = runCatching { JSON.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return GeminiLiveServerEvent.Malformed("不是有效的 JSON 对象")
        // Top-level event keys are mutually exclusive: a handshake message carrying setupComplete
        // together with any other event/error is semantically contradictory and must be rejected.
        val presentEvents = EXCLUSIVE_EVENTS.filter { obj.containsKey(it) && obj[it] !is kotlinx.serialization.json.JsonNull }
        if (presentEvents.size > 1) {
            return GeminiLiveServerEvent.Malformed("服务端消息包含多个互斥事件")
        }
        if (obj.containsKey("setupComplete")) {
            val setup = obj["setupComplete"]
            return if (setup is JsonObject) GeminiLiveServerEvent.SetupComplete
            else GeminiLiveServerEvent.Malformed("setupComplete 不是对象")
        }
        obj["serverContent"]?.let { element ->
            val content = element as? JsonObject
                ?: return GeminiLiveServerEvent.Malformed("serverContent 不是对象")
            return parseServerContent(content)
        }
        obj["toolCall"]?.let { element ->
            val toolCall = element as? JsonObject
                ?: return GeminiLiveServerEvent.Malformed("toolCall 不是对象")
            val rawCalls = toolCall.array("functionCalls")
                ?: return GeminiLiveServerEvent.Other
            if (rawCalls.isEmpty()) return GeminiLiveServerEvent.Other
            if (rawCalls.size > MAX_TOOL_CALLS_PER_BATCH) {
                return GeminiLiveServerEvent.Malformed("toolCall 单批调用数量超过限制")
            }
            val seen = HashSet<String>()
            var oversizedArgs = false
            var invalidIdentifier = false
            var invalidStructure = false
            var duplicateId = false
            var totalChars = 0
            val calls = rawCalls.mapNotNull { item ->
                val fc = item as? JsonObject ?: run {
                    invalidStructure = true
                    return@mapNotNull null
                }
                val id = fc.string("id")?.takeIf { it.isNotBlank() } ?: run {
                    invalidStructure = true
                    return@mapNotNull null
                }
                val name = fc.string("name")?.takeIf { it.isNotBlank() } ?: run {
                    invalidStructure = true
                    return@mapNotNull null
                }
                if (id.toByteArray(Charsets.UTF_8).size > MAX_TOOL_ID_CHARS ||
                    name.length > MAX_TOOL_NAME_CHARS
                ) {
                    invalidIdentifier = true
                    return@mapNotNull null
                }
                if (!seen.add(id)) {
                    // M6: duplicate ids in one batch are rejected as a malformed batch (never
                    // silently skipped before later items are validated).
                    duplicateId = true
                    return@mapNotNull null
                }
                val rawArgs = fc["args"]
                if (rawArgs != null && rawArgs !is JsonObject && rawArgs !is kotlinx.serialization.json.JsonNull) {
                    invalidStructure = true
                    return@mapNotNull null
                }
                val args = rawArgs as? JsonObject ?: JsonObject(emptyMap())
                val argsChars = args.toString().length
                if (argsChars > MAX_TOOL_ARGS_CHARS) {
                    oversizedArgs = true
                    return@mapNotNull null
                }
                totalChars += id.length + name.length + argsChars
                if (totalChars > MAX_TOOL_BATCH_CHARS) {
                    oversizedArgs = true
                    return@mapNotNull null
                }
                RealtimeToolCall(id = id, name = name, arguments = args)
            }
            if (invalidIdentifier) {
                return GeminiLiveServerEvent.Malformed("toolCall 的 id/name 超过大小限制")
            }
            // M29: a partially invalid batch fails explicitly instead of silently dropping calls.
            if (oversizedArgs) {
                return GeminiLiveServerEvent.Malformed("toolCall 参数超过大小限制")
            }
            if (duplicateId) {
                return GeminiLiveServerEvent.Malformed("toolCall 包含重复的调用 id")
            }
            if (invalidStructure) {
                return GeminiLiveServerEvent.Malformed("toolCall 包含无效结构或缺少 id/name")
            }
            return if (calls.isEmpty()) GeminiLiveServerEvent.Malformed("toolCall 缺少有效的函数调用 id/name")
            else GeminiLiveServerEvent.ToolCall(calls)
        }
        obj["toolCallCancellation"]?.let { element ->
            val cancellation = element as? JsonObject
                ?: return GeminiLiveServerEvent.Malformed("toolCallCancellation 不是对象")
            val rawIds = cancellation.array("ids") ?: return GeminiLiveServerEvent.ToolCallCancellation(emptyList())
            if (rawIds.size > MAX_CANCEL_IDS) {
                return GeminiLiveServerEvent.Malformed("toolCallCancellation 数量超过限制")
            }
            val ids = rawIds.mapNotNull { element ->
                val id = (element as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                    ?.takeIf { value -> value.isNotBlank() && value.toByteArray(Charsets.UTF_8).size <= MAX_CANCEL_ID_CHARS }
                id
            }
            // M6: any invalid/oversized cancel id rejects the whole cancellation batch instead of
            // silently filtering it (protocol semantics are all-or-nothing).
            if (ids.size != rawIds.size) {
                return GeminiLiveServerEvent.Malformed("toolCallCancellation 包含无效或超长的调用 id")
            }
            return GeminiLiveServerEvent.ToolCallCancellation(ids)
        }
        obj["goAway"]?.let { element ->
            val goAway = element as? JsonObject
                ?: return GeminiLiveServerEvent.Malformed("goAway 不是对象")
            return GeminiLiveServerEvent.GoAway(goAway.string("timeLeft"))
        }
        obj["error"]?.let { element ->
            val message = when (element) {
                is JsonObject -> element.string("message") ?: element.toString()
                is JsonPrimitive -> element.contentOrNull ?: "服务端返回错误"
                else -> element.toString()
            }
            return GeminiLiveServerEvent.ServerError(message)
        }
        return GeminiLiveServerEvent.Other
    }

    private fun parseServerContent(content: JsonObject): GeminiLiveServerEvent.ServerContent {
        val audio = mutableListOf<ByteArray>()
        val text = StringBuilder()
        var totalAudioBytes = 0
        content.objectOrNull("modelTurn")?.array("parts")?.forEach { element ->
            val part = element as? JsonObject ?: return@forEach
            if (part.boolean("thought") == true) return@forEach
            part.string("text")?.let { text.append(it) }
            part.objectOrNull("inlineData")?.let { blob ->
                val mime = blob.string("mimeType").orEmpty()
                val data = blob.string("data") ?: return@let
                if (mime.isEmpty() || mime.startsWith("audio/", ignoreCase = true)) {
                    // M6: account for Base64 '=' padding when estimating decoded bytes, then verify
                    // the real decoded size as well (32 KiB PCM encodes to 43,692 chars).
                    if (data.length % 4 != 0) return@let
                    val padding = data.takeLast(2).count { it == '=' }
                    val decodedEstimate = (data.length / 4) * 3 - padding
                    if (decodedEstimate < 0 || decodedEstimate > MAX_AUDIO_CHUNK_BYTES) return@let
                    if (totalAudioBytes + decodedEstimate > MAX_AUDIO_BYTES_PER_MESSAGE) return@let
                    runCatching { Base64.getDecoder().decode(data) }.getOrNull()?.let {
                        if (it.size > MAX_AUDIO_CHUNK_BYTES) return@let
                        if (totalAudioBytes + it.size > MAX_AUDIO_BYTES_PER_MESSAGE) return@let
                        totalAudioBytes += it.size
                        audio += it
                    }
                }
            }
        }
        val inputTranscription = content.objectOrNull("inputTranscription")
        val outputTranscription = content.objectOrNull("outputTranscription")
        return GeminiLiveServerEvent.ServerContent(
            audioPcm = audio,
            text = text.toString().takeIf { it.isNotEmpty() },
            inputTranscription = inputTranscription?.string("text"),
            inputTranscriptionFinished = inputTranscription?.boolean("finished") == true,
            outputTranscription = outputTranscription?.string("text"),
            outputTranscriptionFinished = outputTranscription?.boolean("finished") == true,
            interrupted = content.boolean("interrupted") == true,
            turnComplete = content.boolean("turnComplete") == true,
            generationComplete = content.boolean("generationComplete") == true,
            turnCompleteReason = content.string("turnCompleteReason")?.takeIf { it.isNotBlank() },
        )
    }

    private fun JsonObject.objectOrNull(name: String): JsonObject? = this[name] as? JsonObject
    private fun JsonObject.array(name: String): JsonArray? = this[name] as? JsonArray
    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.boolean(name: String): Boolean? =
        (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
}
