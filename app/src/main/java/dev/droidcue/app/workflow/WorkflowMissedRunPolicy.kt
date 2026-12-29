package dev.droidcue.app.workflow

import dev.droidcue.app.data.Trigger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 定时流程漏跑判定与处理策略（纯 Kotlin，便于 JVM 单测）。
 *
 * 产品决定（替代 PRD FR-W11 的 WorkManager 自动补偿）：漏跑后不自动补跑，
 * 只通知用户并由用户点击「立即执行」决定是否补跑。
 */
object WorkflowMissedRunPolicy {
    /**
     * 宽限阈值：5 分钟。
     * 理由：AlarmManager 非精确闹钟、Doze/省电策略以及广播调度本身可能延迟数秒到数分钟；
     * 5 分钟内的迟到仍视为正常到点触发，避免轻微延迟被误报为漏跑；超过宽限才判定为漏跑。
     */
    const val GRACE_MS: Long = 5 * 60_000L

    const val ACTION_RUN_WORKFLOW = "dev.droidcue.app.action.RUN_WORKFLOW"
    const val ACTION_MISSED_RETRY = "dev.droidcue.app.action.RETRY_MISSED_WORKFLOW"

    /** 所有「定时流程未执行」通知（漏跑、锁屏、约束、忙）共用的标题。 */
    const val NOTIFICATION_TITLE = "DroidCue · 定时流程未执行"
    const val REASON_MISSED = "漏跑（设备关机、系统延迟或省电限制）"
    const val REASON_LOCKED = "到点触发时手机处于锁屏，且该流程未开启「锁屏时自动解锁」"
    const val REASON_BUSY = "当前有其他任务正在执行"

    /** 未执行通知 ID 区间，避开既有通知 ID（1001-1005 / 2001 / 3001）。 */
    const val NOTIFICATION_ID_BASE = 10_000
    const val NOTIFICATION_ID_SPAN = 1_000_000

    enum class Action { NONE, EXPIRE_ONCE, RESCHEDULE }

    enum class ScheduleRoute { SCHEDULED, MISSED_RETRY, IGNORE }

    data class Decision(
        val missed: Boolean,
        /** 最近一次已装载的原定触发时刻（毫秒）。 */
        val scheduledAt: Long?,
        val action: Action,
        /** 重排后的下一次触发时刻；once 过期或无法计算时为 null。 */
        val nextTriggerAt: Long?,
    )

    data class NotificationContent(
        val id: Int,
        val title: String,
        val text: String,
    )

    fun isMissed(trigger: Trigger, scheduledAt: Long?, now: Long, graceMs: Long = GRACE_MS): Boolean {
        if (trigger.type != "schedule" || scheduledAt == null) return false
        return now > scheduledAt + graceMs
    }

    /**
     * 输入 trigger / scheduledAt / now / grace，输出是否漏跑以及后续处理：
     * recurring（daily/workdays/interval）按 now 重排下一次未来触发；
     * once 视为已过期（停用流程并清计划）；
     * scheduledAt 缺失、未超宽限或非 schedule 触发均不判漏跑。
     */
    fun decide(
        trigger: Trigger,
        scheduledAt: Long?,
        now: Long,
        graceMs: Long = GRACE_MS,
    ): Decision {
        if (!isMissed(trigger, scheduledAt, now, graceMs)) {
            return Decision(missed = false, scheduledAt = scheduledAt, action = Action.NONE, nextTriggerAt = null)
        }
        val original = scheduledAt!!
        return if (trigger.kind == "once") {
            Decision(missed = true, scheduledAt = original, action = Action.EXPIRE_ONCE, nextTriggerAt = null)
        } else {
            val next = WorkflowScheduler.nextTriggerMillis(trigger, now)
            Decision(missed = true, scheduledAt = original, action = Action.RESCHEDULE, nextTriggerAt = next)
        }
    }

    /**
     * 闹钟/通知广播路由：补跑 extra 或补跑 action 一律走补跑分支，绝不再次进入漏跑检测与通知分支。
     */
    fun resolveRoute(action: String?, retryExtra: Boolean): ScheduleRoute = when {
        retryExtra || action == ACTION_MISSED_RETRY -> ScheduleRoute.MISSED_RETRY
        action == ACTION_RUN_WORKFLOW -> ScheduleRoute.SCHEDULED
        else -> ScheduleRoute.IGNORE
    }

    fun formatScheduledAt(scheduledAt: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(scheduledAt))

    /**
     * 通知按 workflowId 字符串 tag 隔离，彻底避免不同流程 ID 的哈希碰撞互相覆盖；
     * 同一流程仍复用同一 tag + ID 原地更新。
     */
    fun notificationTag(workflowId: String): String = workflowId

    /** 通知 ID（与 [notificationTag] 配合使用）；同流程重复通知可原地更新。 */
    fun notificationId(workflowId: String): Int {
        val hash = workflowId.hashCode() and 0x7FFFFFFF
        return NOTIFICATION_ID_BASE + (hash % NOTIFICATION_ID_SPAN)
    }

    /**
     * 统一的「定时流程未执行」通知文案：流程名 + 原定时间（MM-dd HH:mm）+ 具体原因。
     * 漏跑、锁屏、运行约束、忙碌等原因共用同一标题、渠道与每流程唯一通知 ID。
     */
    fun notificationContent(
        workflowId: String,
        workflowName: String,
        scheduledAt: Long,
        reason: String = REASON_MISSED,
    ): NotificationContent {
        val time = formatScheduledAt(scheduledAt)
        val name = workflowName.ifBlank { workflowId }
        return NotificationContent(
            id = notificationId(workflowId),
            title = NOTIFICATION_TITLE,
            text = "流程「$name」原定 $time 触发，本次未自动执行：$reason。点按「立即执行」直接运行一次，或忽略本通知。",
        )
    }
}
