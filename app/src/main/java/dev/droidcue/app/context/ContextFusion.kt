package dev.droidcue.app.context

import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.util.Locale

/** Deterministic whitelist extraction of tool arguments (never snapshotId, never secrets). */
object ContextActionCodec {
    private val ARG_WHITELIST: Map<String, List<String>> = mapOf(
        "tap" to listOf("x", "y", "elementId"),
        "swipe" to listOf("x1", "y1", "x2", "y2", "durationMs"),
        "scroll" to listOf("direction"),
        "press_key" to listOf("key"),
        "type" to listOf("text"),
        "launch_app" to listOf("app", "package"),
        "open_url" to listOf("url"),
        "wait" to listOf("ms"),
        "wait_for" to listOf("text"),
        "overlay_control" to listOf("action"),
        "set_toggle" to listOf("elementId", "value"),
        "long_press" to listOf("elementId"),
        "clear_text" to listOf("elementId"),
    )
    private val COORD_KEYS = ContextAction.COORDINATE_KEYS
    private val TARGET_IN_QUOTES = Regex("「([^」]{1,80})」")

    fun extractArgs(
        tool: String,
        args: JsonObject?,
        actionSummary: String = "",
        target: String? = null,
    ): Map<String, String> {
        val allowed = ARG_WHITELIST[tool] ?: return emptyMap()
        if (args == null) return emptyMap()
        val jsonTarget = (args["target"] as? JsonPrimitive)?.contentOrNull
        val sensitiveInput = ContextSanitizer.isSensitiveTarget(actionSummary) ||
            ContextSanitizer.isSensitiveTarget(target) ||
            ContextSanitizer.isSensitiveTarget(jsonTarget)
        val out = LinkedHashMap<String, String>()
        for (key in allowed) {
            val element = args[key] ?: continue
            if (element is JsonNull) continue
            val raw = when (element) {
                is JsonPrimitive -> element.contentOrNull ?: element.toString()
                else -> element.toString()
            }
            if (raw.isBlank()) continue
            val value = when {
                key in COORD_KEYS -> normalizeCoordinate(raw) ?: continue
                key == "text" -> when {
                    sensitiveInput -> "***"
                    tool == "type" -> ContextSanitizer.redactTypedText(raw, target, actionSummary)
                    else -> ContextSanitizer.redactInputText(raw, target)
                }
                key == "url" -> ContextSanitizer.clean(raw, ContextLimits.MAX_URL_ARG_CHARS)
                key == "package" -> ContextSanitizer.cleanToken(raw, ContextLimits.MAX_PACKAGE_CHARS)
                else -> ContextSanitizer.cleanToken(raw, ContextLimits.MAX_ARG_CHARS)
            }
            if (value.isNotBlank()) out[key] = value
        }
        return out
    }

    fun normalizeCoordinate(raw: String): String? {
        val value = raw.trim().toDoubleOrNull() ?: return null
        if (value.isNaN() || value.isInfinite()) return null
        val clamped = value.coerceIn(0.0, 1000.0)
        val rounded = kotlin.math.round(clamped)
        return if (kotlin.math.abs(clamped - rounded) < 0.05) {
            rounded.toInt().toString()
        } else {
            String.format(Locale.US, "%.1f", clamped)
        }
    }

    /** Tool + whitelisted args summary for AgentLoopState.lastResult (snapshotId never included). */
    fun briefFromToolCall(
        tool: String,
        args: JsonObject?,
        actionSummary: String = "",
        target: String? = null,
    ): String? {
        if (tool.isBlank() || tool in setOf("finish", "plan_routes", "next_route")) return null
        val extracted = extractArgs(tool, args, actionSummary, target)
        return if (extracted.isEmpty()) {
            tool
        } else {
            "$tool(${extracted.entries.joinToString(",") { "${it.key}=${it.value}" }})"
        }.take(140)
    }

    fun extractTarget(actionSummary: String): String? {
        val match = TARGET_IN_QUOTES.find(actionSummary) ?: return null
        return ContextSanitizer.clean(match.groupValues[1], ContextLimits.MAX_TARGET_CHARS).takeIf { it.isNotBlank() }
    }

    fun targetFromSummary(actionSummary: String, tool: String): String? {
        extractTarget(actionSummary)?.let { return it }
        if (tool == "tap") {
            val hint = Regex("点击坐标\\s*\\([^)]*\\)\\s*「([^」]+)」").find(actionSummary)
            hint?.groupValues?.getOrNull(1)?.let { return ContextSanitizer.clean(it, ContextLimits.MAX_TARGET_CHARS) }
        }
        return null
    }

    fun parsePageKey(precheck: String): String? {
        if (precheck.isBlank()) return null
        val afterDot = precheck.substringAfter("·", "").trim()
        if (afterDot.isNotEmpty()) return ContextSanitizer.cleanToken(afterDot, ContextLimits.MAX_PAGE_KEY_CHARS).takeIf { it.isNotBlank() }
        return null
    }
}

object ContextFusion {
    fun beginIndependent(
        previous: ContextState?,
        taskId: String,
        instruction: String,
        source: String,
        sessionId: String?,
        epoch: Long,
        now: Long,
        screen: ContextScreenSnapshot?,
    ): ContextState {
        val goal = ContextSanitizer.clean(instruction, ContextLimits.MAX_GOAL_CHARS)
        return ContextState(
            version = ContextLimits.VERSION,
            turnId = ((previous?.turnId ?: 0L) + 1L).coerceAtLeast(1L),
            sessionId = sessionId?.takeIf { it.isNotBlank() },
            source = source.takeIf { it.isNotBlank() } ?: previous?.source,
            taskId = taskId.take(64),
            goal = goal,
            originGoal = goal,
            status = ContextStatus.RUNNING,
            lastAction = null,
            lastFailureAction = null,
            lastFailure = null,
            screen = mergeScreen(previous?.screen ?: ContextScreen(), screen),
            anchors = ContextAnchors(),
            pending = null,
            dataEpoch = epoch,
            updatedAt = now,
        )
    }

    fun beginContinuation(
        previous: ContextState,
        taskId: String,
        instruction: String,
        source: String,
        sessionId: String?,
        epoch: Long,
        intent: ContextIntent?,
        now: Long,
        screen: ContextScreenSnapshot?,
    ): ContextState {
        val origin = ContextSanitizer.clean(
            previous.originGoal.ifBlank { previous.goal },
            ContextLimits.MAX_ORIGIN_GOAL_CHARS,
        )
        val goal = when (intent) {
            ContextIntent.ADJUST_ACTION, ContextIntent.MODIFY_INSTRUCTION ->
                fusedAdjustmentGoal(previous.goal.ifBlank { origin }, instruction)
            else -> ContextSanitizer.clean(previous.goal.ifBlank { origin.ifBlank { instruction } }, ContextLimits.MAX_GOAL_CHARS)
        }
        return previous.copy(
            version = ContextLimits.VERSION,
            turnId = (previous.turnId + 1L).coerceAtLeast(1L),
            sessionId = sessionId?.takeIf { it.isNotBlank() } ?: previous.sessionId,
            source = source.takeIf { it.isNotBlank() } ?: previous.source,
            taskId = taskId.take(64),
            goal = goal,
            originGoal = origin,
            status = ContextStatus.RUNNING,
            screen = mergeScreen(previous.screen, screen),
            dataEpoch = epoch,
            updatedAt = now,
        )
    }

    fun fusedAdjustmentGoal(previousGoal: String, instruction: String): String {
        val base = stripGoalSuffix(ContextSanitizer.clean(previousGoal, ContextLimits.MAX_GOAL_CHARS))
        val adjustment = instruction.trim().let { raw ->
            val beforeFollowUp = raw.substringBefore("再")
            if (beforeFollowUp.isNotBlank()) beforeFollowUp else raw
        }
        val suffix = ContextSanitizer.clean(adjustment, 18)
        val candidate = when {
            suffix.isBlank() -> base
            base.isBlank() -> suffix
            else -> "$base（${suffix.take(18)}）"
        }
        return ContextSanitizer.clean(candidate, ContextLimits.MAX_GOAL_CHARS)
    }

    private fun stripGoalSuffix(goal: String): String {
        val trimmed = goal.trim()
        if (!trimmed.endsWith("）")) return trimmed
        val index = trimmed.lastIndexOf('（')
        return if (index > 0) trimmed.substring(0, index).trim() else trimmed
    }

    fun fuseStep(
        state: ContextState,
        taskId: String,
        step: TaskStepData,
        screen: ContextScreenSnapshot?,
        now: Long,
    ): ContextState {
        val parsed = parseStepAction(step)
        val action = if (parsed != null) {
            val tool = parsed.first
            val argsObj = parsed.second
            val target = ContextActionCodec.targetFromSummary(step.actionSummary, tool)
            val success = step.result == "success"
            val uncertain = !success && isUncertainError(step.error)
            val pageKey = ContextActionCodec.parsePageKey(step.precheck)
                ?: screen?.pageKey?.takeIf { it.isNotBlank() }
                ?: state.screen.pageKey.takeIf { it.isNotBlank() }
            val extracted = ContextActionCodec.extractArgs(tool, argsObj, step.actionSummary, target)
            ContextAction(
                tool = tool,
                args = extracted,
                target = target,
                pageKey = pageKey,
                result = if (success) ContextAction.RESULT_SUCCESS else ContextAction.RESULT_FAILED,
                uncertain = uncertain,
                taskId = taskId,
            )
        } else null

        val mergedScreen = mergeScreen(state.screen, screen)
        val stepPageKey = ContextActionCodec.parsePageKey(step.precheck)
        val stepPkg = step.targetSummary.trim().takeIf { it.contains('.') && !it.contains(' ') }
        val nextScreen = mergedScreen.copy(
            packageName = mergedScreen.packageName.ifBlank { stepPkg.orEmpty() },
            pageKey = stepPageKey ?: mergedScreen.pageKey,
        )

        if (action == null) {
            return state.copy(screen = nextScreen, updatedAt = now)
        }

        var nextAnchors = state.anchors
        when (action.tool) {
            "type" -> {
                val rawText = parsed?.second?.get("text")?.let { element ->
                    when (element) {
                        is JsonPrimitive -> element.contentOrNull
                        else -> null
                    }
                }.orEmpty()
                nextAnchors = nextAnchors.copy(
                    lastInput = ContextInput(
                        target = action.target,
                        text = if (rawText.isBlank()) "" else ContextSanitizer.redactTypedText(
                            rawText,
                            action.target,
                            step.actionSummary,
                        ),
                    ),
                )
            }
            "set_toggle" -> {
                val value = action.args["value"]
                nextAnchors = nextAnchors.copy(
                    lastChoice = listOfNotNull(
                        action.target,
                        value?.let { if (it == "true") "开" else if (it == "false") "关" else null },
                    ).joinToString("=").takeIf { it.isNotBlank() },
                )
            }
        }

        return if (action.isSuccess) {
            state.copy(
                status = ContextStatus.RUNNING,
                lastAction = action,
                lastFailureAction = null,
                lastFailure = null,
                screen = nextScreen,
                anchors = nextAnchors,
                updatedAt = now,
            )
        } else {
            val failure = ContextFailure(
                errorCode = errorCodeFromStep(step.error, action.uncertain),
                error = ContextSanitizer.clean(step.error, ContextLimits.MAX_ERROR_CHARS),
                uncertain = action.uncertain,
            )
            state.copy(
                status = ContextStatus.RUNNING,
                lastAction = action,
                lastFailureAction = action,
                lastFailure = failure,
                screen = nextScreen,
                anchors = nextAnchors,
                updatedAt = now,
            )
        }
    }

    fun fuseTerminal(
        state: ContextState,
        taskId: String,
        status: TaskStatus,
        errorCode: String?,
        error: String?,
        pending: String?,
        screen: ContextScreenSnapshot?,
        now: Long,
    ): ContextState {
        val wire = ContextStatus.fromTaskStatus(status)
        val isSuccess = status == TaskStatus.SUCCEEDED || status == TaskStatus.DONE_UNVERIFIED
        val isFailure = status == TaskStatus.FAILED || status == TaskStatus.NEEDS_USER || status == TaskStatus.CANCELLED

        var failure = state.lastFailure
        var failureAction = state.lastFailureAction
        if (isSuccess) {
            failure = null
            failureAction = null
        } else if (isFailure) {
            val cleanCode = errorCode?.let { ContextSanitizer.clean(it, ContextLimits.MAX_ERROR_CODE_CHARS) }?.takeIf { it.isNotBlank() }
            val cleanError = error?.let { ContextSanitizer.clean(it, ContextLimits.MAX_ERROR_CHARS) }.orEmpty()
            val terminalUncertain = cleanCode == "action_uncertain" ||
                cleanError.contains("未核实") ||
                cleanError.contains("已派发")
            failure = when {
                failure != null -> failure.copy(
                    errorCode = cleanCode ?: failure.errorCode,
                    error = cleanError.ifBlank { failure.error },
                    uncertain = failure.uncertain || terminalUncertain,
                )
                cleanCode != null || cleanError.isNotBlank() -> ContextFailure(
                    errorCode = cleanCode,
                    error = cleanError,
                    uncertain = terminalUncertain,
                )
                else -> null
            }
            if (failureAction == null && state.lastAction?.result == ContextAction.RESULT_FAILED) {
                failureAction = state.lastAction
            }
        }
        // A terminal failure with no step-level failure still has to be continuable (retry) unless protected.
        if (isFailure && failure == null) {
            failure = ContextFailure(
                errorCode = errorCode?.let { ContextSanitizer.clean(it, ContextLimits.MAX_ERROR_CODE_CHARS) }?.takeIf { it.isNotBlank() },
                error = ContextSanitizer.clean(error ?: "任务未完成", ContextLimits.MAX_ERROR_CHARS),
                uncertain = false,
            )
        }
        return state.copy(
            version = ContextLimits.VERSION,
            taskId = taskId.take(64),
            status = wire,
            goal = state.goal.ifBlank { ContextSanitizer.clean(state.originGoal, ContextLimits.MAX_GOAL_CHARS) },
            originGoal = state.originGoal.ifBlank { state.goal },
            lastFailure = failure,
            lastFailureAction = failureAction,
            pending = if (status == TaskStatus.NEEDS_USER || status == TaskStatus.RUNNING) {
                pending?.let { ContextSanitizer.clean(it, ContextLimits.MAX_PENDING_CHARS) }?.takeIf { it.isNotBlank() }
            } else {
                null
            },
            screen = mergeScreen(state.screen, screen),
            dataEpoch = state.dataEpoch,
            updatedAt = now,
        )
    }

    fun mergeScreen(previous: ContextScreen, snapshot: ContextScreenSnapshot?): ContextScreen {
        if (snapshot == null) return previous
        val pkg = snapshot.packageName.trim()
        val pageKey = snapshot.pageKey.trim()
        val version = snapshot.screenVersion.trim()
        val stack = snapshot.appStack.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return ContextScreen(
            packageName = (if (pkg.isNotEmpty()) pkg else previous.packageName).take(ContextLimits.MAX_PACKAGE_CHARS),
            pageKey = (if (pageKey.isNotEmpty()) pageKey else previous.pageKey).take(ContextLimits.MAX_PAGE_KEY_CHARS),
            appStack = (if (stack.isNotEmpty()) stack else previous.appStack).take(ContextLimits.MAX_APP_STACK),
            screenVersion = (if (version.isNotEmpty()) version else previous.screenVersion).take(ContextLimits.MAX_SCREEN_VERSION_CHARS),
        )
    }

    private fun parseStepAction(step: TaskStepData): Pair<String, JsonObject?>? {
        val root = runCatching { Json.parseToJsonElement(step.actionJson).jsonObject }.getOrNull() ?: return null
        val tool = (root["tool"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (tool.isEmpty()) return null
        return tool to (root["args"] as? JsonObject)
    }

    private fun isUncertainError(error: String?): Boolean {
        val text = error.orEmpty()
        return text.contains("未核实") || text.contains("已派发") || text.contains("uncertain") || text.contains("禁止自动重放")
    }

    private fun errorCodeFromStep(error: String?, uncertain: Boolean): String? {
        val text = error.orEmpty()
        return when {
            text.contains("snapshot_stale") -> "snapshot_stale"
            uncertain -> "action_uncertain"
            else -> null
        }
    }
}
