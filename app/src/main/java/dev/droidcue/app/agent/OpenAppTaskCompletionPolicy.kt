package dev.droidcue.app.agent

import android.content.pm.PackageManager
import dev.droidcue.app.safety.ProtectedApps

/**
 * Host-side completion check for a pure "打开/启动 <应用名>" task that was fulfilled by tapping
 * a launcher icon.
 *
 * Games, canvas apps and first-run dialogs (login/binding/permission) often expose no readable
 * app name in the accessibility tree. A vision model can then fail to recognize that the target
 * app is already in the foreground, press HOME to "retry" and oscillate forever between the home
 * screen and the app. For a pure open-app instruction the host must decide the outcome right
 * after the launcher tap:
 *  - foreground application label contains the target name (or vice versa), or an explicit /
 *    resolved target package matches exactly: verified success;
 *  - the tap left the launcher for a different app but the target cannot be verified (wrong
 *    label, package-manager lookup failed, permission/system overlay, or a generic ordinal-only
 *    instruction such as "打开第二个软件"): end the task as unverified (DONE_UNVERIFIED, shown as
 *    "已执行" on phone/web) with a natural "请确认" summary instead of letting the model loop.
 */
object OpenAppTaskCompletionPolicy {
    /** Parsed representation of a pure open-app instruction. */
    data class OpenTarget(
        /** Normalized app name without ordinal / generic suffix, or null when only a package /
         *  generic ordinal was given. */
        val label: String?,
        /** Explicit package name written in the instruction, if any. */
        val explicitPackage: String?,
        /** Generic ordinal-only instruction such as "打开第二个软件" / "打开第2个图标". */
        val generic: Boolean,
    )

    /** Outcome of a successful tap that started on the default launcher. */
    sealed interface Completion {
        /** Not a pure open-app task, or the tap did not leave the launcher for another app. */
        data object NotApplicable : Completion
        /** Foreground app label/package matches the target; safe to report verified success. */
        data class Verified(val summary: String) : Completion
        /**
         * Pure open-app task ended after the launcher tap, but the target could not be verified.
         * Ends the task as DONE_UNVERIFIED with a "请确认" summary (never "未验证").
         */
        data class Unverified(val summary: String) : Completion
    }

    private val LEADING_POLITE = Regex(
        "^(?:请|麻烦(?:你)?|帮我|帮忙|请帮我|请帮忙|麻烦帮我)+\\s*",
    )
    private val OPEN_VERB = Regex("^(?:打开|启动|运行|进入)(?:一下)?\\s*")
    private val ORDINAL_PREFIX = Regex(
        "^(?:第\\s*[0-9零一二三四五六七八九十两]+\\s*(?:个|款)?|[0-9]+\\s*(?:个|款)?|[零一二三四五六七八九十两]+\\s*(?:个|款))\\s*",
    )
    private val TRAILING_APP_SUFFIX = Regex("(?:应用|app|软件)$", RegexOption.IGNORE_CASE)
    private val TRAILING_PUNCTUATION = charArrayOf('。', '．', '.', '！', '!', '？', '?', '，', ',', '；', ';')
    private val QUOTE_CHARS = charArrayOf('「', '」', '『', '』', '“', '”', '‘', '’', '"', '\'', '【', '】', '[', ']')
    private val PACKAGE_TOKEN = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val GENERIC_TARGETS = setOf(
        "应用", "app", "软件", "图标", "程序", "游戏", "应用图标", "软件图标", "app图标", "程序图标",
    )
    private val FOLLOW_UP_CONNECTOR = Regex(
        "(?:并且|然后|接着|随后|之后|同时|" +
            "并(?=打开|启动|关闭|开启|点击|点|查|搜|输入|填|返回|回到|切换|选择|删除|卸载|安装|发送|分享|播放|暂停|拨打|发)|" +
            "再(?=打开|启动|关闭|开启|点击|点|查|搜|输入|填|返回|回到|切换|选择|删除|卸载|安装|发送|分享|播放|暂停|拨)|" +
            "[，,；;：:、])",
    )
    // Unambiguous follow-up actions. Deliberately excludes words that are common parts of app
    // names ("设置", "支付" in 支付宝, "播放" in 播放器, "输入法", "下载").
    private val FOLLOW_UP_ACTION = Regex(
        "(?:搜索|搜一下|搜下|查找|查一下|查下|查询|查看|看看|看一下|关闭|开启|关掉|点击|点一下|点开|长按|" +
            "输入(?!法|框|栏|区)|填入|填写|填到|填进|删除|卸载|安装|登录|登陆|注册|购买|下单|付款|" +
            "发消息|发信息|发红包|打电话|拨号|暂停|停止播放|滑动|滑到|滚动|返回|回到|切换|调整|" +
            "调高|调低|调大|调小|调亮|调暗|调到|调成|改成|改为|静音|截屏|截图|清空|清除|复制|粘贴|" +
            "分享|收藏|关注|点赞|评论|转发|刷新|重命名|保存|提交|确认|取消|打开|启动|进入)",
    )

    /**
     * Parses an instruction that only opens one app. Returns null for anything with follow-up
     * actions, multiple clauses or non-open instructions.
     */
    fun parseOpenTarget(instruction: String): OpenTarget? {
        var text = instruction.trim().trimEnd(*TRAILING_PUNCTUATION).trim()
        if (text.isEmpty() || text.contains('\n')) return null
        text = LEADING_POLITE.replace(text, "").trim()
        val verb = OPEN_VERB.find(text) ?: return null
        text = text.substring(verb.range.last + 1).trim()
        if (text.isEmpty()) return null
        var hadOrdinal = false
        ORDINAL_PREFIX.find(text)?.let { prefix ->
            hadOrdinal = true
            text = text.substring(prefix.range.last + 1).trim()
        }
        if (text.isEmpty()) return if (hadOrdinal) OpenTarget(null, null, generic = true) else null
        text = LaunchAppPolicy.normalizeAppQuery(text)
        if (text.isEmpty()) return if (hadOrdinal) OpenTarget(null, null, generic = true) else null
        if (FOLLOW_UP_CONNECTOR.containsMatchIn(text) || FOLLOW_UP_ACTION.containsMatchIn(text)) return null

        val packageMatch = PACKAGE_TOKEN.find(text)
        val explicitPackage = packageMatch?.value?.trim()?.takeIf { it.isNotEmpty() }
        val labelRaw = if (packageMatch != null) {
            text.removeRange(packageMatch.range)
                .trim()
                .trim(*QUOTE_CHARS, '(', ')', '（', '）', '-', '—', '_', ' ')
                .trim()
        } else {
            text
        }
        if (labelRaw.isNotEmpty() &&
            (FOLLOW_UP_CONNECTOR.containsMatchIn(labelRaw) || FOLLOW_UP_ACTION.containsMatchIn(labelRaw))
        ) {
            return null
        }
        val normalizedLabel = labelRaw.trim()
        if (normalizedLabel.isEmpty()) {
            // "打开 com.example.app" / "打开第二个" (ordinal only) etc.
            return if (explicitPackage != null) {
                OpenTarget(null, explicitPackage, generic = false)
            } else if (hadOrdinal) {
                OpenTarget(null, null, generic = true)
            } else {
                null
            }
        }
        val genericToken = normalizeToken(normalizedLabel)
        if (genericToken in GENERIC_TARGETS) {
            return OpenTarget(null, explicitPackage, generic = true)
        }
        val withoutSuffix = TRAILING_APP_SUFFIX.replace(normalizedLabel, "").trim()
        if (withoutSuffix.isEmpty()) {
            return if (hadOrdinal) OpenTarget(null, explicitPackage, generic = true) else null
        }
        if (withoutSuffix.length > 40) return null
        return OpenTarget(label = withoutSuffix, explicitPackage = explicitPackage, generic = false)
    }

    /**
     * Returns the app label for a pure open-app instruction, or null when the instruction contains
     * anything beyond opening one named app (for example "打开淘宝搜索耳机"), is generic-only, or
     * only names a package.
     */
    fun targetLabel(instruction: String): String? = parseOpenTarget(instruction)?.label

    /**
     * Normalizes an app name for matching: outer quotes, trailing punctuation, whitespace, quote
     * characters, trailing 应用/App/软件 suffix and case are ignored.
     */
    fun normalizeAppName(raw: String): String {
        var text = LaunchAppPolicy.normalizeAppQuery(raw.trim())
        text = text.trimEnd(*TRAILING_PUNCTUATION).trim()
        val built = StringBuilder(text.length)
        for (ch in text) {
            if (!ch.isWhitespace() && ch != '\u00A0' && ch != '\u3000' && ch !in QUOTE_CHARS) built.append(ch)
        }
        val compact = built.toString()
        if (compact.isEmpty()) return ""
        val withoutSuffix = TRAILING_APP_SUFFIX.replace(compact, "")
        return (withoutSuffix.ifEmpty { compact }).lowercase()
    }

    /** True when target and actual labels match after normalization; either may contain the other. */
    fun labelsMatch(targetLabel: String, actualLabel: String): Boolean {
        val target = normalizeAppName(targetLabel)
        val actual = normalizeAppName(actualLabel)
        if (target.isEmpty() || actual.isEmpty()) return false
        return target.contains(actual) || actual.contains(target)
    }

    /** Exact package-name match (trimmed). */
    fun packagesMatch(targetPackage: String, actualPackage: String): Boolean {
        val target = targetPackage.trim()
        val actual = actualPackage.trim()
        return target.isNotEmpty() && target == actual
    }

    /**
     * Queries the installed application label for [packageName]. Returns null on
     * NameNotFoundException or any lookup failure; never throws.
     */
    fun resolveApplicationLabel(packageManager: PackageManager, packageName: String): String? {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return null
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    /**
     * Classifies a successful tap using the instruction text. [afterLabel] is the PackageManager
     * application label resolved for [afterPackage] (null when unavailable/unqueryable);
     * [resolvedTargetPackage] is the package resolved by `launch_app`/launcher entries, if any.
     */
    fun classifyLauncherTap(
        instruction: String,
        tappedLabel: String?,
        beforePackage: String,
        afterPackage: String,
        homePackage: String,
        afterIsLaunchableApp: Boolean = true,
        afterLabel: String? = null,
        resolvedTargetPackage: String? = null,
    ): Completion {
        val target = parseOpenTarget(instruction) ?: return Completion.NotApplicable
        return classifyLauncherTap(
            target = target,
            tappedLabel = tappedLabel,
            beforePackage = beforePackage,
            afterPackage = afterPackage,
            homePackage = homePackage,
            afterIsLaunchableApp = afterIsLaunchableApp,
            afterLabel = afterLabel,
            resolvedTargetPackage = resolvedTargetPackage,
        )
    }

    fun classifyLauncherTap(
        target: OpenTarget,
        tappedLabel: String?,
        beforePackage: String,
        afterPackage: String,
        homePackage: String,
        afterIsLaunchableApp: Boolean = true,
        afterLabel: String? = null,
        resolvedTargetPackage: String? = null,
    ): Completion {
        val home = homePackage.trim()
        val before = beforePackage.trim()
        val after = afterPackage.trim()
        if (home.isEmpty() || before != home) return Completion.NotApplicable
        if (after.isEmpty() || after == before || after == home) return Completion.NotApplicable
        val systemTransient = isSystemTransient(after)
        if (!systemTransient && !afterIsLaunchableApp) return Completion.NotApplicable

        val explicitPackage = target.explicitPackage?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedPackage = resolvedTargetPackage?.trim()?.takeIf { it.isNotEmpty() }
        val tappedLabelMatches = target.label == null ||
            tappedLabel.isNullOrBlank() ||
            labelsMatch(target.label, tappedLabel)
        val labelMatched = !target.generic && target.label != null && !afterLabel.isNullOrBlank() &&
            tappedLabelMatches && labelsMatch(target.label, afterLabel)
        val packageMatched = !target.generic && (
            (explicitPackage != null && packagesMatch(explicitPackage, after)) ||
                (resolvedPackage != null && packagesMatch(resolvedPackage, after))
            )
        val verified = when {
            systemTransient -> false
            target.generic -> false
            explicitPackage != null -> packageMatched
            else -> packageMatched || labelMatched
        }
        if (verified) {
            val display = displayName(afterLabel) ?: displayName(target.label) ?: displayName(tappedLabel)
                ?: displayName(after)
            return Completion.Verified(successSummary(display.orEmpty()))
        }
        val actualForSummary = if (systemTransient) null else afterLabel
        return Completion.Unverified(unverifiedSummary(target.label, actualForSummary, tappedLabel))
    }

    /** Boolean compatibility helper: true only for a verified success. */
    fun isTapOpeningTarget(
        instruction: String,
        tappedLabel: String?,
        beforePackage: String,
        afterPackage: String,
        homePackage: String,
        afterIsLaunchableApp: Boolean = true,
        afterLabel: String? = null,
        resolvedTargetPackage: String? = null,
    ): Boolean = classifyLauncherTap(
        instruction = instruction,
        tappedLabel = tappedLabel,
        beforePackage = beforePackage,
        afterPackage = afterPackage,
        homePackage = homePackage,
        afterIsLaunchableApp = afterIsLaunchableApp,
        afterLabel = afterLabel,
        resolvedTargetPackage = resolvedTargetPackage,
    ) is Completion.Verified

    private fun isSystemTransient(packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        if (pkg.equals("android", ignoreCase = true)) return true
        if (pkg.contains("systemui", ignoreCase = true)) return true
        return ProtectedApps.isSystemDialog(pkg)
    }

    private fun normalizeToken(raw: String): String =
        raw.filterNot { it.isWhitespace() || it == '\u00A0' || it == '\u3000' || it in QUOTE_CHARS }
            .trimEnd(*TRAILING_PUNCTUATION)
            .lowercase()

    private fun displayName(raw: String?): String? {
        val text = raw?.let { LaunchAppPolicy.normalizeAppQuery(it) }?.trim().orEmpty()
        return text.takeIf { it.isNotEmpty() }?.take(40)
    }

    fun successSummary(label: String): String {
        val clean = displayName(label).orEmpty().ifEmpty { "应用" }
        return "已打开「$clean」"
    }

    /** Natural user-confirmation summary for an unverified pure open-app tap (no "未验证" wording). */
    fun unverifiedSummary(targetLabel: String?, actualLabel: String?, tappedLabel: String? = null): String {
        val target = displayName(targetLabel) ?: displayName(tappedLabel)
        val actual = displayName(actualLabel)
        return when {
            target != null && actual != null && !labelsMatch(target, actual) ->
                "已尝试打开「${target.take(20)}」，当前为「${actual.take(20)}」，请确认"
            target != null -> "已尝试打开「${target.take(20)}」，请确认"
            actual != null -> "已尝试打开「${actual.take(20)}」，请确认"
            else -> "已打开应用，请确认"
        }
    }
}
