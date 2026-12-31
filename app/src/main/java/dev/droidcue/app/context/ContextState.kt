package dev.droidcue.app.context

import dev.droidcue.app.data.TaskStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object ContextLimits {
    const val VERSION: Int = 1
    /** 20 minutes: fused context is only useful for an immediate follow-up/retry. */
    const val TTL_MS: Long = 20 * 60 * 1000L
    /** Hard bound for the persisted/injected snapshot (about 300-400 tokens). */
    const val MAX_SERIALIZED_CHARS: Int = 1200
    const val MAX_BLOCK_CHARS: Int = 1100
    const val MAX_GOAL_CHARS: Int = 60
    const val MAX_ORIGIN_GOAL_CHARS: Int = 60
    const val MAX_TARGET_CHARS: Int = 40
    const val MAX_ARG_CHARS: Int = 24
    const val MAX_TEXT_ARG_CHARS: Int = 40
    const val MAX_URL_ARG_CHARS: Int = 80
    const val MAX_ERROR_CHARS: Int = 120
    const val MAX_ERROR_CODE_CHARS: Int = 32
    const val MAX_PACKAGE_CHARS: Int = 64
    const val MAX_PAGE_KEY_CHARS: Int = 24
    const val MAX_SCREEN_VERSION_CHARS: Int = 32
    const val MAX_APP_STACK: Int = 3
    const val MAX_INPUT_TEXT_CHARS: Int = 40
    const val MAX_PENDING_CHARS: Int = 60
    const val MAX_SESSION_CHARS: Int = 48
    const val MAX_TOOL_CHARS: Int = 24
}

object ContextStatus {
    const val RUNNING = "RUNNING"
    const val SUCCEEDED = "SUCCEEDED"
    const val DONE_UNVERIFIED = "DONE_UNVERIFIED"
    const val FAILED = "FAILED"
    const val CANCELLED = "CANCELLED"
    const val NEEDS_USER = "NEEDS_USER"

    fun fromTaskStatus(status: TaskStatus): String = when (status) {
        TaskStatus.QUEUED, TaskStatus.RUNNING -> RUNNING
        TaskStatus.SUCCEEDED -> SUCCEEDED
        TaskStatus.DONE_UNVERIFIED -> DONE_UNVERIFIED
        TaskStatus.FAILED -> FAILED
        TaskStatus.CANCELLED -> CANCELLED
        TaskStatus.NEEDS_USER -> NEEDS_USER
    }
}

@Serializable
data class ContextAction(
    val tool: String = "",
    val args: Map<String, String> = emptyMap(),
    val target: String? = null,
    val pageKey: String? = null,
    val result: String = RESULT_SUCCESS,
    val uncertain: Boolean = false,
    val taskId: String? = null,
) {
    val isSuccess: Boolean get() = result == RESULT_SUCCESS
    val hasCoordinates: Boolean get() = args.keys.any { it in COORDINATE_KEYS }

    fun display(): String = buildString {
        append(tool.ifBlank { "动作" })
        if (args.isNotEmpty()) {
            append("(")
            append(args.toSortedMap().entries.joinToString(",") {
                val shown = if (tool == "type" && it.key == "text") {
                    ContextSanitizer.redactTypedText(it.value, target, null, ContextLimits.MAX_TEXT_ARG_CHARS)
                } else {
                    it.value
                }
                "${it.key}=$shown"
            })
            append(")")
        }
        target?.takeIf { it.isNotBlank() }?.let { append(" 目标=「").append(it).append("」") }
        append(if (isSuccess) " 成功" else " 失败")
        if (uncertain) append(" 未核实")
        pageKey?.takeIf { it.isNotBlank() }?.let { append(" 页面=").append(it) }
    }

    /** Drops stale coordinates/element ids; keeps semantic facts (direction/target/tool). */
    fun semanticOnly(): ContextAction {
        val kept = args.filterKeys { it !in COORDINATE_KEYS && it != "elementId" }.toMutableMap()
        if (tool == "swipe" && kept["direction"] == null) {
            deriveSwipeDirection(args)?.let { kept["direction"] = it }
        }
        return copy(args = kept)
    }

    private fun deriveSwipeDirection(args: Map<String, String>): String? {
        val x1 = args["x1"]?.toDoubleOrNull() ?: return null
        val y1 = args["y1"]?.toDoubleOrNull() ?: return null
        val x2 = args["x2"]?.toDoubleOrNull() ?: return null
        val y2 = args["y2"]?.toDoubleOrNull() ?: return null
        val dx = x2 - x1
        val dy = y2 - y1
        return when {
            kotlin.math.abs(dx) >= kotlin.math.abs(dy) -> if (dx >= 0) "right" else "left"
            else -> if (dy >= 0) "down" else "up"
        }
    }

    companion object {
        const val RESULT_SUCCESS = "success"
        const val RESULT_FAILED = "failed"
        val COORDINATE_KEYS = setOf("x", "y", "x1", "y1", "x2", "y2")
    }
}

@Serializable
data class ContextFailure(
    val errorCode: String? = null,
    val error: String = "",
    val uncertain: Boolean = false,
)

@Serializable
data class ContextScreen(
    val packageName: String = "",
    val pageKey: String = "",
    val appStack: List<String> = emptyList(),
    val screenVersion: String = "",
)

@Serializable
data class ContextInput(
    val target: String? = null,
    val text: String = "",
)

@Serializable
data class ContextAnchors(
    val lastInput: ContextInput? = null,
    val lastChoice: String? = null,
)

@Serializable
data class ContextState(
    val version: Int = ContextLimits.VERSION,
    val turnId: Long = 0L,
    val sessionId: String? = null,
    val source: String? = null,
    val taskId: String = "",
    val goal: String = "",
    val originGoal: String = "",
    val status: String = ContextStatus.SUCCEEDED,
    val lastAction: ContextAction? = null,
    val lastFailureAction: ContextAction? = null,
    val lastFailure: ContextFailure? = null,
    val screen: ContextScreen = ContextScreen(),
    val anchors: ContextAnchors = ContextAnchors(),
    val pending: String? = null,
    val dataEpoch: Long = 0L,
    val updatedAt: Long = 0L,
) {
    fun isFresh(now: Long, ttlMs: Long = ContextLimits.TTL_MS): Boolean =
        updatedAt > 0L && now - updatedAt <= ttlMs

    /** Protection-class failures must never be continued/retried automatically. */
    fun isContinuable(): Boolean {
        if (goal.isBlank() && lastAction == null && lastFailure == null) return false
        return !ContextContinuationPolicy.isProtectedFailure(lastFailure?.errorCode, lastFailure?.error)
    }
}

/** Hard sanitization + prompt delimiter defusing for every dynamic value stored/injected. */
object ContextSanitizer {
    private const val KEYWORD_PATTERN =
        "(?:(?<![a-z_])(?:password|passwd|pwd|passcode|otp|token|secret|api[_ -]?key|access[_ -]?key|private[_ -]?key|key|pin)(?![a-z_])" +
            "|验证码|校验码|动态码|动态密码|密码|口令|密钥)"
    /** Chinese assignment connectors: 设为/设成/设置为/设定为/是/为 and common synonyms. */
    private const val CONNECTOR_CN =
        "(?:设置为|设定为|设置成|设定成|设为|设成|改为|改成|换成|换为|写成|写作|填入|录入|输入|是|为|设|改|填|写)"
    /** English assignment connectors including "set password to ..." and "password is set to ...". */
    private const val CONNECTOR_EN =
        "(?:set\\s+to|equals|equal|to|is|are|was|were|be|been)"
    /** A secret value token: quoted, bracketed or up to the next separator/whitespace boundary. */
    private const val VALUE_PATTERN =
        "(?:\"[^\"]*\"|'[^']*'|「[^」]*」|“[^”]*”|[^\\s，。；;,!?！？、]+)"
    private val SECRET_PATTERN = Regex(
        "(?i)($KEYWORD_PATTERN)" +
            "(?:" +
            "(?=[A-Za-z0-9])" +
            "|\\s*[:=：]\\s*(?:(?:$CONNECTOR_EN)\\b\\s*|(?:$CONNECTOR_CN)\\s*)*" +
            "|\\s*(?:(?:$CONNECTOR_EN)\\b\\s*|(?:$CONNECTOR_CN)\\s*)+[:=：]?\\s*" +
            "|\\s+" +
            ")" +
            "($VALUE_PATTERN)",
    )
    /** Secret keyword followed (within a short gap) by a 4+ digit OTP/PIN value. */
    private val KEYWORD_DIGITS = Regex("(?i)($KEYWORD_PATTERN)([^\\d]{0,8}?)(\\d{4,})")
    private val LONG_DIGITS = Regex("(?<!\\d)\\d{6,}(?!\\d)")
    private val PURE_PIN = Regex("^\\d{4,}$")
    private val TOKEN_LIKE = Regex("(?i)(?<![a-z0-9])[a-z0-9_-]{16,}(?![a-z0-9])")
    /** Short password-like tokens such as hunter2/abc123 (letter + digit, 6+ chars). */
    private val PASSWORD_LIKE_TOKEN = Regex("(?i)^(?=.*[a-z])(?=.*\\d)[a-z0-9_@#$%^&*!?.-]{6,}$")
    private val TOKEN_SPLIT = Regex("[\\s，。；;,、!?！？]+")
    private val SENSITIVE_TARGET_KEYWORD = Regex("(?i)(?<![a-z_])(?:pin|pwd|key)(?![a-z_])")
    private val SENSITIVE_TARGET_HINTS = listOf(
        "密码", "验证码", "校验码", "动态码", "动态密码", "口令", "密钥",
        "password", "passwd", "passcode", "otp", "token", "api key", "api_key", "api-key",
        "secret", "private key", "access key",
    )
    /**
     * Explicit non-sensitive input targets. Type text is masked by default; only these targets
     * (and only when the text does not look like a credential) may retain their text.
     */
    private val SAFE_INPUT_TARGET_HINTS = listOf(
        "搜索框", "搜索栏", "搜索", "查找", "查询", "检索", "关键词",
        "输入框", "文本框", "编辑框", "评论", "消息", "聊天", "备注", "昵称", "签名", "标题", "正文", "内容", "答案",
        "search", "query", "input box", "input field", "text field", "textfield", "edittext",
        "comment", "message", "chat", "note", "title", "answer",
    )

    fun isSensitiveTarget(raw: String?): Boolean {
        val lower = raw?.lowercase().orEmpty()
        if (lower.isEmpty()) return false
        if (SENSITIVE_TARGET_HINTS.any { lower.contains(it) }) return true
        return SENSITIVE_TARGET_KEYWORD.containsMatchIn(lower)
    }

    fun isExplicitNonSensitiveInputTarget(raw: String?): Boolean {
        val lower = raw?.lowercase().orEmpty()
        if (lower.isEmpty()) return false
        return SAFE_INPUT_TARGET_HINTS.any { lower.contains(it) }
    }

    fun looksLikeSecret(raw: String): Boolean {
        if (raw.isBlank()) return false
        if (SECRET_PATTERN.containsMatchIn(raw)) return true
        if (KEYWORD_DIGITS.containsMatchIn(raw)) return true
        if (LONG_DIGITS.containsMatchIn(raw)) return true
        if (PURE_PIN.matches(raw.trim())) return true
        val token = TOKEN_LIKE.find(raw)?.value
        if (token != null && token.any { it.isDigit() }) return true
        return raw.split(TOKEN_SPLIT).any { it.isNotEmpty() && PASSWORD_LIKE_TOKEN.matches(it) }
    }

    /** Defuses delimiters/strips control chars/bounds a structured identifier (no digit masking). */
    fun cleanToken(raw: String?, maxLen: Int): String {
        if (raw.isNullOrBlank()) return ""
        return raw
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace('\t', ' ')
            .filter { !Character.isISOControl(it) }
            .replace("<<<", "‹‹‹")
            .replace(">>>", "›››")
            .replace("【", "[")
            .replace("】", "]")
            .trim()
            .take(maxLen.coerceAtLeast(0))
    }

    /** Removes secret values/newlines/control chars, defuses delimiters, bounds length. */
    fun clean(raw: String?, maxLen: Int): String {
        if (raw.isNullOrBlank()) return ""
        var value = raw
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace('\t', ' ')
            .filter { !Character.isISOControl(it) }
            .replace("<<<", "‹‹‹")
            .replace(">>>", "›››")
            .replace("【", "[")
            .replace("】", "]")
            .replace("⟦", "[")
            .replace("⟧", "]")
        value = SECRET_PATTERN.replace(value) { m ->
            "${m.groupValues[1]}***"
        }
        value = KEYWORD_DIGITS.replace(value) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}***"
        }
        value = LONG_DIGITS.replace(value, "***")
        value = TOKEN_LIKE.replace(value) { m ->
            val token = m.value
            if (token.any { it.isDigit() }) "***" else token
        }
        value = value.replace(Regex("\\s+"), " ").trim()
        return value.take(maxLen.coerceAtLeast(0))
    }

    /**
     * Secret-like user input never reaches ContextState. When the target looks sensitive
     * (password/OTP/API key input), store a mask instead of the typed value.
     */
    fun redactInputText(
        raw: String?,
        target: String?,
        maxLen: Int = ContextLimits.MAX_INPUT_TEXT_CHARS,
        sensitiveContext: Boolean = false,
    ): String {
        if (raw.isNullOrBlank()) return ""
        if (sensitiveContext || isSensitiveTarget(target) || looksLikeSecret(raw)) return "***"
        return clean(raw, maxLen)
    }

    /**
     * `type` text defaults to a full mask: target unknown or suspicious, or text credential-like,
     * never stores plaintext. Only an explicitly non-sensitive input target (e.g. search box)
     * with non-credential-like text keeps the cleaned value.
     */
    fun redactTypedText(
        raw: String?,
        target: String?,
        actionSummary: String? = null,
        maxLen: Int = ContextLimits.MAX_INPUT_TEXT_CHARS,
    ): String {
        if (raw.isNullOrBlank()) return ""
        if (isSensitiveTarget(target) || isSensitiveTarget(actionSummary) || looksLikeSecret(raw)) return "***"
        val explicitlyNonSensitive = isExplicitNonSensitiveInputTarget(target) ||
            isExplicitNonSensitiveInputTarget(actionSummary)
        if (!explicitlyNonSensitive) return "***"
        return clean(raw, maxLen)
    }

    fun defuse(raw: String): String = raw
        .replace("<<<", "‹‹‹")
        .replace(">>>", "›››")
        .replace("【", "[")
        .replace("】", "]")
}

object ContextStateCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    fun encode(state: ContextState): String {
        var current = bounded(state)
        var text = json.encodeToString(current)
        var guard = 0
        while (text.length > ContextLimits.MAX_SERIALIZED_CHARS && guard++ < 10) {
            current = shrink(current)
            text = json.encodeToString(current)
        }
        return text
    }

    fun decode(raw: String?): ContextState? {
        if (raw.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<ContextState>(raw) }.getOrNull()
    }

    fun bounded(state: ContextState): ContextState = state.copy(
        sessionId = state.sessionId?.let { ContextSanitizer.cleanToken(it, ContextLimits.MAX_SESSION_CHARS) }?.takeIf { it.isNotBlank() },
        source = state.source?.let { ContextSanitizer.cleanToken(it, 16) }?.takeIf { it.isNotBlank() },
        taskId = ContextSanitizer.cleanToken(state.taskId, 64),
        goal = ContextSanitizer.clean(state.goal, ContextLimits.MAX_GOAL_CHARS),
        originGoal = ContextSanitizer.clean(state.originGoal, ContextLimits.MAX_ORIGIN_GOAL_CHARS),
        lastAction = state.lastAction?.boundedAction(),
        lastFailureAction = state.lastFailureAction?.boundedAction(),
        lastFailure = state.lastFailure?.let {
            ContextFailure(
                errorCode = it.errorCode?.let { code -> ContextSanitizer.cleanToken(code, ContextLimits.MAX_ERROR_CODE_CHARS) }
                    ?.takeIf { code -> code.isNotBlank() },
                error = ContextSanitizer.clean(it.error, ContextLimits.MAX_ERROR_CHARS),
                uncertain = it.uncertain,
            )
        },
        screen = ContextScreen(
            packageName = ContextSanitizer.cleanToken(state.screen.packageName, ContextLimits.MAX_PACKAGE_CHARS),
            pageKey = ContextSanitizer.cleanToken(state.screen.pageKey, ContextLimits.MAX_PAGE_KEY_CHARS),
            appStack = state.screen.appStack
                .map { ContextSanitizer.cleanToken(it, ContextLimits.MAX_PACKAGE_CHARS) }
                .filter { it.isNotBlank() }
                .distinct()
                .take(ContextLimits.MAX_APP_STACK),
            screenVersion = ContextSanitizer.cleanToken(state.screen.screenVersion, ContextLimits.MAX_SCREEN_VERSION_CHARS),
        ),
        anchors = ContextAnchors(
            lastInput = state.anchors.lastInput?.let {
                ContextInput(
                    target = it.target?.let { target -> ContextSanitizer.clean(target, ContextLimits.MAX_TARGET_CHARS) }
                        ?.takeIf { target -> target.isNotBlank() },
                    text = ContextSanitizer.redactTypedText(
                        it.text,
                        it.target,
                        null,
                        ContextLimits.MAX_INPUT_TEXT_CHARS,
                    ),
                )
            },
            lastChoice = state.anchors.lastChoice?.let { ContextSanitizer.clean(it, ContextLimits.MAX_TARGET_CHARS) }
                ?.takeIf { it.isNotBlank() },
        ),
        pending = state.pending?.let { ContextSanitizer.clean(it, ContextLimits.MAX_PENDING_CHARS) }?.takeIf { it.isNotBlank() },
    )

    private fun ContextAction.boundedAction(): ContextAction = ContextAction(
        tool = ContextSanitizer.cleanToken(tool, ContextLimits.MAX_TOOL_CHARS),
        args = args.entries.take(8).associate { (key, value) ->
            val cleanKey = ContextSanitizer.cleanToken(key, 24)
            val limit = when (key) {
                "text" -> ContextLimits.MAX_TEXT_ARG_CHARS
                "url" -> ContextLimits.MAX_URL_ARG_CHARS
                "package" -> ContextLimits.MAX_PACKAGE_CHARS
                in ContextAction.COORDINATE_KEYS -> 8
                else -> ContextLimits.MAX_ARG_CHARS
            }
            val cleanValue = when (key) {
                "text" -> if (tool == "type") {
                    ContextSanitizer.redactTypedText(value, target, null, limit)
                } else {
                    ContextSanitizer.redactInputText(value, target, limit)
                }
                "url" -> ContextSanitizer.clean(value, limit)
                else -> ContextSanitizer.cleanToken(value, limit)
            }
            cleanKey to cleanValue
        }.filter { it.key.isNotEmpty() && it.value.isNotEmpty() },
        target = target?.let { ContextSanitizer.clean(it, ContextLimits.MAX_TARGET_CHARS) }?.takeIf { it.isNotBlank() },
        pageKey = pageKey?.let { ContextSanitizer.cleanToken(it, ContextLimits.MAX_PAGE_KEY_CHARS) }?.takeIf { it.isNotBlank() },
        result = if (result == ContextAction.RESULT_SUCCESS) ContextAction.RESULT_SUCCESS else ContextAction.RESULT_FAILED,
        uncertain = uncertain,
        taskId = taskId?.let { ContextSanitizer.cleanToken(it, 64) }?.takeIf { it.isNotBlank() },
    )

    private fun shrink(state: ContextState): ContextState = when {
        state.anchors != ContextAnchors() -> state.copy(anchors = ContextAnchors())
        state.lastFailureAction != null -> state.copy(lastFailureAction = null)
        !state.lastAction?.args.isNullOrEmpty() || !state.lastFailureAction?.args.isNullOrEmpty() ->
            state.copy(
                lastAction = state.lastAction?.copy(args = emptyMap()),
                lastFailureAction = state.lastFailureAction?.copy(args = emptyMap()),
            )
        (state.lastFailure?.error?.length ?: 0) > 16 ->
            state.copy(lastFailure = state.lastFailure?.copy(error = state.lastFailure.error.take(16)))
        state.goal.length > 12 -> state.copy(
            goal = state.goal.take(12),
            originGoal = state.originGoal.take(12),
        )
        else -> state.copy(pending = null, lastFailure = null, lastFailureAction = null)
    }
}

enum class ContextIntent {
    NEW_TASK,
    RETRY_TASK,
    CONTINUE_TASK,
    ADJUST_ACTION,
    MODIFY_INSTRUCTION,
    /** Extension points for the upcoming pause/resume capability. */
    PAUSE_TASK,
    RESUME_TASK,
}

/** Utterance-level signals, kept separate from lifecycle routing (future PAUSE/RESUME plug in here). */
sealed interface ContextUtteranceSignal {
    data object Retry : ContextUtteranceSignal
    /** "继续/接着" is resume-like: when a paused-task state exists it can route to RESUME_TASK first. */
    data object ResumeOrContinue : ContextUtteranceSignal
    data object Adjust : ContextUtteranceSignal
    data object Modify : ContextUtteranceSignal
}

object ContextIntentLabels {
    fun of(intent: ContextIntent): String = when (intent) {
        ContextIntent.RETRY_TASK -> "重新执行"
        ContextIntent.CONTINUE_TASK -> "接续上次任务"
        ContextIntent.ADJUST_ACTION -> "调整上一步"
        ContextIntent.MODIFY_INSTRUCTION -> "修改指令"
        ContextIntent.RESUME_TASK -> "恢复任务"
        ContextIntent.PAUSE_TASK -> "暂停任务"
        ContextIntent.NEW_TASK -> "已作为新任务"
    }

    fun fromReason(reason: String?): String? {
        val r = reason?.trim().orEmpty()
        if (r.isEmpty()) return null
        ContextIntent.entries.firstOrNull { it.name == r }?.let { return of(it) }
        // LiveRouteResult carries either an English reason or the already-localized intentLabel.
        ContextIntent.entries.firstOrNull { of(it) == r }?.let { return r }
        return when (r) {
            "standalone_command", "no_context", "classifier_new", "conservative_new", "new_task",
            "heuristic_new_command", "heuristic_previous_app", "paused_superseded" -> "已作为新任务"
            "previous_app", "返回上一个应用" -> "返回上一个应用"
            "heuristic_relative_append" -> "调整上一步"
            "heuristic_append", "model", "fallback_append", "fallback_no_model", "no_classifier" -> "继续当前任务"
            else -> null
        }
    }
}
