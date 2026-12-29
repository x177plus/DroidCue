package dev.droidcue.app.workflow

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.data.WorkflowDefinition

/**
 * Android 侧设备快照检测器：读取锁屏/亮屏、通话模式、充电、Wi-Fi 以及 DroidCue 无障碍服务记录的
 * 用户交互时间，交给纯策略 [WorkflowConstraintPolicy] 决策。所有系统读取均容错，绝不崩溃。
 */
class ScheduledRunConstraintChecker(
    context: Context,
    private val gateHeld: () -> Boolean = { false },
    /** Monotonic elapsedRealtime clock shared with UserInteractionTracker (immune to wall-clock changes). */
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val appContext = context.applicationContext

    @Suppress("UNUSED_PARAMETER")
    fun evaluate(workflow: WorkflowDefinition, now: Long = System.currentTimeMillis()): WorkflowConstraintPolicy.Decision {
        val policy = workflow.policy
        if (!WorkflowConstraintPolicy.hasConstraints(policy.onlyWhenIdle, policy.requireCharging, policy.requireWifi)) {
            return WorkflowConstraintPolicy.Decision.Allow
        }
        return WorkflowConstraintPolicy.evaluate(
            onlyWhenIdle = policy.onlyWhenIdle,
            idleThresholdSeconds = policy.idleThresholdSeconds,
            requireCharging = policy.requireCharging,
            requireWifi = policy.requireWifi,
            snapshot = snapshot(elapsedClock()),
        )
    }

    fun snapshot(now: Long = elapsedClock()): WorkflowConstraintPolicy.DeviceSnapshot {
        val locked = runCatching {
            (appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isDeviceLocked
        }.getOrDefault(false)
        val interactive = runCatching {
            (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        }.getOrDefault(true)
        val tracking = runCatching { DroidCueAccessibilityService.currentInteractionTracking() }
            .getOrElse {
                dev.droidcue.app.accessibility.InteractionTrackingSnapshot(
                    available = false,
                    lastInteractionAt = null,
                    trackingSince = 0L,
                )
            }
        return WorkflowConstraintPolicy.DeviceSnapshot(
            isLocked = locked,
            isScreenInteractive = interactive,
            isInCall = isInCall(),
            gateHeld = gateHeld(),
            interactionTrackingAvailable = tracking.available,
            lastInteractionAt = tracking.lastInteractionAt,
            trackingSince = tracking.trackingSince,
            now = now,
            isCharging = isCharging(),
            isWifiConnected = isWifiConnected(),
        )
    }

    private fun isInCall(): Boolean = runCatching {
        val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION
    }.getOrDefault(false)

    private fun isCharging(): Boolean = runCatching {
        val battery = appContext.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        battery.isCharging
    }.getOrDefault(false)

    private fun isWifiConnected(): Boolean = runCatching {
        val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork ?: return@runCatching false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return@runCatching false
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)
}
