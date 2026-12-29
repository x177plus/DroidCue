package dev.droidcue.app.safety

/**
 * Policy for operating inside DroidCue's own UI.
 *
 * DroidCue's own screens are readable and operable like any other app, with one hard boundary:
 * operations that touch API keys, tokens, access codes or lock credentials are refused (not
 * confirmed). Those elements are also removed from snapshots so the model never sees or targets
 * them. Destructive actions (clear all local data, delete, pay, send) are not handled here — they
 * still go through [SafetyGate] and require user confirmation where applicable.
 */
object SelfAppSafetyPolicy {
    const val CODE_SECRET_OPERATION = "secret_operation"
    const val SECRET_OPERATION_MESSAGE =
        "涉及密钥或凭据的操作已拒绝：API Key、Token、访问码、密码/锁屏凭据不能读取、显示、复制、修改或刷新。"
    const val SECRET_FIELD_MESSAGE =
        "涉及密钥或凭据的控件已被隐藏或拒绝操作：API Key、Token、访问码、密码/锁屏凭据不能读取或操作。"

    /** Mutating tool actions blocked when the target touches a secret control. */
    private val SECRET_ACTIONS = setOf(
        "tap", "long_press", "set_toggle", "type", "clear_text", "swipe", "scroll",
    )

    private val SECRET_ASCII = Regex(
        "(?<![a-z0-9])(api[ _-]?key|bearer[ _-]?token|access[ _-]?token|mcp[ _-]?token|" +
            "refresh[ _-]?token|web[ _-]?pin|webpin|token|apikey|secret|credential|credentials|" +
            "password|passcode)(?![a-z0-9])",
    )

    private val SECRET_ZH = listOf(
        "密钥", "私钥", "访问码", "凭据", "凭证", "密码", "口令", "解锁码", "授权码",
    )

    /**
     * Labels of buttons that reveal/copy/refresh a secret value (for example the show/hide icon on
     * a password field, or copy/refresh buttons next to Bearer Token / web access code). They only
     * exist next to secrets in DroidCue's own UI, so they are always treated as secret actions.
     */
    private val SECRET_ACTION_LABELS = setOf(
        "显示", "隐藏", "复制", "刷新", "刷新访问码", "重新生成", "重置访问码",
        "show", "hide", "reveal", "copy", "refresh",
    )

    /** Tokens themselves (long high-entropy strings) are never exposed to the model. */
    private val TOKEN_VALUE = Regex("(?<![A-Za-z0-9])[A-Za-z0-9_-]{24,}(?![A-Za-z0-9])")

    fun isSecretText(raw: String?): Boolean {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return false
        val lower = text.lowercase()
        if (SECRET_ASCII.containsMatchIn(lower)) return true
        return SECRET_ZH.any { lower.contains(it) }
    }

    /**
     * True when an element is a secret-related control: a key/token/credential field or label, a
     * long raw token value, or a reveal/copy/refresh action.
     */
    fun isSecretElement(
        text: String?,
        description: String?,
        hint: String?,
        labelHint: String? = null,
        viewId: String? = null,
        className: String? = null,
    ): Boolean {
        val label = listOfNotNull(text, description, hint, labelHint)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val joined = label.joinToString(" ")
        if (isSecretText(joined)) return true
        if (isSecretText(viewId)) return true
        if (label.any { isSecretActionLabel(it) }) return true
        if (TOKEN_VALUE.containsMatchIn(joined)) return true
        // Password/secret fields identified by resource id/class are also treated as secrets.
        val idOrClass = (viewId.orEmpty() + " " + className.orEmpty()).lowercase()
        return SECRET_ASCII.containsMatchIn(idOrClass)
    }

    fun isSecretActionLabel(raw: String?): Boolean {
        val label = raw?.replace('\n', ' ')?.trim()?.lowercase().orEmpty()
        if (label.isEmpty()) return false
        return label in SECRET_ACTION_LABELS
    }

    /** True when an action/summary text references a secret operation even via a generic label. */
    fun referencesSecretAction(raw: String?): Boolean {
        val text = raw?.lowercase().orEmpty()
        if (text.isBlank()) return false
        return SECRET_ACTION_LABELS.any { label -> text.trim() == label } ||
            SECRET_ACTION_LABELS.any { label -> text.contains("「$label」") || text.contains("\"$label\"") }
    }

    /**
     * Execution-time gate for DroidCue's own UI. [hasSecretControls] is the snapshot-level fact
     * that the current own-UI page contains secret controls (so generic labels like 显示/复制 can
     * be attributed to secret operations).
     */
    fun isSecretOperation(
        actionName: String,
        targetText: String,
        actionSummary: String = "",
        hasSecretControls: Boolean = false,
    ): Boolean {
        if (actionName !in SECRET_ACTIONS) return false
        if (isSecretText(targetText) || isSecretText(actionSummary)) return true
        if (referencesSecretAction(targetText) || referencesSecretAction(actionSummary)) return true
        return hasSecretControls &&
            (containsSecretActionLabel(targetText) || containsSecretActionLabel(actionSummary))
    }

    private fun containsSecretActionLabel(raw: String): Boolean {
        val text = raw.replace('\n', ' ').lowercase()
        if (text.isBlank()) return false
        return SECRET_ACTION_LABELS.any { label ->
            // Word-match short labels only at the whole-text level to avoid false positives in
            // ordinary sentences; quoted action summaries are already handled above.
            text == label || text.contains("「$label」") || text.contains("\"$label\"")
        }
    }

    fun secretBlock(): ScreenBlock = ScreenBlock(
        code = CODE_SECRET_OPERATION,
        packageName = "",
        message = SECRET_OPERATION_MESSAGE,
    )
}
