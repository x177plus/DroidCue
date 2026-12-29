package dev.droidcue.app.provider

import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.agent.OverlayControlPolicy
import dev.droidcue.app.agent.RepeatPolicy
import dev.droidcue.app.agent.RouteBudgetPolicy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * Shared schema validator for model tool arguments (used by SSE providers and Gemini Live).
 *
 * Validation produces a normalized typed [JsonObject] that executors consume directly: numeric
 * equivalents such as `3.0` for an integer property become `3`, booleans/numbers are normalized,
 * `snapshotId` is always type-checked as a non-empty string (never skipped), and `tap` must carry
 * either a valid element id or a complete coordinate pair.
 */
object ToolArgumentValidator {
    const val SNAPSHOT_ID = "snapshotId"

    sealed interface Result {
        data class Valid(val args: JsonObject) : Result
        data class Invalid(val error: String) : Result
    }

    fun validate(
        toolName: String,
        tools: List<ToolSpec>,
        args: JsonObject,
        allowMissingSnapshotId: Boolean = false,
    ): String? {
        val tool = tools.firstOrNull { it.name == toolName } ?: return "未知工具：$toolName"
        return validateSpec(tool, args, allowMissingSnapshotId)
    }

    fun validateSpec(
        tool: ToolSpec,
        args: JsonObject,
        allowMissingSnapshotId: Boolean = false,
    ): String? = when (val result = validateAndNormalizeSpec(tool, args, allowMissingSnapshotId)) {
        is Result.Valid -> null
        is Result.Invalid -> result.error
    }

    fun validateAndNormalize(
        toolName: String,
        tools: List<ToolSpec>,
        args: JsonObject,
        allowMissingSnapshotId: Boolean = false,
    ): Result {
        val tool = tools.firstOrNull { it.name == toolName }
            ?: return Result.Invalid("未知工具：$toolName")
        return validateAndNormalizeSpec(tool, args, allowMissingSnapshotId)
    }

    fun validateAndNormalizeSpec(
        tool: ToolSpec,
        args: JsonObject,
        allowMissingSnapshotId: Boolean = false,
    ): Result {
        val schema = tool.parameters
        val properties = schema["properties"]?.jsonObject ?: return Result.Valid(args)
        val required = schema["required"]?.jsonArray
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?: emptyList()
        for (field in required) {
            if (field == SNAPSHOT_ID && allowMissingSnapshotId) continue
            val value = args[field]
            if (value == null || value is JsonNull) return Result.Invalid("缺少必填参数：$field")
        }
        val additionalAllowed = (schema["additionalProperties"] as? JsonPrimitive)?.booleanOrNull != false
        val normalized = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        for ((key, value) in args) {
            val prop = properties[key]?.jsonObject
            if (prop == null) {
                // The system prompt tells the model to always pass the current snapshotId. Tools
                // that do not declare it (launch_app/open_url/finish/wait) ignore the stray field
                // consistently instead of failing strict additionalProperties validation.
                if (key == SNAPSHOT_ID && SNAPSHOT_ID !in properties) continue
                if (!additionalAllowed) return Result.Invalid("未知参数：$key")
                normalized[key] = value
                continue
            }
            // Explicit null is not a valid value for any typed property (distinguish missing from null).
            if (value is JsonNull) return Result.Invalid("参数 $key 不能为空值")
            val type = (prop["type"] as? JsonPrimitive)?.contentOrNull
            if (type == "array") {
                val array = value as? JsonArray ?: return Result.Invalid("参数 $key 应为数组")
                val itemType = ((prop["items"] as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull
                val items = array.map { element ->
                    if (element is JsonNull) return Result.Invalid("参数 $key 的元素不能为空值")
                    val primitive = element as? JsonPrimitive ?: return Result.Invalid("参数 $key 的元素类型不正确")
                    if (itemType == "string" && !primitive.isString) {
                        return Result.Invalid("参数 $key 的元素应为字符串")
                    }
                    primitive
                }
                normalized[key] = JsonArray(items)
                continue
            }
            val primitive = value as? JsonPrimitive ?: return Result.Invalid("参数 $key 类型不正确")
            val converted: JsonPrimitive = when (type) {
                "string" -> {
                    if (!primitive.isString) return Result.Invalid("参数 $key 应为字符串")
                    val text = primitive.contentOrNull.orEmpty()
                    if (key == SNAPSHOT_ID && text.isBlank()) {
                        return Result.Invalid("参数 $key 不能为空字符串")
                    }
                    val allowed = prop["enum"]?.jsonArray
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    if (allowed != null && text !in allowed) {
                        return Result.Invalid("参数 $key 不在允许范围")
                    }
                    JsonPrimitive(text)
                }
                "integer" -> {
                    if (primitive.isString) return Result.Invalid("参数 $key 应为整数")
                    val int = parseIntegral(primitive.contentOrNull)
                        ?: return Result.Invalid("参数 $key 应为整数")
                    JsonPrimitive(int)
                }
                "number" -> {
                    if (primitive.isString) return Result.Invalid("参数 $key 应为数字")
                    val full = primitive.contentOrNull?.toDoubleOrNull()
                    if (full == null || full.isNaN() || full.isInfinite()) {
                        return Result.Invalid("参数 $key 应为数字")
                    }
                    JsonPrimitive(full)
                }
                "boolean" -> {
                    if (primitive.isString) return Result.Invalid("参数 $key 应为布尔值")
                    val bool = primitive.booleanOrNull ?: return Result.Invalid("参数 $key 应为布尔值")
                    JsonPrimitive(bool)
                }
                else -> primitive
            }
            normalized[key] = converted
        }
        val normalizedObject = JsonObject(normalized)
        // Repair `type` specs omit the required text because the host injects the original step
        // text (H4); only enforce non-blank type text when the schema itself requires it.
        val requireTypeText = tool.name != "type" || "text" in required
        semanticError(tool.name, normalizedObject, requireTypeText)?.let { return Result.Invalid(it) }
        return Result.Valid(normalizedObject)
    }

    /** Semantic checks that are not expressible in the flat schema. */
    fun semanticError(
        toolName: String,
        args: JsonObject,
        requireTypeText: Boolean = true,
    ): String? = when (toolName) {
        "tap" -> {
            val elementId = (args["elementId"] as? JsonPrimitive)
                ?.takeIf { !it.isString }?.contentOrNull?.toIntOrNull()
            val rawX = args["x"] as? JsonPrimitive
            val rawY = args["y"] as? JsonPrimitive
            val x = rawX?.takeIf { !it.isString }?.contentOrNull?.toDoubleOrNull()
            val y = rawY?.takeIf { !it.isString }?.contentOrNull?.toDoubleOrNull()
            when {
                elementId != null -> {
                    // If coordinates are supplied alongside an element id they must still be valid
                    // (never silently accept an out-of-range/incomplete pair).
                    if (rawX != null || rawY != null) coordinateError("tap", x, y) else null
                }
                x == null || y == null -> "tap 需要有效的 elementId 或完整的 x/y 坐标"
                else -> coordinateError("tap", x, y)
            }
        }
        "swipe" -> {
            val x1 = numberOf(args["x1"])
            val y1 = numberOf(args["y1"])
            val x2 = numberOf(args["x2"])
            val y2 = numberOf(args["y2"])
            if (x1 == null || y1 == null || x2 == null || y2 == null) {
                "swipe 需要完整的 x1/y1/x2/y2 坐标"
            } else {
                coordinateError("swipe", x1, y1) ?: coordinateError("swipe", x2, y2)
            }
        }
        "type" -> {
            val text = (args["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (requireTypeText && text.isBlank()) {
                "type 的 text 不能为空或空白（会清空输入框）；清空请改用 clear_text"
            } else {
                null
            }
        }
        "repeat" -> RepeatPolicy.semanticError(args)
        "wait" -> dev.droidcue.app.agent.WaitPolicy.semanticError(args)
        "launch_app" -> LaunchAppPolicy.semanticError(args)
        OverlayControlPolicy.TOOL_NAME -> OverlayControlPolicy.semanticError(args)
        RouteBudgetPolicy.PLAN_TOOL -> RouteBudgetPolicy.planError(args)
        RouteBudgetPolicy.NEXT_TOOL -> RouteBudgetPolicy.nextRouteError(args)
        else -> null
    }

    private fun numberOf(element: kotlinx.serialization.json.JsonElement?): Double? =
        (element as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toDoubleOrNull()

    private fun coordinateError(tool: String, x: Double?, y: Double?): String? {
        if (x == null || y == null) return "$tool 坐标不完整"
        if (!x.isFinite() || !y.isFinite()) return "$tool 坐标必须是有限数字"
        if (x !in 0.0..1000.0 || y !in 0.0..1000.0) return "$tool 坐标需在 0-1000 范围内"
        return null
    }

    /** Accepts JSON numbers like 3 and 3.0 as integers; rejects fractional values. */
    private fun parseIntegral(raw: String?): Int? {
        if (raw == null) return null
        raw.toIntOrNull()?.let { return it }
        val double = raw.toDoubleOrNull() ?: return null
        if (!double.isFinite() || double != kotlin.math.floor(double)) return null
        if (double < Int.MIN_VALUE || double > Int.MAX_VALUE) return null
        return double.toInt()
    }
}
