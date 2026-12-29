package dev.droidcue.app.execution

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.LockedRunsDisableResult
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.SettingsStore
import kotlinx.coroutines.delay

/** N-05: explicit credential-only clear result distinguishing confirmed clear from retryable failure. */
sealed interface LockCredentialClearOutcome {
    data object Cleared : LockCredentialClearOutcome
    data class Failed(
        val code: String,
        val credentialCleared: Boolean,
        val lockedRunsDisabled: Boolean,
        val retryable: Boolean,
        val message: String,
    ) : LockCredentialClearOutcome
}

open class LockCredentialManager(
    context: Context,
    private val secureStore: SecureStore,
    private val settingsStore: SettingsStore,
    private val db: AppDatabase,
) {
    private val appContext = context.applicationContext

    fun save(type: String, value: String): String? {
        val error = validate(type, value)
        if (error != null) return error
        secureStore.putSecret(SecureStore.LOCK_CREDENTIAL, "$type:$value")
        settingsStore.update { it.copy(lockCredentialType = type) }
        return null
    }

    /**
     * N-05: confirm that every workflow's locked execution is disabled BEFORE removing the
     * credential. If the DB read/update cannot be confirmed the credential stays intact and the
     * failure is retryable; a credential-removal failure after a confirmed disable is reported
     * distinctly (credential still present, retryable) without throwing.
     */
    fun clear(): LockCredentialClearOutcome {
        val disable: LockedRunsDisableResult = try {
            db.disableAllLockedRuns()
        } catch (t: Throwable) {
            LockedRunsDisableResult(error = t)
        }
        if (!disable.ok) {
            val detail = disable.error?.message?.takeIf { it.isNotBlank() }
                ?: if (disable.corruptedIds.isNotEmpty()) {
                    "存在无法读取的流程记录（${disable.corruptedIds.size} 条）"
                } else {
                    "未知错误"
                }
            val credentialGone = credentialCleared()
            return LockCredentialClearOutcome.Failed(
                code = if (disable.error != null) "locked_runs_disable_unavailable" else "locked_runs_corrupt",
                credentialCleared = credentialGone,
                lockedRunsDisabled = false,
                retryable = true,
                message = if (credentialGone) {
                    "凭据已清但流程锁屏执行关闭未确认（$detail），可重试"
                } else {
                    "关闭流程锁屏执行失败（$detail），锁屏凭据未清除，请重试"
                },
            )
        }
        val removal = runCatching {
            secureStore.remove(SecureStore.LOCK_CREDENTIAL)
            settingsStore.update { it.copy(lockCredentialType = "none") }
        }
        val credentialGone = credentialCleared()
        if (!credentialGone) {
            val detail = removal.exceptionOrNull()?.message?.takeIf { it.isNotBlank() } ?: "锁屏凭据仍存在"
            return LockCredentialClearOutcome.Failed(
                code = "credential_clear_failed",
                credentialCleared = false,
                lockedRunsDisabled = true,
                retryable = true,
                message = if (removal.isFailure) {
                    "流程锁屏执行已关闭，但清除锁屏凭据失败（$detail），请重试"
                } else {
                    "流程锁屏执行已关闭，但锁屏凭据清除未确认，请重试"
                },
            )
        }
        return LockCredentialClearOutcome.Cleared
    }

    private fun credentialCleared(): Boolean = runCatching {
        settingsStore.state.value.lockCredentialType == "none" &&
            secureStore.getSecret(SecureStore.LOCK_CREDENTIAL) == null
    }.getOrDefault(false)

    fun hasCredential(): Boolean = settingsStore.state.value.lockCredentialType != "none" &&
        secureStore.getSecret(SecureStore.LOCK_CREDENTIAL) != null

    open fun read(): Pair<String, String>? {
        val raw = secureStore.getSecret(SecureStore.LOCK_CREDENTIAL) ?: return null
        val idx = raw.indexOf(':')
        if (idx <= 0) return null
        val type = raw.substring(0, idx)
        val value = raw.substring(idx + 1)
        if (validate(type, value) != null) return null
        return type to value
    }

    fun typeLabel(): String = when (settingsStore.state.value.lockCredentialType) {
        "pin" -> "PIN"
        "pattern" -> "图案"
        else -> "未录入"
    }

    open fun isDeviceSecure(): Boolean {
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return km.isDeviceSecure
    }

    open fun isDeviceLocked(): Boolean {
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return km.isKeyguardLocked
    }

    companion object {
        fun validate(type: String, value: String): String? = when (type) {
            "pin" -> if (value.length !in 4..12 || value.any { !it.isDigit() }) "PIN 需为 4–12 位数字" else null
            "pattern" -> {
                val parts = value.split(",").filter { it.isNotBlank() }
                if (parts.size < 4) "图案至少连接 4 个点"
                else if (parts.any { it.toIntOrNull() !in 0..8 }) "图案节点无效"
                else if (parts.size != parts.distinct().size) "图案节点不能重复"
                else null
            }
            else -> "不支持的锁屏凭据类型"
        }
    }
}

sealed class UnlockOutcome {
    data class Unlocked(val wasLocked: Boolean) : UnlockOutcome()
    data class Failed(val code: String, val message: String) : UnlockOutcome()
}

/**
 * Only the local scheduled WorkflowRunner may call this class.
 * Never exposed to the Agent tool schema, MCP, ai_goal, or app/MCP tasks.
 * One attempt per run; no retries.
 */
class UnlockExecutor(
    context: Context,
    private val credentialManager: LockCredentialManager,
    /** Test seam: production uses [delay]; tests can record the bounded wait schedule without sleeping. */
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** Monotonic clock (SystemClock.elapsedRealtime domain); injectable for the unlock marker tests. */
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val appContext = context.applicationContext
    @Volatile private var lastUnlockElapsedMs: Long? = null

    fun isLocked(): Boolean = credentialManager.isDeviceLocked()

    /** ElapsedRealtime of the most recent successful automated unlock in this process, or null. */
    fun lastAutomationUnlockElapsedMs(): Long? = lastUnlockElapsedMs

    private fun recordAutomatedUnlock() {
        lastUnlockElapsedMs = elapsedClock()
    }

    /**
     * [onInjectionAccepted] fires synchronously as soon as the system accepts a credential injection
     * (swipe, final PIN/confirm key, or pattern gesture), before the settle delay. Cancellation or
     * an exception during that window therefore still records the unlock fact for post-run cleanup.
     */
    suspend fun unlock(
        service: DroidCueAccessibilityService,
        onInjectionAccepted: () -> Unit = {},
    ): UnlockOutcome {
        if (!isLocked()) return UnlockOutcome.Unlocked(wasLocked = false)
        val credential = credentialManager.read()
            ?: return UnlockOutcome.Failed("unlock_failed", "未录入锁屏凭据，无法执行锁屏自动解锁")
        wakeScreen()
        pause(350)

        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        // The lock-screen guard blocks all other gesture injection while locked; this explicit
        // local scheduled-workflow unlock path is the only allowed exception.
        return service.withUnlockInjection { session ->
            // Fail closed: only a verified system keyguard window with system identity may receive
            // injected credentials. If the keyguard window cannot be proven trusted, abort.
            if (!service.hasTrustedLockWindow(session)) {
                return@withUnlockInjection UnlockOutcome.Failed(
                    "unlock_failed",
                    "无法确认系统锁屏窗口身份，已终止自动解锁",
                )
            }
            if (!km.isDeviceSecure) {
                // Simple swipe lock: wake and dismiss, no credential needed.
                val dm = appContext.resources.displayMetrics
                service.performUnlockSwipe(
                    session,
                    dm.widthPixels * 0.5f,
                    dm.heightPixels * 0.82f,
                    dm.widthPixels * 0.5f,
                    dm.heightPixels * 0.25f,
                    300,
                    onAccepted = onInjectionAccepted,
                )
                pause(650)
                return@withUnlockInjection if (!isLocked()) {
                    recordAutomatedUnlock()
                    UnlockOutcome.Unlocked(wasLocked = true)
                } else UnlockOutcome.Failed("unlock_failed", "滑动解锁未成功，该机型可能限制锁屏手势注入")
            }

            val (type, value) = credential
            if (type != "pin" && type != "pattern") {
                return@withUnlockInjection UnlockOutcome.Failed(
                    "unlock_unsupported",
                    "当前机型锁屏界面不支持无障碍注入，锁屏自动解锁不可用",
                )
            }
            // If the credential page is already visible, enter directly without an extra swipe.
            var credentialReady = service.hasTrustedCredentialLockWindow(session, type)
            if (!credentialReady) {
                // Only the same verified system keyguard window bound at entry (e.g. the Huawei
                // lock-screen clock/notification shade) may receive the controlled reveal swipe.
                if (!service.hasTrustedLockWindow(session)) {
                    return@withUnlockInjection UnlockOutcome.Failed(
                        "unlock_failed",
                        CREDENTIAL_WINDOW_UNCONFIRMED_MESSAGE,
                    )
                }
                credentialReady = revealCredentialSurface(service, session, type)
            }
            if (!credentialReady) {
                return@withUnlockInjection UnlockOutcome.Failed(
                    "unlock_failed",
                    CREDENTIAL_WINDOW_UNCONFIRMED_MESSAGE,
                )
            }
            val ok = when (type) {
                "pin" -> enterPin(service, session, value, onInjectionAccepted)
                "pattern" -> drawPattern(service, session, value, onInjectionAccepted)
                else -> false
            }
            pause(650)
            if (!isLocked()) {
                recordAutomatedUnlock()
                UnlockOutcome.Unlocked(wasLocked = true)
            } else {
                UnlockOutcome.Failed(
                    if (ok) "unlock_failed" else "unlock_unsupported",
                    if (ok) "锁屏解锁失败（已尝试 1 次，不重试）" else "当前机型锁屏界面不支持无障碍注入，锁屏自动解锁不可用",
                )
            }
        }
    }

    private fun wakeScreen() {
        runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val lock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "DroidCue:unlock",
            )
            lock.acquire(5000)
        }
    }

    private suspend fun enterPin(
        service: DroidCueAccessibilityService,
        session: DroidCueAccessibilityService.UnlockSession,
        pin: String,
        onInjectionAccepted: () -> Unit,
    ): Boolean {
        var found = 0
        for ((index, digit) in pin.withIndex()) {
            val onDigitAccepted: () -> Unit = if (index == pin.lastIndex) onInjectionAccepted else ({})
            val result = service.performUnlockTapCredentialKey(
                session,
                digit.toString(),
                onAccepted = onDigitAccepted,
            )
            if (result is dev.droidcue.app.accessibility.ActionResult.Success) {
                found++
                if (index == pin.lastIndex) {
                    // Some lockscreens auto-submit on the last digit; record acceptance before the
                    // cancellable delay below so an in-flight cancellation still triggers cleanup.
                    onInjectionAccepted()
                }
                pause(90)
            } else {
                // Exact token missing or window/UI proof lost: abort instead of guessing.
                return false
            }
        }
        if (found < pin.length) return false
        // Some lockscreens auto-submit on the last digit; otherwise press the confirm key if visible.
        for (label in listOf("确定", "完成", "OK", "Enter", "✓", "确认")) {
            val result = service.performUnlockTapCredentialKey(
                session,
                label,
                onAccepted = onInjectionAccepted,
            )
            if (result is dev.droidcue.app.accessibility.ActionResult.Success) {
                onInjectionAccepted()
                break
            }
        }
        return true
    }

    /**
     * Bounded reveal for lock screens that wake to the clock/notification shade (Huawei):
     * at most [MAX_REVEAL_SWIPES] controlled upward swipes inside a verified system keyguard
     * window, polling at most [REVEAL_WAIT_TOTAL_MS] in total for the matching credential page.
     * The session is rebound only after re-validating the new window as a trusted system keyguard
     * credential surface; untrusted/non-keyguard windows abort without any credential injection.
     */
    private suspend fun revealCredentialSurface(
        service: DroidCueAccessibilityService,
        session: DroidCueAccessibilityService.UnlockSession,
        kind: String,
    ): Boolean {
        val dm = appContext.resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        val startY = dm.heightPixels * 0.82f
        val endY = dm.heightPixels * 0.25f
        var swipes = 0
        var waited = 0L
        while (swipes < MAX_REVEAL_SWIPES && waited < REVEAL_WAIT_TOTAL_MS) {
            if (swipes > 0) {
                // A follow-up swipe is allowed only while the foreground is still a verified
                // system keyguard window (same binding or a re-validated keyguard window).
                val trustedKeyguard = service.hasTrustedLockWindow(session) ||
                    service.rebindTrustedUnlockWindow(session, kind = null, requireCredentialInput = false)
                if (!trustedKeyguard) return false
            }
            val swipe = service.performUnlockSwipe(session, x, startY, x, endY, 300)
            swipes++
            if (swipe !is dev.droidcue.app.accessibility.ActionResult.Success) return false
            if (credentialWindowVisible(service, session, kind)) return true
            val waitBudget = minOf(REVEAL_WAIT_PER_SWIPE_MS, REVEAL_WAIT_TOTAL_MS - waited)
            var waitedThisSwipe = 0L
            while (waitedThisSwipe < waitBudget) {
                pause(REVEAL_POLL_MS)
                waitedThisSwipe += REVEAL_POLL_MS
                waited += REVEAL_POLL_MS
                if (credentialWindowVisible(service, session, kind)) return true
            }
        }
        return false
    }

    private fun credentialWindowVisible(
        service: DroidCueAccessibilityService,
        session: DroidCueAccessibilityService.UnlockSession,
        kind: String,
    ): Boolean {
        if (service.hasTrustedCredentialLockWindow(session, kind)) return true
        // The window id can legitimately change from the notification shade to the bouncer.
        // Re-validate the new window from scratch as a trusted system keyguard credential surface
        // (UnlockWindowPolicy system-app + uid/signature checks) and bind the session to it.
        if (!service.rebindTrustedUnlockWindow(session, kind = kind, requireCredentialInput = true)) return false
        return service.hasTrustedCredentialLockWindow(session, kind)
    }

    private suspend fun drawPattern(
        service: DroidCueAccessibilityService,
        session: DroidCueAccessibilityService.UnlockSession,
        value: String,
        onInjectionAccepted: () -> Unit,
    ): Boolean {
        val nodes = value.split(",").mapNotNull { it.toIntOrNull() }.filter { it in 0..8 }
        val bounds = service.lockScreenPatternBounds(session) ?: return false
        val cellW = bounds.width() / 3f
        val cellH = bounds.height() / 3f
        val points = nodes.map { index ->
            val row = index / 3
            val col = index % 3
            (bounds.left + cellW * (col + 0.5f)) to (bounds.top + cellH * (row + 0.5f))
        }
        val result = service.drawPatternGesture(session, points, onAccepted = onInjectionAccepted)
        return result is dev.droidcue.app.accessibility.ActionResult.Success
    }

    companion object {
        const val CREDENTIAL_WINDOW_UNCONFIRMED_MESSAGE = "无法确认当前界面是锁屏凭据输入界面，已终止自动解锁"
        private const val MAX_REVEAL_SWIPES = 2
        private const val REVEAL_WAIT_TOTAL_MS = 2_000L
        private const val REVEAL_WAIT_PER_SWIPE_MS = 1_000L
        private const val REVEAL_POLL_MS = 100L
    }
}
