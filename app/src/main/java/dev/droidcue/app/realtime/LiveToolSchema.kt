package dev.droidcue.app.realtime

import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.agent.RouteBudgetPolicy
import dev.droidcue.app.provider.ToolArgumentValidator
import dev.droidcue.app.provider.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Maps the existing [AgentTools] action schemas to Gemini Live `functionDeclarations` and validates
 * live tool-call arguments against the same schema.
 *
 * H3: the model must echo the `snapshotId` (snapshot_id) from the latest `[界面快照]` summary for
 * every snapshot-dependent action. Binding tool calls to the observation version the model actually
 * used is the only way to prove which screen the decision was based on; calls with a missing or
 * stale snapshot id are rejected with snapshot_stale.
 */
object LiveToolSchema {
    const val SNAPSHOT_ID = "snapshotId"

    /** Host-only agent-loop tools never exposed to Gemini Live or external tool callers. */
    val EXCLUDED_TOOLS: Set<String> = setOf("repeat", RouteBudgetPolicy.PLAN_TOOL, RouteBudgetPolicy.NEXT_TOOL)

    /** Live never sees or validates host-only loop tools (declarations, spec, normalization). */
    fun spec(toolName: String): ToolSpec? {
        if (toolName in EXCLUDED_TOOLS) return null
        return AgentTools.specs.firstOrNull { it.name == toolName }
    }

    fun functionDeclarations(tools: List<ToolSpec> = AgentTools.specs): JsonArray = buildJsonArray {
        // Host-side repeat/plan_routes/next_route only run inside the normal Agent visual loop.
        tools.filterNot { it.name in EXCLUDED_TOOLS }.forEach { tool ->
            add(buildJsonObject {
                put("name", tool.name)
                put("description", tool.description)
                put("parameters", tool.parameters)
            })
        }
    }

    /** Returns null when [args] match the existing action schema; otherwise an error message. */
    fun validate(
        toolName: String,
        args: JsonObject,
        allowMissingSnapshotId: Boolean = false,
    ): String? = when (val result = validateAndNormalize(toolName, args, allowMissingSnapshotId)) {
        is ToolArgumentValidator.Result.Valid -> null
        is ToolArgumentValidator.Result.Invalid -> result.error
    }

    /** Validates and returns the unified typed arguments the executor must consume. */
    fun validateAndNormalize(
        toolName: String,
        args: JsonObject,
        allowMissingSnapshotId: Boolean = false,
    ): ToolArgumentValidator.Result {
        val tool = spec(toolName)
            ?: return ToolArgumentValidator.Result.Invalid(
                if (toolName in EXCLUDED_TOOLS) "$toolName 仅支持普通视觉 Agent 循环，不支持 Live/外部工具调用"
                else "未知工具：$toolName",
            )
        // Tools that do not declare snapshotId (launch_app/open_url/finish/wait) tolerate a stray
        // snapshotId from the model without failing additionalProperties validation.
        val properties = tool.parameters["properties"] as? JsonObject
        val effectiveArgs = if (properties != null && SNAPSHOT_ID !in properties && SNAPSHOT_ID in args) {
            JsonObject(args.filterKeys { it != SNAPSHOT_ID })
        } else {
            args
        }
        return ToolArgumentValidator.validateAndNormalizeSpec(tool, effectiveArgs, allowMissingSnapshotId)
    }
}
