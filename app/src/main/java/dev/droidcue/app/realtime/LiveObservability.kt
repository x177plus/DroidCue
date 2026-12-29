package dev.droidcue.app.realtime

import dev.droidcue.app.accessibility.LiveFrameSafetyState
import dev.droidcue.app.accessibility.ScreenshotWindowPolicy
import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.safety.LiveBlock
import dev.droidcue.app.safety.ProtectedApps

/** Builds the real second-stage frame metadata (H5) from a captured live snapshot. */
object LiveFramePolicy {
    fun infoFor(snapshot: LiveScreenSnapshot): ScreenFrameInfo {
        val packages = buildList {
            add(snapshot.packageName)
            addAll(snapshot.windowPackages)
        }
        return ScreenFrameInfo(
            packageName = snapshot.packageName,
            fingerprint = snapshot.fingerprint,
            hasSensitiveField = snapshot.hasSensitiveField,
            hardProtected = packages.any { ProtectedApps.isHardProtected(it) },
            sensitiveApp = packages.any { ProtectedApps.isSensitive(it) },
            secureBlocked = snapshot.secureBlocked,
        )
    }
}

/**
 * Post-screenshot, pre-send validation (H5). Any window switch, lock screen, protected/sensitive
 * window or newly focused password/OTP field discards the frame instead of uploading mismatched data.
 */
object LiveFrameGuard {
    const val REASON_SCREEN_CHANGED = "screen_changed"
    const val REASON_DEVICE_LOCKED = "device_locked"
    const val REASON_PROTECTED = "protected_app"
    const val REASON_SENSITIVE_APP = "sensitive_app"
    const val REASON_SENSITIVE_FIELD = "sensitive_field"
    const val REASON_SCAN_INCOMPLETE = "sensitive_scan_incomplete"
    const val REASON_SELF_APP = "self_app"

    /**
     * M-08: returns the immutable block with the package that actually caused it, taken ONLY from
     * the live frame safety state (never from the pre-screenshot snapshot). When no package can be
     * attributed the package name is empty (audit renders it as `unknown`).
     */
    fun block(
        expectedPackage: String,
        expectedWindowVersion: Long?,
        state: LiveFrameSafetyState,
        expectedContentVersion: Long? = null,
        selfPackage: String? = null,
    ): LiveBlock? {
        if (state.deviceLocked) {
            return LiveBlock(REASON_DEVICE_LOCKED, "设备已锁屏，DroidCue 已暂停读取画面与操作")
        }
        val packages = buildList {
            if (state.activePackage.isNotBlank()) add(state.activePackage)
            addAll(state.windowPackages)
        }
        // DroidCue's own UI is a normal operable screen; only secret controls are filtered from
        // snapshots and refused at execution (SelfAppSafetyPolicy).
        packages.firstOrNull { ProtectedApps.isHardProtected(it) }?.let { pkg ->
            return LiveBlock(REASON_PROTECTED, "微信（$pkg）硬保护", pkg)
        }
        packages.firstOrNull { ProtectedApps.isSensitive(it) }?.let { pkg ->
            return LiveBlock(REASON_SENSITIVE_APP, "敏感 App 默认禁止自动读取与操作", pkg)
        }
        if (state.sensitiveFieldDetected) {
            return LiveBlock(REASON_SENSITIVE_FIELD, "检测到密码/验证码输入页，已暂停读取", state.activePackage)
        }
        if (state.sensitiveScanIncomplete) {
            return LiveBlock(
                REASON_SCAN_INCOMPLETE,
                dev.droidcue.app.safety.ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE,
                state.activePackage,
            )
        }
        if (expectedWindowVersion != null && state.windowChangeVersion != expectedWindowVersion) {
            return LiveBlock(REASON_SCREEN_CHANGED, "界面切换中，已丢弃本帧", state.activePackage)
        }
        if (expectedContentVersion != null && state.contentVersion != expectedContentVersion) {
            return LiveBlock(REASON_SCREEN_CHANGED, "界面切换中，已丢弃本帧", state.activePackage)
        }
        if (state.activePackage != expectedPackage) {
            return LiveBlock(REASON_SCREEN_CHANGED, "界面切换中，已丢弃本帧", state.activePackage)
        }
        return null
    }

    fun blockReason(
        expectedPackage: String,
        expectedWindowVersion: Long?,
        state: LiveFrameSafetyState,
        expectedContentVersion: Long? = null,
        selfPackage: String? = null,
    ): String? = block(
        expectedPackage = expectedPackage,
        expectedWindowVersion = expectedWindowVersion,
        state = state,
        expectedContentVersion = expectedContentVersion,
        selfPackage = selfPackage,
    )?.code
}

/** Structured, screen-text-free Live logging (H9). */
object LiveLog {
    private val KNOWN_TOOLS: Set<String> = AgentTools.specs.map { it.name }.toSet()
    private val KNOWN_RISKS = setOf("只读", "需确认", "发送", "删除", "支付", "安全设置", "修改设置", "security")
    private val KNOWN_DECISIONS = setOf(
        "approved_by_user", "confirmation_required_unapproved", "confirmation_requested",
        "denied_by_user", "confirmation_timeout", "take_over", "confirmation_reused",
        "blocked_protected_app", "blocked_sensitive_app", "blocked_secure_screen",
        "blocked_device_locked", "blocked_after_action", "cancelled_before_action",
        "postcheck_failed", "loop_detected", "blocked_scan_incomplete", "blocked_system_dialog",
        "timeout",
    )
    /** Fixed action labels only; audit lines never accept free-text summaries/control names/URLs. */
    private val ACTION_LABELS = mapOf(
        "tap" to "点击",
        "long_press" to "长按",
        "set_toggle" to "切换开关",
        "type" to "输入文本",
        "clear_text" to "清空输入",
        "scroll" to "滚动页面",
        "swipe" to "滑动屏幕",
        "press_key" to "按下按键",
        "launch_app" to "打开应用",
        "open_url" to "打开链接",
        "wait_for" to "等待文字出现",
        "wait" to "定时等待",
        "finish" to "结束任务",
    )
    private val KNOWN_STATUSES = setOf(
        LiveToolOutcome.STATUS_OK, LiveToolOutcome.STATUS_ERROR, LiveToolOutcome.STATUS_DENIED,
        LiveToolOutcome.STATUS_TIMEOUT, LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
        LiveToolOutcome.STATUS_BLOCKED_SENSITIVE, LiveToolOutcome.STATUS_NEEDS_USER,
        LiveToolOutcome.STATUS_SNAPSHOT_STALE, LiveToolOutcome.STATUS_ACTION_FAILED,
        LiveToolOutcome.STATUS_CANCELLED, LiveToolOutcome.STATUS_CONFIRMATION_REQUIRED,
        LiveToolOutcome.STATUS_SECURE_BLOCKED, LiveToolOutcome.STATUS_DEVICE_LOCKED,
        LiveToolOutcome.STATUS_TAKE_OVER, LiveToolOutcome.STATUS_RECEIPT_UNCERTAIN,
        "cancelled_by_user", "perception_error", "no_accessibility",
    )

    fun safeToolName(name: String): String = if (name in KNOWN_TOOLS) name else "unknown"

    fun safeModelName(name: String): String =
        name.takeIf { it.matches(Regex("^[A-Za-z0-9._/-]+$")) } ?: "unknown"

    const val UNKNOWN_TARGET = "unknown"

    fun safeStatus(status: String): String = if (status in KNOWN_STATUSES) status else "other"

    private fun safeToken(value: String, allowed: Set<String>): String = if (value in allowed) value else "other"

    private fun safePackage(value: String): String =
        value.trim().takeIf { it.length <= 200 && it.matches(Regex("^[A-Za-z0-9._]+$")) } ?: UNKNOWN_TARGET

    /**
     * M-07: audit targets only accept a system-resolved/verified package name; anything absent uses
     * the fixed `unknown` token so raw model parameters can never reach logs.
     */
    fun auditTargetOrUnknown(packageName: String?): String =
        packageName?.trim()?.takeIf { it.isNotEmpty() }?.let(::safePackage) ?: UNKNOWN_TARGET

    fun toolLine(name: String, status: String, ok: Boolean, durationMs: Long): String =
        "tool=${safeToolName(name)} status=${safeStatus(status)} ok=$ok durationMs=$durationMs"

    /**
     * M7: fixed-template structured audit line covering only whitelisted action/risk/decision,
     * a fixed action label derived from the tool name and a validated package name. Free-text
     * summaries, control names, wait text and URL arguments are never accepted or logged.
     */
    fun auditLine(
        actionType: String,
        risk: String,
        decision: String,
        targetPackage: String,
    ): String {
        val action = safeToolName(actionType)
        val label = ACTION_LABELS[action] ?: "未知动作"
        return "audit action=$action label=$label risk=${safeToken(risk, KNOWN_RISKS)} " +
            "decision=${safeToken(decision, KNOWN_DECISIONS)} target=${safePackage(targetPackage)}"
    }
}

/**
 * H8: independent take-over session state for a multi-receiver link handed to the system chooser.
 * Automation stays paused while the chooser is visible, regardless of the chooser's package name
 * (system `android`, AOSP IntentResolver, OEM custom chooser). It resumes only after the user has
 * left the chooser (picked a receiver or cancelled back to the original app). The state is
 * session-owned, not derived from a fixed package-name comparison.
 */
class LiveTakeOverState(private val chooserOpenTimeoutMs: Long = 2_500L) {
    @Volatile var active: Boolean = false
        private set
    private var basePackage: String = ""
    private var baseKnown: Boolean = false
    private var chooserSeen: Boolean = false
    private val chooserPackages = mutableSetOf<String>()
    /** H5-06: real receiver packages frozen when the chooser Intent was constructed. */
    private var receiverCandidates: Set<String> = emptySet()
    private var startedAt: Long = 0L

    /**
     * N3-H02: take-over works even when the chooser was launched from a snapshot-less/self screen.
     * A blank/`unknown` base is an explicit unknown marker, not a reason to skip activation.
     */
    @Synchronized
    fun begin(basePackage: String, now: Long, receiverCandidates: List<String> = emptyList()) {
        val normalized = basePackage.trim()
        active = true
        this.basePackage = normalized
        baseKnown = normalized.isNotEmpty() && normalized != LiveBlock.UNKNOWN_PACKAGE
        chooserSeen = false
        chooserPackages.clear()
        this.receiverCandidates = receiverCandidates
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it != LiveBlock.UNKNOWN_PACKAGE }
            .toSet()
        startedAt = now
    }

    /**
     * N4-M03/H5-06: only the FIRST real chooser dispatch initializes take-over. An echoed
     * `take_over` block from a later tool call must not reset chooserSeen/startedAt/observed state.
     */
    @Synchronized
    fun beginFromBlock(block: LiveBlock, now: Long): Boolean {
        if (active) return false
        begin(block.packageName, now, block.receiverCandidates)
        return true
    }

    @Synchronized
    fun hasSeenChooser(): Boolean = chooserSeen

    /**
     * Observes the foreground screen while take-over is active. Returns true while automation must
     * stay paused.
     *
     * H5-06 finite state machine:
     * - a failed window read (`windowReadOk=false`) or blank foreground never advances state,
     *   never marks chooserSeen and never releases;
     * - chooserSeen is set ONLY when a real chooser/resolver window (package, UI hint or identified
     *   chooser window) is recognized; a source app still visible behind another app is merely a
     *   suspected overlay and is never counted as a seen chooser;
     * - release requires ALL of: complete window read ok + valid non-empty window list containing
     *   the current foreground + identified chooser gone (or grace elapsed with no chooser ever
     *   seen) + foreground is a real receiver candidate from this chooser Intent (excluding
     *   self/system/resolver/unknown) + clean single-window list; or explicit user release.
     * - unknown source with no candidate evidence, multi-window momentary switches, a non-candidate
     *   source app and a source app that never saw a chooser can never release.
     */
    @Synchronized
    fun observe(
        packageName: String,
        windowPackages: List<String>,
        chooserUiHint: Boolean,
        now: Long,
        /** Production callers MUST pass the explicit window-list read result (UiSnapshot.windowsReadOk). */
        windowReadOk: Boolean = windowPackages.isNotEmpty(),
        selfPackage: String? = null,
        explicitRelease: Boolean = false,
    ): Boolean {
        if (!active) return false
        if (explicitRelease) {
            active = false
            return false
        }
        val pkg = packageName.trim()
        val windows = windowPackages.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (pkg.isBlank() || !windowReadOk) return true
        val self = selfPackage?.trim()?.takeIf { it.isNotEmpty() }
        val pkgLooksChooser = looksLikeChooserPackage(pkg)
        val chooserInWindows = windows.any { looksLikeChooserPackage(it) || it in chooserPackages }
        val identifiedChooser = pkgLooksChooser || chooserUiHint || pkg in chooserPackages || chooserInWindows
        if (identifiedChooser) {
            chooserSeen = true
            // H5-06: only a chooser-looking package is remembered as chooser; page text alone on a
            // candidate receiver foreground must not poison chooserPackages and block release.
            if ((pkgLooksChooser || pkg in chooserPackages) &&
                (self == null || !pkg.equals(self, ignoreCase = true))
            ) {
                chooserPackages += pkg
            }
            windows.filter { looksLikeChooserPackage(it) || it in chooserPackages }
                .forEach { chooserPackages += it }
            return true
        }

        val baseVisible = baseKnown && basePackage in windows
        val lowerPkg = pkg.lowercase()
        val pkgIsSelf = self != null && lowerPkg == self.lowercase()
        val otherNonSystemWindows = windows.filter {
            !it.equals(pkg, ignoreCase = true) &&
                !ScreenshotWindowPolicy.isSystemUiPackage(it) &&
                !looksLikeChooserPackage(it) &&
                it !in chooserPackages
        }
        // H5-06: a clean single-window release requires a real non-empty window list that actually
        // contains the foreground package (an unreadable/empty list can never look exclusive).
        val foregroundInWindows = windows.any { it.equals(pkg, ignoreCase = true) }
        val cleanSingleWindow = windows.isNotEmpty() && foregroundInWindows &&
            otherNonSystemWindows.isEmpty() && !pkgIsSelf
        val candidateMatch = receiverCandidates.isNotEmpty() &&
            lowerPkg in receiverCandidates &&
            isOrdinaryReceiverPackage(pkg, self)
        val graceElapsed = now - startedAt > chooserOpenTimeoutMs

        if (chooserSeen) {
            // Identified chooser windows are gone; only a proven candidate receiver releases.
            // H5-06: returning to a non-candidate source app is NOT an auto-release exception.
            if (candidateMatch && cleanSingleWindow) {
                active = false
                return false
            }
            return true
        }

        // No chooser ever identified. A suspected overlay (source still visible behind another app)
        // stays paused and is NOT marked as a seen chooser. Returning to the source app stays paused.
        if (baseKnown && pkg == basePackage) return true
        if (baseKnown && baseVisible && pkg != basePackage) return true
        if (!graceElapsed) return true
        // Grace release requires real candidate evidence from this chooser Intent + clean windows;
        // unknown source / no candidate evidence / temporary multi-window stays paused.
        if (candidateMatch && cleanSingleWindow) {
            active = false
            return false
        }
        return true
    }

    @Synchronized
    fun clear() {
        active = false
        chooserSeen = false
        chooserPackages.clear()
        receiverCandidates = emptySet()
        basePackage = ""
        baseKnown = false
    }

    companion object {
        /**
         * N4-M03: ordinary receiver exclusion set: self, system resolver/chooser-like packages,
         * system UI, explicit unknown markers and non-package values never release take-over.
         */
        fun isOrdinaryReceiverPackage(pkg: String, selfPackage: String? = null): Boolean {
            val lower = pkg.trim().lowercase()
            if (lower.isEmpty() || lower == LiveBlock.UNKNOWN_PACKAGE) return false
            if (selfPackage != null && lower == selfPackage.trim().lowercase()) return false
            if (lower == "android" || lower.contains("systemui")) return false
            if (looksLikeChooserPackage(lower)) return false
            return lower.matches(Regex("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+)+$"))
        }

        fun looksLikeChooserPackage(packageName: String): Boolean {
            val lower = packageName.trim().lowercase()
            if (lower.isEmpty()) return false
            if (lower == "android") return true
            return lower.contains("chooser") || lower.contains("resolver")
        }

        fun looksLikeChooserUi(pageText: String): Boolean {
            val text = pageText.lowercase()
            return text.contains("打开方式") || text.contains("选择应用") || text.contains("选择打开方式") ||
                text.contains("使用其他应用打开") || text.contains("open with") || text.contains("choose an app") ||
                text.contains("complete action using") || text.contains("just once") || text.contains("始终使用")
        }
    }
}

/** Compatibility policy: take-over pausing now depends only on the independent session state. */
object LiveTakeOverPolicy {
    fun stillPaused(takeOverActive: Boolean, blockedCode: String?): Boolean =
        takeOverActive && blockedCode == LiveToolOutcome.STATUS_TAKE_OVER

    /** M14: tool dispatch is blocked whenever take-over is active, regardless of blocked code. */
    fun blocksToolDispatch(takeOverActive: Boolean): Boolean = takeOverActive
}

/** H25: tools may only consume/execute/readback once the foreground service and connection are ready. */
object LiveExecutionGatePolicy {
    fun toolsAllowed(
        status: LiveSessionStatus,
        foregroundReady: Boolean,
        sessionCleaned: Boolean,
        connectionCurrent: Boolean = true,
    ): Boolean = status == LiveSessionStatus.ACTIVE && foregroundReady && !sessionCleaned && connectionCurrent
}

/** Event-driven polling helper (M12): skip tree reads while the screen content is unchanged. */
object LiveScreenPollPolicy {
    const val UNCHANGED_POLL_MS: Long = 1_000L
    const val CHANGED_POLL_MS: Long = 150L
    /** Even during continuous animations/events, never read the tree more often than this. */
    const val MIN_EVENT_POLL_MS: Long = 300L

    fun shouldPoll(
        lastPollAt: Long,
        now: Long,
        lastChangeVersion: Long,
        currentChangeVersion: Long,
    ): Boolean {
        if (lastPollAt == 0L) return true
        val elapsed = (now - lastPollAt).coerceAtLeast(0L)
        if (elapsed < MIN_EVENT_POLL_MS) return false
        if (lastChangeVersion != currentChangeVersion) return true
        return elapsed >= UNCHANGED_POLL_MS
    }
}
