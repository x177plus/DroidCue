package dev.droidcue.app.execution

import kotlinx.coroutines.delay

/**
 * Pure decision/execution policy for post-run relock. Relock is allowed only when this run was
 * started while locked, locked runs are allowed by policy, the workflow asks to restore the lock
 * state, this run's credential injection was accepted by the system, and the device is actually
 * unlocked at cleanup time (so a user unlocking on their own is never mistaken for our unlock).
 */
object WorkflowRelockPolicy {
    const val ACTION_NONE = "none"
    const val ACTION_RELOCK = "should_relock"
    const val DECISION_SUCCESS = "success"
    const val DECISION_SKIPPED_NO_ADMIN = "skipped_no_admin"
    const val DECISION_FAILED = "failed"

    /** Bounded, non-cancellable-safe verification window for an accepted unlock injection to settle. */
    const val AUTO_UNLOCK_SETTLE_MS: Long = 1_200L
    const val AUTO_UNLOCK_POLL_MS: Long = 100L

    data class Plan(val action: String, val shouldRelock: Boolean)

    data class Outcome(val decision: String, val summary: String)

    fun plan(
        wasLocked: Boolean,
        allowLockedRun: Boolean,
        restoreLockState: Boolean,
        autoUnlocked: Boolean,
        deviceUnlockedNow: Boolean = autoUnlocked,
    ): Plan {
        val shouldRelock = wasLocked && allowLockedRun && restoreLockState && autoUnlocked && deviceUnlockedNow
        return Plan(
            action = if (shouldRelock) ACTION_RELOCK else ACTION_NONE,
            shouldRelock = shouldRelock,
        )
    }

    /**
     * Post-run cleanup executed inside the caller's bounded non-cancellable phase:
     * when this run's unlock injection was accepted, wait (bounded) for the system to settle,
     * verify the device is actually unlocked, then relock. If the injection was never accepted
     * (including a user unlocking by themselves), never relock.
     */
    suspend fun cleanupAfterRun(
        wasLocked: Boolean,
        allowLockedRun: Boolean,
        restoreLockState: Boolean,
        autoUnlockInjectionAccepted: Boolean,
        isLocked: () -> Boolean,
        controller: RelockController,
        settleTimeoutMs: Long = AUTO_UNLOCK_SETTLE_MS,
        pollIntervalMs: Long = AUTO_UNLOCK_POLL_MS,
        elapsed: () -> Long = { System.nanoTime() / 1_000_000L },
        pause: suspend (Long) -> Unit = { delay(it) },
    ): Outcome? {
        if (wasLocked && allowLockedRun && restoreLockState && autoUnlockInjectionAccepted) {
            val deadline = elapsed() + settleTimeoutMs.coerceAtLeast(0L)
            while (isLocked() && elapsed() < deadline) {
                pause(pollIntervalMs.coerceAtLeast(1L))
            }
        }
        val deviceUnlockedNow = autoUnlockInjectionAccepted &&
            runCatching { !isLocked() }.getOrDefault(false)
        val plan = plan(
            wasLocked = wasLocked,
            allowLockedRun = allowLockedRun,
            restoreLockState = restoreLockState,
            autoUnlocked = autoUnlockInjectionAccepted,
            deviceUnlockedNow = deviceUnlockedNow,
        )
        return execute(plan, controller)
    }

    /**
     * Executes an approved relock plan through [controller]. Returns null when the plan does not
     * require a relock (no audit entry), otherwise the audit decision/summary to record.
     */
    fun execute(plan: Plan, controller: RelockController): Outcome? {
        if (!plan.shouldRelock) return null
        val adminActive = runCatching { controller.isAdminActive() }.getOrDefault(false)
        if (!adminActive) {
            return Outcome(
                DECISION_SKIPPED_NO_ADMIN,
                "未启用设备管理员，跳过执行结束后回锁",
            )
        }
        val locked = runCatching { controller.lockNow() }.getOrDefault(false)
        return if (locked) {
            Outcome(DECISION_SUCCESS, "锁屏自动解锁流程执行结束，已恢复锁屏")
        } else {
            Outcome(DECISION_FAILED, "恢复锁屏失败（设备管理员未生效或系统限制）")
        }
    }
}
