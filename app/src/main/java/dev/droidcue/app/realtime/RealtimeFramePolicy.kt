package dev.droidcue.app.realtime

/** Safe metadata used by [RealtimeFramePolicy] to decide whether a screen frame may be sent. */
data class ScreenFrameInfo(
    val packageName: String,
    val fingerprint: String = "",
    val hasSensitiveField: Boolean = false,
    val hardProtected: Boolean = false,
    val sensitiveApp: Boolean = false,
    val secureBlocked: Boolean = false,
)

enum class FrameDecisionKind {
    SEND_FRAME,
    SEND_SUMMARY_ONLY,
    PAUSED_SENSITIVE_PAGE,
    BLOCKED_PROTECTED,
    BLOCKED_SENSITIVE_APP,
    SKIP,
}

data class FrameDecision(
    val kind: FrameDecisionKind,
    val reason: String? = null,
)

/**
 * Frame throttle + sensitive-page filter for the live session:
 * - hard-protected / sensitive apps are always blocked before any capture;
 * - password/OTP pages never send frames or summaries;
 * - otherwise sends at most one frame per [minIntervalMs] (~1 fps), or earlier when the screen
 *   fingerprint changes and at least [minChangeIntervalMs] has elapsed since the previous frame;
 * - FLAG_SECURE pages degrade to summary-only (interface tree, never an image).
 */
class RealtimeFramePolicy(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val minChangeIntervalMs: Long = DEFAULT_MIN_CHANGE_INTERVAL_MS,
) {
    private var hasSent: Boolean = false
    private var lastSentAt: Long = 0L
    private var lastPackage: String? = null
    private var lastFingerprint: String? = null

    @Synchronized
    fun decide(nowMs: Long, info: ScreenFrameInfo): FrameDecision {
        if (info.hardProtected) {
            return FrameDecision(FrameDecisionKind.BLOCKED_PROTECTED, "微信硬保护")
        }
        if (info.sensitiveApp) {
            return FrameDecision(FrameDecisionKind.BLOCKED_SENSITIVE_APP, "敏感 App 禁止读取")
        }
        if (info.hasSensitiveField) {
            return FrameDecision(FrameDecisionKind.PAUSED_SENSITIVE_PAGE, "密码/验证码页已暂停")
        }
        val first = !hasSent
        val changed = info.packageName != lastPackage || info.fingerprint != lastFingerprint
        val elapsed = if (first) Long.MAX_VALUE else (nowMs - lastSentAt).coerceAtLeast(0L)
        val due = first || elapsed >= minIntervalMs || (changed && elapsed >= minChangeIntervalMs)
        if (!due) return FrameDecision(FrameDecisionKind.SKIP)
        return if (info.secureBlocked) {
            FrameDecision(FrameDecisionKind.SEND_SUMMARY_ONLY, "FLAG_SECURE 仅界面树")
        } else {
            FrameDecision(FrameDecisionKind.SEND_FRAME)
        }
    }

    @Synchronized
    fun onSent(nowMs: Long, info: ScreenFrameInfo) {
        hasSent = true
        lastSentAt = nowMs
        lastPackage = info.packageName
        lastFingerprint = info.fingerprint
    }

    /** Forget the last sent frame so the next safe screen is sent immediately (reconnect / block). */
    @Synchronized
    fun reset() {
        hasSent = false
        lastSentAt = 0L
        lastPackage = null
        lastFingerprint = null
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MS: Long = 1_000L
        const val DEFAULT_MIN_CHANGE_INTERVAL_MS: Long = 300L
    }
}
