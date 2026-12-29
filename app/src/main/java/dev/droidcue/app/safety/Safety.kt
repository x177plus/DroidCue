package dev.droidcue.app.safety

import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.WorkflowPolicy

/**
 * M-07: audit/log target sanitizer. Only verified canonical packages (or system-read foreground
 * packages) may be exported; raw model arguments are converted to the fixed `unknown` token.
 */
object AuditTargetPolicy {
    const val UNKNOWN: String = "unknown"

    fun forStorage(actionType: String, targetApp: String?): String {
        val trimmed = targetApp?.trim().orEmpty()
        if (trimmed.isEmpty()) return UNKNOWN
        if (actionType == "launch_app" && !trimmed.matches(Regex("^[A-Za-z0-9._]+$"))) {
            return UNKNOWN
        }
        return trimmed
    }

    fun verifiedOrUnknown(verifiedPackage: String?): String =
        verifiedPackage?.trim()?.takeIf { it.isNotEmpty() && it.matches(Regex("^[A-Za-z0-9._]+$")) }
            ?: UNKNOWN
}

object ProtectedApps {
    /** Hard-coded: never read, screenshot, launch, or inject into WeChat in this version. */
    val HARD_PROTECTED: Set<String> = setOf("com.tencent.mm")

    /** Ordinary sensitive apps: automation is blocked unless the user handles the step. */
    val SENSITIVE: Set<String> = setOf(
        "com.eg.android.AlipayGphone",
        "com.unionpay",
        "com.chinamworld.main",
        "com.icbc",
        "com.android.bankabc",
        "com.cmbchina.ccd.pluto.cmbActivity",
        "com.google.android.apps.authenticator2",
        "com.microsoft.authenticator",
        "com.xiaomi.account",
        "com.huawei.wallet",
        "com.huawei.hms.wallet",
        "com.miui.wallet",
        "com.coloros.wallet",
        "com.oppo.wallet",
        "com.samsung.android.spay",
        "com.paypal.android.p2pmobile",
    )

    fun isHardProtected(packageName: String?): Boolean = packageName != null && packageName in HARD_PROTECTED

    fun isSensitive(packageName: String?): Boolean = packageName != null && packageName in SENSITIVE

    fun isProtectedUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.trim().lowercase()
        return lower.startsWith("weixin://") || lower.startsWith("wechat://") ||
            lower.contains("com.tencent.mm")
    }

    val SYSTEM_DIALOG_PACKAGES: Set<String> = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.permissioncontroller",
        "com.samsung.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.huawei.packageinstaller",
        "com.hihonor.packageinstaller",
        "com.coloros.packageinstaller",
    )

    fun isSystemDialog(packageName: String?): Boolean =
        packageName != null && SYSTEM_DIALOG_PACKAGES.any { it.equals(packageName.trim(), ignoreCase = true) }

    fun displayName(packageName: String?): String = when (packageName) {
        "com.tencent.mm" -> "微信"
        "com.android.settings" -> "设置"
        "com.android.deskclock" -> "时钟"
        "com.google.android.deskclock" -> "时钟"
        "com.android.mms" -> "短信"
        "com.android.chrome" -> "Chrome"
        else -> packageName ?: "当前应用"
    }
}

enum class RiskLevel(val label: String) {
    NONE("只读"),
    CAUTION("需确认"),
    SEND("发送"),
    DELETE("删除"),
    MONEY("支付"),
    SECURITY("安全设置"),
    CHANGE("修改设置"),
}

data class RiskAssessment(
    val level: RiskLevel,
    val reason: String,
    val mustConfirm: Boolean,
    val hardProtected: Boolean = false,
    /**
     * B2: every risk category matched by the combined action/target text. [level] stays the
     * highest-priority category for display, but confirmation and approvals must consider every
     * matched category (e.g. a send action mentioning an account is both SEND and SECURITY).
     */
    val matchedRisks: Set<RiskLevel> = emptySet(),
) {
    /** All matched categories, falling back to [level] for manually constructed assessments. */
    val allRisks: Set<RiskLevel>
        get() = when {
            matchedRisks.isNotEmpty() -> matchedRisks
            level == RiskLevel.NONE -> emptySet()
            else -> setOf(level)
        }

    /**
     * Stable key covering every matched category (not only the highest display level), used by
     * confirmation signatures/fingerprints so a lower-risk approval can never be reused for a
     * multi-category action.
     */
    val riskSignature: String
        get() = allRisks.sortedBy { it.ordinal }.joinToString(",") { it.name }
            .ifBlank { RiskLevel.NONE.name }
}

/**
 * Shared risk-label rule for Agent / Live / Workflow / Repeat execution paths (FR-D11 review B1).
 *
 * A control may carry its destructive meaning in a secondary field (e.g. visible text "确定" with
 * contentDescription "删除"). Risk assessment, approval and dispatch re-checks must therefore
 * consider the control's text, description, hint, labelHint AND the effective accepting target
 * label together — never only the display-priority label. Approval identities already carry every
 * field via [elementIdentity]; this keeps the risk level derived from the same complete set.
 */
object RiskTextPolicy {
    fun join(vararg parts: String?): String =
        parts.asSequence()
            .mapNotNull { part ->
                part?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() }
            }
            .distinct()
            .joinToString(" ")

    fun element(text: String?, description: String?, hint: String?, labelHint: String?): String =
        join(text, description, hint, labelHint)

    fun target(checkable: Boolean, vararg parts: String?): String {
        val base = join(*parts)
        return if (checkable) join(base, "开关") else base
    }
}

class SafetyGate {
    fun assess(
        actionSummary: String,
        targetText: String,
        targetPackage: String?,
        settings: AppSettings,
        policy: WorkflowPolicy? = null,
        readOnly: Boolean = false,
    ): RiskAssessment {
        if (ProtectedApps.isHardProtected(targetPackage) || ProtectedApps.isProtectedUrl(actionSummary) ||
            ProtectedApps.isProtectedUrl(targetText)
        ) {
            return RiskAssessment(
                RiskLevel.SECURITY,
                "命中硬保护名单：微信（com.tencent.mm）",
                mustConfirm = false,
                hardProtected = true,
                matchedRisks = setOf(RiskLevel.SECURITY),
            )
        }
        if (ProtectedApps.isSensitive(targetPackage)) {
            return RiskAssessment(
                RiskLevel.SECURITY,
                "普通敏感 App 默认禁止自动操作，请交给自己处理",
                mustConfirm = false,
                matchedRisks = setOf(RiskLevel.SECURITY),
            )
        }
        if (readOnly) {
            return RiskAssessment(RiskLevel.NONE, "只读或导航操作", mustConfirm = false)
        }
        val haystack = "$actionSummary $targetText".lowercase()
        val matched = linkedSetOf<RiskLevel>()
        if (containsAny(haystack, MONEY_WORDS)) matched += RiskLevel.MONEY
        if (containsAny(haystack, DELETE_WORDS)) matched += RiskLevel.DELETE
        if (containsAny(haystack, SECURITY_WORDS)) matched += RiskLevel.SECURITY
        if (containsAny(haystack, SEND_WORDS)) matched += RiskLevel.SEND
        if (containsAny(haystack, CHANGE_WORDS)) matched += RiskLevel.CHANGE
        // Display priority is preserved, but every matched category contributes its own
        // confirmation requirement (B2: a secondary field must not bypass an enabled prompt).
        val level = matched.firstOrNull() ?: RiskLevel.NONE
        val mustConfirm = matched.any { categoryRequiresConfirmation(it, policy, settings) }
        val reason = when (level) {
            RiskLevel.NONE -> "只读或低风险操作"
            RiskLevel.CAUTION -> "无法可靠识别操作对象，必须由你在手机上手动确认"
            RiskLevel.MONEY -> "涉及支付、下单或转账，必须由你在手机上手动确认"
            RiskLevel.DELETE -> "涉及删除或清空，必须由你在手机上手动确认"
            RiskLevel.SEND -> "涉及发送消息、提交或分享，必须由你在手机上手动确认"
            RiskLevel.SECURITY -> "涉及账号、权限或安全设置，必须由你在手机上手动确认"
            RiskLevel.CHANGE -> "会修改系统或应用设置，需由你确认"
        }
        return RiskAssessment(level, reason, mustConfirm, matchedRisks = matched)
    }

    /**
     * B-01: current-policy confirmation rule for one risk category. Replay/repair paths must
     * recompute every category of a persisted risk floor with this rule instead of trusting an
     * old `mustConfirm` boolean computed under a different workflow policy / settings snapshot.
     */
    fun categoryRequiresConfirmation(
        category: RiskLevel,
        policy: WorkflowPolicy?,
        settings: AppSettings,
    ): Boolean = when (category) {
        RiskLevel.NONE, RiskLevel.CAUTION -> false
        RiskLevel.MONEY, RiskLevel.DELETE -> true
        RiskLevel.SEND -> policy?.let { !it.sendGranted } ?: settings.confirmSend
        RiskLevel.SECURITY -> policy?.let { !it.securityGranted } ?: settings.confirmSecurity
        RiskLevel.CHANGE -> policy?.let { !it.changeGranted } ?: settings.confirmChange
    }

    private fun containsAny(text: String, words: List<String>): Boolean = words.any { text.contains(it) }

    companion object {
        private val MONEY_WORDS = listOf("支付", "付款", "转账", "下单", "购买", "充值", "结算", "确认支付", "pay", "purchase", "checkout", "transfer")
        private val DELETE_WORDS = listOf(
            "删除", "清空", "清除", "移除", "卸载", "抹掉", "重置",
            "delete", "remove", "clear all", "uninstall", "erase", "reset",
        )
        private val SECURITY_WORDS = listOf("密码", "验证码", "权限", "绑定", "解绑", "账号", "登录", "安全", "password", "permission", "account", "security")
        private val SEND_WORDS = listOf("发送", "提交", "发表", "回复", "分享", "发邮件", "发短信", "send", "submit", "reply", "share")
        private val CHANGE_WORDS = listOf("开启", "关闭", "修改", "闹钟", "勿扰", "亮度", "开关", "切换", "修改设置", "系统设置", "enable", "disable", "toggle", "alarm", "brightness", "dnd")
    }
}
