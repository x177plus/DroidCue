package dev.droidcue.app.agent

import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Pure helper for `launch_app` arguments, application-name resolution and target-package safety.
 *
 * The Android launcher query is isolated in [launcherEntries]; matching and resolution stay
 * JVM-testable and are shared with the Live tool bridge so bridge-side checks and execution-time
 * checks resolve the same final package (which then feeds WeChat/sensitive-app protection).
 */
object LaunchAppPolicy {
    const val TOOL_NAME = "launch_app"
    const val NEEDS_ARG_ERROR = "launch_app 需要 package 或 app 至少一个非空参数"
    /** M5-06: fixed persistable error template; never echoes raw/dequoted model arguments. */
    const val UNVERIFIED_ERROR_MESSAGE = "找不到或无法唯一确定目标应用，未执行动作（未验证应用信息已隐藏）"
    /** M5-06: fixed template for duplicate-name launch failure; never includes raw query text. */
    const val AMBIGUOUS_APP_SAFE_MESSAGE = "匹配到多个同名应用，无法唯一确定目标应用，未执行动作（应用查询文本已隐藏）"

    data class Entry(val packageName: String, val label: String)
    data class Args(val packageName: String?, val appName: String?)

    sealed interface Match {
        data class Unique(val packageName: String) : Match
        data object NotFound : Match
        data class Ambiguous(val packages: List<String>) : Match
    }

    sealed interface TargetResolution {
        data class Resolved(
            /** Safety/execution target: may keep an unmatched explicit package for safety checks. */
            val packageName: String,
            val appName: String? = null,
            /**
             * M-07: only a system/installed-package verified canonical package reaches audit/logs;
             * null means unresolved/ambiguous and callers must substitute the fixed `unknown` token.
             */
            val auditPackage: String? = packageName,
        ) : TargetResolution
        data class Failed(
            val message: String,
            /** M5-06: fixed, argument-free message safe for persistence/audit. */
            val safeMessage: String = message,
        ) : TargetResolution
    }

    /** Decision for a local/text-plan "打开 X" command: launch, toggle fallback, or explicit failure. */
    sealed interface OpenCommandDecision {
        data class Launch(val packageName: String) : OpenCommandDecision
        data object ToggleFallback : OpenCommandDecision
        data class Failed(
            val code: String,
            val message: String,
            /** M5-06: fixed persistable template that never echoes the raw user/model query. */
            val safeMessage: String = message,
        ) : OpenCommandDecision
    }

    private fun trimmedString(args: JsonObject, key: String): String? =
        (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    fun parse(args: JsonObject): Args? {
        val pkg = trimmedString(args, "package")
        val app = trimmedString(args, "app")
        if (pkg == null && app == null) return null
        return Args(pkg, app)
    }

    fun semanticError(args: JsonObject): String? = if (parse(args) == null) NEEDS_ARG_ERROR else null

    private val QUOTE_PAIRS = listOf(
        "「" to "」", "『" to "』", "“" to "”", "‘" to "’", "\"" to "\"", "'" to "'", "【" to "】", "[" to "]",
    )

    /** M2/L1: consistent outer-quote normalization for app names, package queries and plan targets. */
    fun normalizeAppQuery(raw: String): String {
        var text = raw.trim()
        var changed = true
        while (changed && text.length >= 2) {
            changed = false
            for ((open, close) in QUOTE_PAIRS) {
                if (text.startsWith(open) && text.endsWith(close) && text.length >= open.length + close.length) {
                    text = text.substring(open.length, text.length - close.length).trim()
                    changed = true
                    break
                }
            }
        }
        return text
    }

    /**
     * Common user/model aliases for launcher labels that differ from the system display name
     * (e.g. OEM system browser labelled just「浏览器」). Aliases are consulted only when the exact
     * query matches no installed launcher entry, so exact labels/packages always win and a unique
     * match is still required.
     */
    private val APP_QUERY_ALIASES: Map<String, List<String>> = mapOf(
        "华为浏览器" to listOf("浏览器"),
        "系统浏览器" to listOf("浏览器"),
        "默认浏览器" to listOf("浏览器"),
        "系统天气" to listOf("天气"),
        "自带天气" to listOf("天气"),
        "天气软件" to listOf("天气"),
        "天气应用" to listOf("天气"),
        "闹钟" to listOf("时钟"),
        "系统时钟" to listOf("时钟"),
        "时钟应用" to listOf("时钟"),
        "便签" to listOf("备忘录"),
        "笔记" to listOf("备忘录"),
        "记事本" to listOf("备忘录"),
        "通讯录" to listOf("联系人"),
        "短信" to listOf("信息"),
        "相册" to listOf("图库"),
        "录音" to listOf("录音机"),
        "导航" to listOf("地图"),
        // OrbDrop: 中文系统标签是「OrbDrop 遨桌」，英文系统标签是「OrbDrop」。
        // 语音/DroidCue 说「打开遨桌」或「打开OrbDrop」都应能唯一解析到同一应用。
        "遨桌" to listOf("OrbDrop 遨桌", "OrbDrop"),
        "orbdrop" to listOf("OrbDrop 遨桌", "OrbDrop"),
        "orbdrop遨桌" to listOf("OrbDrop 遨桌", "OrbDrop"),
    )

    /** Case-insensitive exact match on launcher label or package name; distinct packages count. */
    fun matchEntries(query: String, entries: List<Entry>): Match {
        val wanted = normalizeAppQuery(query)
        if (wanted.isEmpty()) return Match.NotFound
        fun exact(target: String): List<String> = entries.mapNotNull { entry ->
            val pkg = entry.packageName.trim()
            val label = entry.label.trim()
            if (pkg.isNotEmpty() && (label.equals(target, ignoreCase = true) || pkg.equals(target, ignoreCase = true))) {
                pkg
            } else {
                null
            }
        }.distinct().sorted()
        var packages = exact(wanted)
        if (packages.isEmpty()) {
            val aliases = APP_QUERY_ALIASES[wanted] ?: APP_QUERY_ALIASES.entries
                .firstOrNull { it.key.equals(wanted, ignoreCase = true) }?.value
            if (aliases != null) {
                // 一个别名可能对应不同系统语言下的标签（如 OrbDrop / OrbDrop 遨桌）；
                // 只保留实际安装的唯一包名，多个不同包名仍按歧义处理，不猜测启动目标。
                packages = aliases.flatMap { exact(it) }.distinct().sorted()
            }
        }
        return when (packages.size) {
            0 -> Match.NotFound
            1 -> Match.Unique(packages.single())
            else -> Match.Ambiguous(packages)
        }
    }

    fun notFoundMessage(appName: String): String = "找不到应用『${normalizeAppQuery(appName)}』"

    fun ambiguousMessage(appName: String, packages: List<String>): String =
        "匹配到多个应用『${normalizeAppQuery(appName)}』，请提供包名（候选：${packages.joinToString("、")}）"

    /** L1: explicit packages only match package names (never labels); exact wins over unique CI match. */
    fun matchPackageEntries(query: String, entries: List<Entry>): Match {
        val wanted = normalizeAppQuery(query)
        if (wanted.isEmpty()) return Match.NotFound
        val packages = entries.map { it.packageName.trim() }.filter { it.isNotEmpty() }.distinct()
        val exact = packages.filter { it == wanted }
        if (exact.size == 1) return Match.Unique(exact.single())
        if (exact.size > 1) return Match.Ambiguous(exact.sorted())
        val matched = packages.filter { it.equals(wanted, ignoreCase = true) }.distinct()
        return when (matched.size) {
            0 -> Match.NotFound
            1 -> Match.Unique(matched.single())
            else -> Match.Ambiguous(matched.sorted())
        }
    }

    /**
     * L1: canonicalize an explicit package against launcher entries. Exact match wins; a unique
     * case-insensitive match returns the system package spelling; no match keeps the input so
     * packages without a launcher activity (e.g. system components) stay compatible.
     */
    fun normalizePackage(packageName: String, entries: List<Entry>): String {
        val input = packageName.trim()
        if (input.isEmpty()) return input
        return when (val match = matchPackageEntries(input, entries)) {
            is Match.Unique -> match.packageName
            Match.NotFound, is Match.Ambiguous -> input
        }
    }

    /**
     * M-07: returns the canonical package only when the system-provided launcher entries prove it
     * matches an installed package; unmatched/ambiguous model input returns null so callers never
     * treat raw model arguments as verified audit targets.
     */
    fun verifiedPackage(packageName: String, entries: List<Entry>): String? {
        val input = packageName.trim()
        if (input.isEmpty()) return null
        return when (val match = matchPackageEntries(input, entries)) {
            is Match.Unique -> match.packageName
            Match.NotFound, is Match.Ambiguous -> null
        }
    }

    /**
     * M2: "打开 X" local/text-plan rule. An ambiguous launcher match must fail explicitly instead
     * of silently degrading into toggling a same-named switch; NotFound keeps the legacy toggle
     * fallback; Unique launches the resolved package.
     */
    fun decideOpenCommand(query: String, match: Match): OpenCommandDecision = when (match) {
        is Match.Unique -> OpenCommandDecision.Launch(match.packageName)
        Match.NotFound -> OpenCommandDecision.ToggleFallback
        is Match.Ambiguous -> OpenCommandDecision.Failed(
            "ambiguous_app",
            ambiguousMessage(query, match.packages),
            safeMessage = AMBIGUOUS_APP_SAFE_MESSAGE,
        )
    }

    /** M3: repair navigation rejects DroidCue's own package after direct/name resolution, before launch. */
    fun resolveForRepair(args: JsonObject, entries: List<Entry>, selfPackage: String): TargetResolution {
        val resolved = resolve(args, entries)
        if (resolved is TargetResolution.Resolved &&
            selfPackage.isNotBlank() &&
            resolved.packageName == selfPackage.trim()
        ) {
            return TargetResolution.Failed("AI 修复拒绝启动 DroidCue 自身应用（${resolved.packageName}）")
        }
        return resolved
    }

    /** Resolves arguments against launcher entries; an explicit `package` wins when both are given. */
    fun resolve(args: JsonObject, entries: List<Entry>): TargetResolution {
        val parsed = parse(args) ?: return TargetResolution.Failed(NEEDS_ARG_ERROR)
        parsed.packageName?.let { raw ->
            // Execution keeps the normalized/raw package for safety rules (e.g. WeChat hard list),
            // while audit attribution only accepts the system-verified canonical package.
            return TargetResolution.Resolved(
                packageName = normalizePackage(raw, entries),
                appName = null,
                auditPackage = verifiedPackage(raw, entries),
            )
        }
        val appName = parsed.appName!!
        return when (val match = matchEntries(appName, entries)) {
            is Match.Unique -> TargetResolution.Resolved(
                packageName = match.packageName,
                appName = normalizeAppQuery(appName),
                auditPackage = match.packageName,
            )
            Match.NotFound -> TargetResolution.Failed(
                notFoundMessage(appName),
                safeMessage = UNVERIFIED_ERROR_MESSAGE,
            )
            is Match.Ambiguous -> TargetResolution.Failed(
                ambiguousMessage(appName, match.packages),
                safeMessage = UNVERIFIED_ERROR_MESSAGE,
            )
        }
    }

    /** Queries launcher activities; any failure fails closed to an empty entry list. */
    fun launcherEntries(packageManager: PackageManager): List<Entry> = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        packageManager.queryIntentActivities(intent, 0).mapNotNull { info ->
            val activity = info.activityInfo ?: return@mapNotNull null
            val label = runCatching { info.loadLabel(packageManager)?.toString()?.trim().orEmpty() }
                .getOrDefault("")
            Entry(activity.packageName, label)
        }.distinctBy { it.packageName + "|" + it.label }
    }.getOrDefault(emptyList())

    fun matchByPackageManager(packageManager: PackageManager, query: String): Match =
        matchEntries(query, launcherEntries(packageManager))
}
