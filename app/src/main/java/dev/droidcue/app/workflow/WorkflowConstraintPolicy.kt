package dev.droidcue.app.workflow

import dev.droidcue.app.data.WorkflowDefinition

/**
 * 定时流程运行约束策略（纯 Kotlin，便于 JVM 单测）。
 *
 * 只对定时自动触发（ScheduleReceiver 正常到点分支）生效；手动立即执行、任务/语音/MCP 不受影响。
 * 明确不做任何额外权限申请：空闲判定复用 DroidCue 无障碍服务记录的用户交互时间。
 *
 * 多个约束同时不满足时按固定顺序取第一个原因：
 * 通话 → 设备被占用 → 空闲判定（交互追踪不可用 / 最近交互 / 无法确认空闲）→ 未充电 → 未连 Wi-Fi。
 */
object WorkflowConstraintPolicy {
    const val MIN_IDLE_THRESHOLD_SECONDS = 30
    const val MAX_IDLE_THRESHOLD_SECONDS = 600
    const val DEFAULT_IDLE_THRESHOLD_SECONDS = 60

    val IDLE_THRESHOLD_PRESETS: List<Int> = listOf(30, 60, 120, 300, 600)
    val IDLE_THRESHOLD_LABELS: List<String> = listOf("30秒", "1分钟", "2分钟", "5分钟", "10分钟")

    const val REASON_CALL = "constraint_call"
    const val REASON_BUSY = "constraint_busy"
    const val REASON_INTERACTING = "constraint_interacting"
    const val REASON_IDLE_UNKNOWN = "constraint_idle_unknown"
    const val REASON_CHARGING = "constraint_charging"
    const val REASON_WIFI = "constraint_wifi"

    /** 通知「立即执行」显式补跑：只跳过运行约束检查，其余（锁屏/自动解锁/互斥/确认）照旧。 */
    const val ACTION_CONSTRAINT_RETRY = "dev.droidcue.app.action.RETRY_CONSTRAINT_WORKFLOW"

    data class DeviceSnapshot(
        val isLocked: Boolean,
        val isScreenInteractive: Boolean,
        val isInCall: Boolean,
        val gateHeld: Boolean,
        val interactionTrackingAvailable: Boolean,
        val lastInteractionAt: Long?,
        val trackingSince: Long,
        val now: Long,
        val isCharging: Boolean,
        val isWifiConnected: Boolean,
    )

    sealed interface Decision {
        data object Allow : Decision
        data class Skip(
            val reasonCode: String,
            val message: String,
        ) : Decision
    }

    enum class FireRoute { SCHEDULED, MISSED_RETRY, CONSTRAINT_RETRY, IGNORE }

    fun hasConstraints(onlyWhenIdle: Boolean, requireCharging: Boolean, requireWifi: Boolean): Boolean =
        onlyWhenIdle || requireCharging || requireWifi

    fun clampIdleThresholdSeconds(seconds: Int): Int =
        seconds.coerceIn(MIN_IDLE_THRESHOLD_SECONDS, MAX_IDLE_THRESHOLD_SECONDS)

    fun nearestIdleThresholdPresetIndex(seconds: Int): Int {
        val clamped = clampIdleThresholdSeconds(seconds)
        return IDLE_THRESHOLD_PRESETS.indices.minByOrNull { i ->
            kotlin.math.abs(IDLE_THRESHOLD_PRESETS[i] - clamped)
        } ?: 2
    }

    fun idleThresholdLabel(seconds: Int): String = when (val clamped = clampIdleThresholdSeconds(seconds)) {
        30 -> "30秒"
        60 -> "1分钟"
        120 -> "2分钟"
        300 -> "5分钟"
        600 -> "10分钟"
        else -> if (clamped % 60 == 0) "${clamped / 60}分钟" else "${clamped}秒"
    }

    fun evaluate(policy: WorkflowDefinition, snapshot: DeviceSnapshot): Decision = evaluate(
        onlyWhenIdle = policy.policy.onlyWhenIdle,
        idleThresholdSeconds = policy.policy.idleThresholdSeconds,
        requireCharging = policy.policy.requireCharging,
        requireWifi = policy.policy.requireWifi,
        snapshot = snapshot,
    )

    fun evaluate(
        onlyWhenIdle: Boolean,
        idleThresholdSeconds: Int,
        requireCharging: Boolean,
        requireWifi: Boolean,
        snapshot: DeviceSnapshot,
    ): Decision {
        // 未开启任何约束时完全放行（设备忙由既有 RunStart.Busy 路径处理）。
        if (!hasConstraints(onlyWhenIdle, requireCharging, requireWifi)) return Decision.Allow

        // 1) 正在通话（仅在空闲约束下有语义）。
        if (onlyWhenIdle && snapshot.isInCall) {
            return Decision.Skip(REASON_CALL, "手机正在通话中")
        }
        // 2) 有其他任务/流程占用（ExecutionGate 被占用）。
        if (snapshot.gateHeld) {
            return Decision.Skip(REASON_BUSY, "当前有其他任务正在执行")
        }
        // 3) 空闲判定：锁屏/灭屏视为空闲；亮屏解锁按「触发时刻回溯窗口」判断。
        if (onlyWhenIdle) {
            if (!snapshot.interactionTrackingAvailable) {
                return Decision.Skip(
                    REASON_IDLE_UNKNOWN,
                    "可能正在使用手机（无法确认是否空闲：无障碍交互追踪不可用）",
                )
            }
            if (!snapshot.isLocked && snapshot.isScreenInteractive) {
                val thresholdMs = clampIdleThresholdSeconds(idleThresholdSeconds) * 1000L
                val thresholdLabel = idleThresholdLabel(idleThresholdSeconds)
                val last = snapshot.lastInteractionAt
                if (last != null) {
                    // 窗口内无交互（含恰好落在窗口起点）→ 空闲；窗口内有交互 → 忙。
                    if (snapshot.now - last < thresholdMs) {
                        return Decision.Skip(
                            REASON_INTERACTING,
                            "可能正在使用手机（最近 ${thresholdLabel} 内有操作）",
                        )
                    }
                } else {
                    // 从未观测到交互：只有追踪起点不晚于窗口起点，才能证明整个窗口无操作。
                    val windowStart = snapshot.now - thresholdMs
                    if (snapshot.trackingSince <= 0L || snapshot.trackingSince > windowStart) {
                        return Decision.Skip(
                            REASON_IDLE_UNKNOWN,
                            "可能正在使用手机（无法确认是否空闲：交互追踪刚开始）",
                        )
                    }
                }
            }
        }
        // 4) 仅在充电时执行。
        if (requireCharging && !snapshot.isCharging) {
            return Decision.Skip(REASON_CHARGING, "手机未在充电")
        }
        // 5) 仅在连接 Wi-Fi 时执行。
        if (requireWifi && !snapshot.isWifiConnected) {
            return Decision.Skip(REASON_WIFI, "未连接 Wi-Fi")
        }
        return Decision.Allow
    }

    fun notificationContent(
        workflowId: String,
        workflowName: String,
        scheduledAt: Long,
        decision: Decision.Skip,
    ): WorkflowMissedRunPolicy.NotificationContent =
        WorkflowMissedRunPolicy.notificationContent(workflowId, workflowName, scheduledAt, decision.message)

    fun auditSummary(workflowName: String, scheduledAt: Long, decision: Decision.Skip): String {
        val name = workflowName.ifBlank { "未命名流程" }
        val time = WorkflowMissedRunPolicy.formatScheduledAt(scheduledAt)
        return "定时流程「$name」原定 $time 触发，因约束未满足（${decision.reasonCode}：${decision.message}）本次未自动执行，已通知用户"
    }

    /**
     * 广播路由：漏跑补跑与约束补跑均为显式用户操作，一律跳过运行约束检查与漏跑检测；
     * 普通到点触发才进入约束检查。
     */
    fun resolveFireRoute(
        action: String?,
        missedRetryExtra: Boolean,
        bypassConstraintsExtra: Boolean,
    ): FireRoute = when {
        missedRetryExtra || action == WorkflowMissedRunPolicy.ACTION_MISSED_RETRY -> FireRoute.MISSED_RETRY
        action == ACTION_CONSTRAINT_RETRY ||
            (bypassConstraintsExtra && action == WorkflowMissedRunPolicy.ACTION_RUN_WORKFLOW) -> FireRoute.CONSTRAINT_RETRY
        action == WorkflowMissedRunPolicy.ACTION_RUN_WORKFLOW -> FireRoute.SCHEDULED
        else -> FireRoute.IGNORE
    }

}
