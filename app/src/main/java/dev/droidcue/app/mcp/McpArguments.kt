package dev.droidcue.app.mcp

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal sealed interface McpArgResult<out T> {
    data class Ok<T>(val value: T) : McpArgResult<T>
    data class Error(val message: String) : McpArgResult<Nothing>
}

/**
 * Strict JSON-RPC argument parsing shared by the MCP tool handlers: missing fields fall back to
 * their documented defaults, while explicit wrong JSON types (null/object/array/number-vs-string)
 * yield a -32602-able error instead of silently defaulting or crashing into -32603.
 */
internal object McpArguments {
    fun argumentsObject(params: JsonObject): McpArgResult<JsonObject> {
        if (!params.containsKey("arguments")) return McpArgResult.Ok(JsonObject(emptyMap()))
        val raw = params["arguments"]
        return if (raw is JsonObject) McpArgResult.Ok(raw)
        else McpArgResult.Error("arguments must be an object")
    }

    fun requiredString(args: JsonObject, name: String): McpArgResult<String> {
        val raw = args[name]
        if (raw == null || raw is JsonNull) return McpArgResult.Error("$name is required")
        if (raw !is JsonPrimitive || !raw.isString) {
            return McpArgResult.Error("$name must be a string")
        }
        return McpArgResult.Ok(raw.content)
    }

    fun optionalString(args: JsonObject, name: String): McpArgResult<String?> {
        if (!args.containsKey(name)) return McpArgResult.Ok(null)
        val raw = args[name]
        if (raw !is JsonPrimitive || !raw.isString) {
            return McpArgResult.Error("$name must be a string")
        }
        return McpArgResult.Ok(raw.content)
    }

    /**
     * Optional integer argument. Legacy polling args keep clamp semantics; budget-style
     * `max_duration_ms` is strict by default and rejects out-of-range values with the existing
     * -32602 parameter error (H2).
     */
    fun optionalInt(
        args: JsonObject,
        name: String,
        default: Int,
        range: IntRange,
        strictRange: Boolean = name == "max_duration_ms",
    ): McpArgResult<Int> {
        if (!args.containsKey(name)) return McpArgResult.Ok(default)
        val raw = args[name]
        if (raw !is JsonPrimitive || raw.isString || raw is JsonNull) {
            return McpArgResult.Error("$name must be an integer")
        }
        val parsed: Int? = raw.intOrNull
            ?: raw.content.toDoubleOrNull()?.takeIf { it.isFinite() && it == it.toInt().toDouble() }?.toInt()
        if (parsed == null) return McpArgResult.Error("$name must be an integer")
        if (strictRange && parsed !in range) {
            return McpArgResult.Error("$name must be between ${range.first} and ${range.last}")
        }
        return McpArgResult.Ok(if (strictRange) parsed else parsed.coerceIn(range.first, range.last))
    }

    fun optionalEnum(
        args: JsonObject,
        name: String,
        default: String,
        allowed: Set<String>,
    ): McpArgResult<String> {
        if (!args.containsKey(name)) return McpArgResult.Ok(default)
        val raw = args[name]
        if (raw !is JsonPrimitive || !raw.isString) {
            return McpArgResult.Error("$name must be a string")
        }
        val value = raw.content
        if (value !in allowed) {
            return McpArgResult.Error("$name must be one of ${allowed.joinToString(", ") { "\"$it\"" }}")
        }
        return McpArgResult.Ok(value)
    }
}
