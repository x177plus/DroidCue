package dev.droidcue.app.safety

data class ScreenBlock(
    val code: String,
    val packageName: String,
    val message: String,
)

/** Tri-state screenshot capability of a page: allowed, blocked by FLAG_SECURE, or not yet probed. */
enum class SecureScreenState {
    ALLOWED,
    SECURE_BLOCKED,
    UNPROBED,
}

/** Three-state result of scanning visible windows for password/OTP fields (H4/H5). */
enum class FieldScanState {
    CLEAN,
    SENSITIVE,
    /** Budget exhausted or a visible app window could not be read: fail closed. */
    UNKNOWN,
}

/**
 * Pure safety checks shared by the accessibility snapshot path and the Live frame loop.
 * Lock screen, hard-protected apps and sensitive apps are blocked before any tree read,
 * screenshot or model upload. DroidCue's own UI is readable/operable; its key/credential controls
 * are handled by [SelfAppSafetyPolicy] instead of blocking the whole self screen.
 */
object ScreenAccessPolicy {
    const val CODE_DEVICE_LOCKED = "device_locked"
    const val CODE_SELF_APP = "self_app"
    const val CODE_PROTECTED = "protected_app"
    const val CODE_SENSITIVE = "sensitive_app"
    const val CODE_SYSTEM_DIALOG = "system_dialog"
    const val CODE_SECURE_BLOCKED = "secure_blocked"
    const val CODE_SCAN_INCOMPLETE = "sensitive_scan_incomplete"

    /**
     * Canonical wording for an incomplete sensitive-field scan: explains that the screen may still
     * be loading/transitioning or some controls are unreadable, instead of implying a password form
     * was detected. Keep all call sites on this single message.
     */
    const val SCAN_INCOMPLETE_MESSAGE =
        "当前界面仍在加载/切换或部分控件无法读取，无法确认是否存在密码或验证码输入框，已暂停操作；请等待界面加载完成后再试。"

    /**
     * H5: explicit FLAG_SECURE / password-surface facts carried by an observation. Every
     * automation collection point must stop immediately on an explicit security error, while a
     * plain screenshot API failure (secureProbed=false, secureBlocked=false) remains UNPROBED and
     * is kept separate from a secure window.
     */
    fun explicitSecurityBlock(
        hasSensitiveField: Boolean,
        sensitiveScanIncomplete: Boolean,
        secureBlocked: Boolean,
    ): ScreenBlock? = when {
        hasSensitiveField -> ScreenBlock(
            code = "password_field",
            packageName = "",
            message = "当前页面包含密码或验证码输入框，已暂停执行",
        )
        sensitiveScanIncomplete -> ScreenBlock(
            code = CODE_SCAN_INCOMPLETE,
            packageName = "",
            message = SCAN_INCOMPLETE_MESSAGE,
        )
        secureBlocked -> ScreenBlock(
            code = CODE_SECURE_BLOCKED,
            packageName = "",
            message = "当前页面禁止截屏（FLAG_SECURE），自动化已停止并交给你处理",
        )
        else -> null
    }

    /** First visible system permission/install dialog package, or null. Shared by all executors (H17). */
    fun systemDialogPackage(activePackage: String, windowPackages: List<String>): String? =
        (listOf(activePackage) + windowPackages).firstOrNull { ProtectedApps.isSystemDialog(it) }

    /** M4: polling helpers return a Blocked/needs_user result when a system dialog is visible. */
    fun systemDialogBlock(activePackage: String, windowPackages: List<String>): ScreenBlock? =
        systemDialogPackage(activePackage, windowPackages)?.let { pkg ->
            ScreenBlock(
                code = CODE_SYSTEM_DIALOG,
                packageName = pkg,
                message = "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，已暂停等待并交给你处理。",
            )
        }

    fun blockReason(
        deviceLocked: Boolean,
        activePackage: String,
        windowPackages: List<String>,
        selfPackage: String? = null,
    ): ScreenBlock? {
        if (deviceLocked) {
            return ScreenBlock(
                code = CODE_DEVICE_LOCKED,
                packageName = activePackage,
                message = "设备已锁屏，DroidCue 已暂停读取画面、界面与操作。",
            )
        }
        val packages = buildList {
            if (activePackage.isNotBlank()) add(activePackage)
            addAll(windowPackages)
        }
        packages.firstOrNull { ProtectedApps.isHardProtected(it) }?.let { pkg ->
            return ScreenBlock(
                code = CODE_PROTECTED,
                packageName = pkg,
                message = "微信（$pkg）在硬保护名单中，不读取、不截图、不操作",
            )
        }
        packages.firstOrNull { ProtectedApps.isSensitive(it) }?.let { pkg ->
            return ScreenBlock(
                code = CODE_SENSITIVE,
                packageName = pkg,
                message = "${ProtectedApps.displayName(pkg)} 属于敏感 App，默认禁止自动读取与操作，请交给自己处理",
            )
        }
        // DroidCue's own UI is readable and operable like any other app. Secret/key controls are
        // filtered by SelfAppSafetyPolicy instead of blocking the whole self screen.
        return null
    }

    /** Expanded password/OTP field detection (hint/text/description/viewId + isPassword). */
    fun isSensitiveField(
        isPassword: Boolean,
        isEditable: Boolean,
        hint: String = "",
        text: String = "",
        description: String = "",
        viewId: String = "",
    ): Boolean {
        if (isPassword) return true
        if (!isEditable) return false
        if (listOf(hint, text, description).any { it.isNotBlank() && containsSensitivePhrase(it) }) return true
        return isSensitiveViewId(viewId)
    }

    private val SENSITIVE_PHRASES_ZH = listOf(
        "验证码", "校验码", "动态码", "动态密码", "密码", "口令", "支付密码",
    )
    private val SENSITIVE_PHRASES_ASCII = Regex(
        "(?<![a-z0-9])(otp|one[- ]time(?:[- ]?(?:code|password|pin))?|verification(?:[ _]code)?|passcode|password|passwd)(?![a-z0-9])",
    )
    private val SENSITIVE_ID_TOKENS = setOf(
        "otp", "password", "passwd", "pwd", "passcode", "vcode", "pin",
        "verifycode", "verificationcode", "onetime",
    )
    private val SENSITIVE_ID_PAIRS = setOf(
        "verify_code", "verification_code", "one_time", "sms_code", "auth_code",
    )

    private fun containsSensitivePhrase(value: String): Boolean {
        val lower = value.lowercase()
        if (SENSITIVE_PHRASES_ZH.any { lower.contains(it) }) return true
        return SENSITIVE_PHRASES_ASCII.containsMatchIn(lower)
    }

    private fun isSensitiveViewId(viewId: String): Boolean {
        val raw = viewId.trim()
        if (raw.isEmpty()) return false
        // Resource name part only (e.g. com.app:id/et_otp -> et_otp); avoids package-name matches
        // such as a package containing "hotpot" being treated as an OTP field.
        val name = raw.substringAfterLast('/').substringAfterLast(':')
        if (name.isEmpty()) return false
        val lower = name.lowercase()
        if (SENSITIVE_PHRASES_ASCII.containsMatchIn(lower)) return true
        if (containsSensitivePhrase(lower)) return true
        // Split camelCase (etOtpCode -> et, otp, code; inputPassword -> input, password) in addition
        // to non-alphanumeric separators; keep "hotpot" as one token so it is never mistaken for OTP.
        val camelTokens = name.split(Regex("[^A-Za-z0-9]+"))
            .flatMap { part -> part.split(CAMEL_BOUNDARY).filter { it.isNotEmpty() } }
            .map { it.lowercase() }
            .filter { it.isNotEmpty() }
        val tokens = camelTokens.ifEmpty { lower.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() } }
        if (tokens.any { it in SENSITIVE_ID_TOKENS }) return true
        if (tokens.size == 1) {
            val token = tokens[0]
            if (token.startsWith("otp") || token.startsWith("password") || token.startsWith("passwd") ||
                token.startsWith("passcode") || token.startsWith("vcode") ||
                token.startsWith("verifycode") || token.startsWith("verificationcode") ||
                token.startsWith("onetime")
            ) return true
        }
        for (i in 0 until tokens.size - 1) {
            if ("${tokens[i]}_${tokens[i + 1]}" in SENSITIVE_ID_PAIRS) return true
        }
        return false
    }

    private val CAMEL_BOUNDARY = Regex(
        "(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|(?<=[A-Za-z])(?=[0-9])|(?<=[0-9])(?=[A-Za-z])",
    )

    /**
     * Whether an approved foreground dialog fallback should return to the previously active app.
     * Never restores protected/sensitive packages or when the dialog did not leave its own UI.
     */
    fun shouldRestorePreviousApp(
        beforePackage: String?,
        currentPackage: String?,
        selfPackage: String?,
    ): Boolean {
        if (beforePackage.isNullOrBlank() || currentPackage.isNullOrBlank() || selfPackage.isNullOrBlank()) return false
        if (currentPackage != selfPackage) return false
        if (beforePackage == selfPackage) return false
        if (ProtectedApps.isHardProtected(beforePackage) || ProtectedApps.isSensitive(beforePackage)) return false
        return true
    }
}

/**
 * Identity of the foreground keyguard window used to enter lock credentials (H4). Only a system
 * keyguard component with system identity may receive injected unlock input.
 */
data class LockWindowIdentity(
    val packageName: String,
    val windowId: Int,
    val uid: Int,
    val isSystemApp: Boolean,
    val platformSigned: Boolean,
    val className: String? = null,
    /** Class names of VISIBLE device credential-input controls observed in this keyguard window. */
    val credentialControlClasses: Set<String> = emptySet(),
    /** Resource ids of VISIBLE device credential-input controls observed in this keyguard window. */
    val credentialViewIds: Set<String> = emptySet(),
    /** Visible SIM PIN/PUK unlock evidence: excludes the whole window from device unlock entry. */
    val simCredentialDetected: Boolean = false,
    /** Number of top-most visible device credential input subtrees (must be exactly one). */
    val credentialSubtreeCount: Int = 1,
)

/** Binds an unlock attempt to the exact keyguard window validated when it started. */
data class LockWindowBinding(val packageName: String, val windowId: Int)

/**
 * Lock-screen window validation for the dedicated unlock injection path (H4).
 *
 * Package-name heuristics (contains "keyguard"/"lockscreen", com.android.settings, etc.) are
 * deliberately gone: a normal app could choose such a package name. A window is accepted only when
 * its package is an explicit system keyguard component AND package-manager evidence proves system
 * identity (FLAG_SYSTEM plus system UID or platform signature). The attempt is bound to one
 * concrete window id so a window swap mid-PIN is rejected.
 */
object UnlockWindowPolicy {
    private val KEYGUARD_PACKAGES = setOf(
        "com.android.systemui",
        "com.android.keyguard",
        "com.huawei.keyguard",
        "com.miui.keyguard",
        "com.oplus.keyguard",
        "com.coloros.keyguard",
        "com.samsung.android.keyguard",
        "com.vivo.keyguard",
        "com.bbk.keyguard",
    )

    fun isTrustedKeyguardWindow(window: LockWindowIdentity?): Boolean {
        if (window == null) return false
        val pkg = window.packageName.trim().lowercase()
        if (pkg.isEmpty() || pkg !in KEYGUARD_PACKAGES) return false
        if (window.windowId < 0) return false
        if (!window.isSystemApp) return false
        // System UID (1000) or platform signature proves the component belongs to the OS image.
        if (window.uid != 1000 && !window.platformSigned) return false
        return true
    }

    private val CREDENTIAL_CLASS_TOKENS = listOf(
        "pinview", "pinentry", "pinpad", "patternview", "lockpattern", "bouncer",
        "passwordentry", "keyguardpin", "keyguardpattern", "keyguardpassword",
        "confirm_lock", "numericpin", "pininput",
    )
    private val CREDENTIAL_ID_TOKENS = listOf(
        "pin_view", "pinview", "pin_entry", "pinentry", "pin_code", "pinpad",
        "numeric_pin", "numericpin", "pattern_view", "patternview", "lock_pattern",
        "lockpattern", "bouncer", "confirm_lock", "password_entry", "passwordentry",
        "keyguard_pin", "keyguard_pattern", "keyguard_password",
    )
    private val PATTERN_TOKENS = listOf("pattern")
    private val PIN_TOKENS = listOf("pin", "password", "bouncer", "confirm_lock")
    private val NON_CREDENTIAL_CLASS_TOKENS = listOf(
        "notification", "shade", "clock", "launcher", "recents", "statusbar", "quick_settings",
    )
    private val SIM_CREDENTIAL_TOKENS = listOf("sim_pin", "simpin", "sim_puk", "simpuk", "puk", "subscriber", "iccid")

    private fun isSimCredentialValue(value: String): Boolean {
        val lower = value.trim().lowercase()
        if (lower.isEmpty()) return false
        if (SIM_CREDENTIAL_TOKENS.any { it in lower }) return true
        // "SIM PIN"/"SIM 卡 PIN" style labels/ids without an underscore.
        return ("sim" in lower && ("pin" in lower || "puk" in lower)) || "puk" in lower
    }

    /** Public wrapper used by the accessibility service while collecting visible keyguard evidence. */
    fun isSimCredentialEvidence(vararg values: String): Boolean = values.any { isSimCredentialValue(it) }

    /**
     * True when a visible node's class/id alone identifies a device credential input control
     * (PIN view/pad/entry, password entry, pattern view, bouncer), excluding SIM/PIN/PUK and
     * notification/clock/shade nodes.
     */
    fun isDeviceCredentialControl(className: String, viewId: String): Boolean {
        val values = listOf(className.trim().lowercase(), viewId.trim().lowercase()).filter { it.isNotEmpty() }
        if (values.isEmpty()) return false
        if (values.any { isSimCredentialValue(it) }) return false
        return values.any { value ->
            if (NON_CREDENTIAL_CLASS_TOKENS.any { token -> token in value }) return@any false
            if (PATTERN_TOKENS.any { token -> token in value }) return@any true
            CREDENTIAL_CLASS_TOKENS.any { it in value } || CREDENTIAL_ID_TOKENS.any { it in value }
        }
    }

    /**
     * Proves the foreground keyguard window actually shows a device credential input surface
     * (PIN pad / password entry / pattern view / bouncer) instead of notifications/clock/shortcuts,
     * SIM PIN/PUK screens or generic resources merely named "keyguard". Requires a readable,
     * non-SIM, unique visible credential input subtree. [kind] ("pin" | "pattern" | null) can narrow
     * the evidence to the credential type actually being injected (H9).
     */
    fun hasCredentialInputEvidence(window: LockWindowIdentity?, kind: String? = null): Boolean {
        if (window == null) return false
        if (window.simCredentialDetected) return false
        if (window.credentialSubtreeCount != 1) return false
        val classes = (window.credentialControlClasses + listOfNotNull(window.className))
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        val ids = window.credentialViewIds.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if ((classes + ids).any { isSimCredentialValue(it) }) return false
        val wantedPattern = kind == "pattern"
        val wantedPin = kind == "pin"
        fun matches(value: String): Boolean {
            if (NON_CREDENTIAL_CLASS_TOKENS.any { token -> token in value }) return false
            val pattern = PATTERN_TOKENS.any { token -> token in value }
            val pin = if (pattern) false else CREDENTIAL_ID_TOKENS.any { it in value }
            val credentialClass = CREDENTIAL_CLASS_TOKENS.any { it in value } && !pattern
            val candidate = pattern || pin || credentialClass
            if (!candidate) return false
            if (wantedPattern) return pattern
            if (wantedPin) return PIN_TOKENS.any { it in value } || credentialClass
            return true
        }
        return classes.any(::matches) || ids.any(::matches)
    }

    fun bindingOf(window: LockWindowIdentity): LockWindowBinding =
        LockWindowBinding(window.packageName.trim().lowercase(), window.windowId)

    /**
     * True only while the device is locked and the active window is a verified system keyguard
     * window (optionally matching the window binding captured at unlock start).
     */
    fun isExpectedLockScreen(
        deviceLocked: Boolean,
        ownPackage: String? = null,
        window: LockWindowIdentity? = null,
        expectedBinding: LockWindowBinding? = null,
        requireCredentialInput: Boolean = false,
        credentialKind: String? = null,
    ): Boolean {
        if (!deviceLocked) return false
        val w = window ?: return false
        val pkg = w.packageName.trim()
        if (pkg.isBlank()) return false
        if (ownPackage != null && pkg == ownPackage) return false
        if (ProtectedApps.isHardProtected(pkg) || ProtectedApps.isSensitive(pkg)) return false
        if (!isTrustedKeyguardWindow(w)) return false
        if (expectedBinding != null && expectedBinding != bindingOf(w)) return false
        if (requireCredentialInput && !hasCredentialInputEvidence(w, credentialKind)) return false
        return true
    }
}

/** Pure decision for resolving the actual receiver of an open_url intent. */
sealed class DeepLinkDecision {
    data class Open(val packageName: String) : DeepLinkDecision()
    data class Chooser(val safePackages: List<String>) : DeepLinkDecision()
    data class Blocked(val code: String, val message: String, val packageName: String) : DeepLinkDecision()
    data class Rejected(val message: String) : DeepLinkDecision()
}

object DeepLinkPolicy {
    /**
     * Android will dispatch an ACTION_VIEW intent to one of [candidates]. Any protected/sensitive
     * candidate blocks automatic opening; a unique safe receiver is pinned with setPackage; multiple
     * safe receivers require an explicit user chooser; no candidate refuses automatic opening.
     */
    fun decide(candidates: List<String>, url: String): DeepLinkDecision {
        if (ProtectedApps.isProtectedUrl(url)) {
            return DeepLinkDecision.Blocked("protected_app", "链接指向微信，硬保护名单禁止打开", "com.tencent.mm")
        }
        val packages = candidates.mapNotNull { it.trim().takeIf(String::isNotBlank) }.distinct()
        if (packages.isEmpty()) {
            return DeepLinkDecision.Rejected("无法确认链接的实际接收应用，已拒绝自动打开")
        }
        packages.firstOrNull { ProtectedApps.isHardProtected(it) }?.let { pkg ->
            return DeepLinkDecision.Blocked(
                "protected_app",
                "链接可能由受保护应用（$pkg）打开，已拒绝自动打开",
                pkg,
            )
        }
        packages.firstOrNull { ProtectedApps.isSensitive(it) }?.let { pkg ->
            return DeepLinkDecision.Blocked(
                "sensitive_app",
                "链接可能由敏感 App「${ProtectedApps.displayName(pkg)}」打开，已拒绝自动打开",
                pkg,
            )
        }
        return if (packages.size == 1) {
            DeepLinkDecision.Open(packages.single())
        } else {
            DeepLinkDecision.Chooser(packages)
        }
    }
}
