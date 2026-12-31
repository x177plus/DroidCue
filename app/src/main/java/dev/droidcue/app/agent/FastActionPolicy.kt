package dev.droidcue.app.agent

import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.safety.ProtectedApps

/**
 * Decides whether an ordinary, unconfirmed action can be dispatched immediately from the model's
 * observation without a second pre-dispatch screen capture/fingerprint comparison.
 *
 * Security/permission/install dialogs are excluded so their prompts still get a fresh pre-dispatch
 * verification (with countdown normalization). High-risk actions are gated by the caller through
 * risk level / confirmation state.
 */
internal object FastActionPolicy {
    private val SENSITIVE_PACKAGE_HINTS = listOf(
        "permissioncontroller",
        "packageinstaller",
        "frameworkui",
    )
    private val SENSITIVE_LABEL_TERMS = listOf(
        "权限", "授权", "允许", "禁止", "密码", "验证码", "安全", "绑定", "解绑", "登录", "账户", "账号",
        "permission", "allow", "deny", "grant", "password", "security", "login",
    )

    fun canFastDispatch(snapshot: UiSnapshot): Boolean = !isSecurityBoundaryPage(snapshot)

    internal fun isSecurityBoundaryPage(snapshot: UiSnapshot): Boolean {
        val packages = listOf(snapshot.packageName) + snapshot.windowPackages
        if (packages.any { pkg ->
                ProtectedApps.isSystemDialog(pkg) ||
                    SENSITIVE_PACKAGE_HINTS.any { hint -> pkg.lowercase().contains(hint) }
            }
        ) return true
        val labels = snapshot.elements.asSequence()
            .filter { it.source != "ocr" }
            .map { it.readableName.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toList()
        val hasAllow = labels.any { it.startsWith("允许") || it == "allow" || it == "grant" }
        val hasDeny = labels.any { it.startsWith("禁止") || it == "deny" || it == "拒绝" }
        if (hasAllow && hasDeny) return true
        return labels.any { label ->
            label.length <= 40 && SENSITIVE_LABEL_TERMS.any { term -> label.contains(term) }
        }
    }
}
