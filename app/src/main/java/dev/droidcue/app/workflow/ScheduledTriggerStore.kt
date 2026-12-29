package dev.droidcue.app.workflow

import android.content.Context
import android.content.SharedPreferences
import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.newId
import kotlinx.serialization.Serializable
import java.util.Calendar

/**
 * 一次已装载的定时触发实例：原定时间 + 唯一代次令牌，并绑定装载时的流程版本/更新时间。
 * 闹钟广播携带 scheduledAt + token；任何重排/推进/取消都会换新令牌，旧广播因此失效。
 */
@Serializable
data class ScheduledTriggerInstance(
    val workflowId: String,
    val scheduledAt: Long,
    val token: String,
    val workflowVersion: Int = 0,
    val workflowUpdatedAt: Long = 0,
) {
    fun matchesWorkflow(workflow: WorkflowDefinition): Boolean =
        workflowId == workflow.id &&
            workflowVersion == workflow.version &&
            workflowUpdatedAt == workflow.updatedAt
}

/** N-04: explicit persisted trigger instance read outcome (never conflates corruption with deletion). */
sealed interface ScheduledTriggerReadResult {
    data class Found(val instance: ScheduledTriggerInstance) : ScheduledTriggerReadResult
    data object Missing : ScheduledTriggerReadResult
    data object Corrupt : ScheduledTriggerReadResult
    data class Unavailable(val error: Throwable) : ScheduledTriggerReadResult
}

interface ScheduledTriggerPersistence {
    fun read(workflowId: String): ScheduledTriggerReadResult
    fun write(instance: ScheduledTriggerInstance)
    fun remove(workflowId: String)
    fun snapshot(): Map<String, ScheduledTriggerInstance>

    /**
     * M14-03: raw persisted workflow ids including entries whose payload is corrupt/non-decodable.
     * Default falls back to decoded snapshot keys for legacy test doubles.
     */
    fun snapshotIds(): Set<String> = snapshot().keys
}

/** 跨重启保留 workflowId -> 已装载触发实例。 */
class SharedPrefsScheduledTriggerPersistence(
    context: Context,
    prefsOverride: SharedPreferences? = null,
) : ScheduledTriggerPersistence {
    private val prefs: SharedPreferences = prefsOverride
        ?: context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(workflowId: String): ScheduledTriggerReadResult {
        val key = key(workflowId)
        val raw = try {
            prefs.getString(key, null)
        } catch (t: Throwable) {
            // A non-String stored value (type corruption) is Corrupt; storage read failures are
            // Unavailable. Never collapse either into Missing.
            val exists = runCatching { prefs.contains(key) }.getOrDefault(false)
            return if (exists) ScheduledTriggerReadResult.Corrupt
            else ScheduledTriggerReadResult.Unavailable(t)
        }
        if (raw == null) {
            return try {
                if (prefs.all.containsKey(key)) ScheduledTriggerReadResult.Corrupt
                else ScheduledTriggerReadResult.Missing
            } catch (t: Throwable) {
                ScheduledTriggerReadResult.Unavailable(t)
            }
        }
        if (raw.isBlank()) return ScheduledTriggerReadResult.Corrupt
        return try {
            ScheduledTriggerReadResult.Found(
                AppJson.decodeFromString(ScheduledTriggerInstance.serializer(), raw),
            )
        } catch (_: Throwable) {
            ScheduledTriggerReadResult.Corrupt
        }
    }

    override fun write(instance: ScheduledTriggerInstance) {
        val encoded = AppJson.encodeToString(ScheduledTriggerInstance.serializer(), instance)
        // Synchronous commit: the alarm broadcast must never race ahead of its persisted instance.
        val written = prefs.edit().putString(key(instance.workflowId), encoded).commit()
        if (!written) throw IllegalStateException("定时触发计划写入失败")
    }

    override fun remove(workflowId: String) {
        val removed = prefs.edit().remove(key(workflowId)).commit()
        if (!removed) throw IllegalStateException("定时触发计划删除失败：$workflowId")
    }

    override fun snapshotIds(): Set<String> {
        val out = LinkedHashSet<String>()
        prefs.all.keys.forEach { k ->
            if (k.startsWith(KEY_PREFIX)) {
                // M14-03 residual: include empty/blank workflow ids too so illegal keys like
                // "scheduled_instance:" are revoked and removed instead of left behind.
                out += k.removePrefix(KEY_PREFIX)
            }
        }
        return out
    }

    override fun snapshot(): Map<String, ScheduledTriggerInstance> {
        val out = LinkedHashMap<String, ScheduledTriggerInstance>()
        prefs.all.forEach { (k, v) ->
            if (k.startsWith(KEY_PREFIX) && v is String) {
                val workflowId = k.removePrefix(KEY_PREFIX)
                runCatching { AppJson.decodeFromString(ScheduledTriggerInstance.serializer(), v) }
                    .getOrNull()
                    ?.let { out[workflowId] = it }
            }
        }
        return out
    }

    companion object {
        const val PREFS_NAME = "droidcue_scheduled_triggers"
        private const val KEY_PREFIX = "scheduled_instance:"
        private fun key(workflowId: String) = "$KEY_PREFIX$workflowId"
    }
}

/** 共享原子消费结果：原始实例、漏跑判定以及下一次实例（已写回持久层）。 */
data class TriggerConsumption(
    val instance: ScheduledTriggerInstance,
    val decision: WorkflowMissedRunPolicy.Decision,
    val next: ScheduledTriggerInstance?,
)

/**
 * 已装载触发实例的同步读写/原子消费入口。
 * claimMissed / consumeFire 在同一把锁内完成「读取 -> 校验实例与流程版本 -> 判定 -> 原子推进/清除」，
 * 正常到点、漏跑、取消、重排共享同一套消费语义：同一实例最多被消费一次。
 */
class ScheduledTriggerStore(
    private val persistence: ScheduledTriggerPersistence,
    private val tokenFactory: () -> String = { newId("trg") },
) {
    @Synchronized
    fun record(instance: ScheduledTriggerInstance) {
        persistence.write(instance)
    }

    @Synchronized
    fun read(workflowId: String): ScheduledTriggerReadResult = persistence.read(workflowId)

    @Synchronized
    fun clear(workflowId: String) {
        persistence.remove(workflowId)
    }

    @Synchronized
    fun snapshot(): Map<String, ScheduledTriggerInstance> = persistence.snapshot()

    /** M14-03: raw stored ids including corrupt entries. */
    @Synchronized
    fun allIds(): Set<String> = persistence.snapshotIds()

    /** 清除已删除/不再需要跟踪的流程标记（含无法解码的损坏条目）。 */
    @Synchronized
    fun clearAllMissing(validWorkflowIds: Set<String>) {
        persistence.snapshotIds().filterNot { it in validWorkflowIds }.forEach { persistence.remove(it) }
    }

    fun newInstance(workflow: WorkflowDefinition, scheduledAt: Long): ScheduledTriggerInstance =
        ScheduledTriggerInstance(
            workflowId = workflow.id,
            scheduledAt = scheduledAt,
            token = tokenFactory(),
            workflowVersion = workflow.version,
            workflowUpdatedAt = workflow.updatedAt,
        )

    /**
     * 广播到点消费：仅当广播携带的 scheduledAt/token 与当前持久化实例完全一致，且流程版本未变化时消费；
     * 已消费、已取消、已重排的旧广播一律返回 null（忽略）。
     */
    @Synchronized
    fun consumeFire(
        workflow: WorkflowDefinition,
        firedScheduledAt: Long,
        firedToken: String?,
        now: Long,
        graceMs: Long = WorkflowMissedRunPolicy.GRACE_MS,
    ): TriggerConsumption? {
        val current = (persistence.read(workflow.id) as? ScheduledTriggerReadResult.Found)?.instance
            ?: return null
        if (!current.matchesWorkflow(workflow)) return null
        if (firedScheduledAt <= 0L || firedScheduledAt != current.scheduledAt) return null
        if (firedToken.isNullOrBlank() || firedToken != current.token) return null
        return consumeLocked(workflow, current, now, graceMs)
    }

    /**
     * 巡检/启动漏跑认领：仅当当前实例超过宽限且流程版本仍匹配时原子消费并返回；否则返回 null。
     */
    @Synchronized
    fun claimMissed(
        workflow: WorkflowDefinition,
        now: Long,
        graceMs: Long = WorkflowMissedRunPolicy.GRACE_MS,
    ): TriggerConsumption? {
        val current = (persistence.read(workflow.id) as? ScheduledTriggerReadResult.Found)?.instance
            ?: return null
        if (!current.matchesWorkflow(workflow)) return null
        val decision = WorkflowMissedRunPolicy.decide(workflow.trigger, current.scheduledAt, now, graceMs)
        if (!decision.missed) return null
        return consumeLocked(workflow, current, now, graceMs, precomputed = decision)
    }

    private fun consumeLocked(
        workflow: WorkflowDefinition,
        current: ScheduledTriggerInstance,
        now: Long,
        graceMs: Long,
        precomputed: WorkflowMissedRunPolicy.Decision? = null,
    ): TriggerConsumption {
        val decision = precomputed
            ?: WorkflowMissedRunPolicy.decide(workflow.trigger, current.scheduledAt, now, graceMs)
        val next = if (decision.action == WorkflowMissedRunPolicy.Action.EXPIRE_ONCE || workflow.trigger.kind == "once") {
            null
        } else {
            WorkflowScheduler.nextTriggerMillis(workflow.trigger, now)
                ?.let { newInstance(workflow, it) }
        }
        if (next != null) persistence.write(next) else persistence.remove(workflow.id)
        return TriggerConsumption(instance = current, decision = decision, next = next)
    }
}

/**
 * 调度维护决策（纯 Kotlin，供启动/开机完整重排与周期巡检共用）。
 * - 未到期或仍在宽限内的计划一律保留原实例/原定时间（幂等，不推迟间隔闹钟、不取消宽限内 once）。
 * - 只有确实漏跑才原子认领；实例缺失或完整重排时才重新计算下一次计划。
 */
sealed interface ScheduledMaintenance {
    /** 保留现有触发实例；[rearm] 为 true 时仅按原 scheduledAt/token 重装系统闹钟。 */
    data class Keep(val instance: ScheduledTriggerInstance, val rearm: Boolean) : ScheduledMaintenance
    /** 没有可用实例，已按 now 重新计算并持久化新计划。 */
    data class Replanned(val instance: ScheduledTriggerInstance) : ScheduledMaintenance
    /** 已认领一次漏跑（实例已推进/清除），调用方负责停用 once、审计与通知。 */
    data class Missed(val consumption: TriggerConsumption) : ScheduledMaintenance
    /** 流程停用/非定时/无法计算下一次触发：已清除计划。 */
    data object Cleared : ScheduledMaintenance
    /** N-04: 触发计划读取失败（Unavailable）：保留原计划与闹钟，等待下次重试，不得当作缺失清除。 */
    data object Deferred : ScheduledMaintenance
}

class ScheduledRunCoordinator(
    private val store: ScheduledTriggerStore,
) {
    /**
     * [full] = true：启动/开机/时区时间变更/包替换的完整重排（保留未到期实例并重装系统闹钟）。
     * [full] = false：周期巡检，只做漏跑检查；未漏跑时绝不改写计划/令牌。
     */
    @Synchronized
    fun planReschedule(workflow: WorkflowDefinition, now: Long, full: Boolean): ScheduledMaintenance {
        if (!workflow.enabled || workflow.trigger.type != "schedule") {
            store.clear(workflow.id)
            return ScheduledMaintenance.Cleared
        }
        when (val read = store.read(workflow.id)) {
            is ScheduledTriggerReadResult.Found -> {
                val current = read.instance
                if (!current.matchesWorkflow(workflow)) {
                    // 流程配置已被修改/重排；周期巡检不覆盖用户的新配置，等 UI 保存时重新排程。
                    if (!full) return ScheduledMaintenance.Keep(current, rearm = false)
                    store.clear(workflow.id)
                    return scheduleFresh(workflow, now)
                }
                if (WorkflowMissedRunPolicy.isMissed(workflow.trigger, current.scheduledAt, now)) {
                    val claimed = store.claimMissed(workflow, now)
                        ?: return ScheduledMaintenance.Keep(current, rearm = false)
                    return ScheduledMaintenance.Missed(claimed)
                }
                // 未到期，或已过原定时间但仍在宽限内：保留原实例与原定时间。
                return ScheduledMaintenance.Keep(current, rearm = full)
            }
            ScheduledTriggerReadResult.Missing -> return scheduleFresh(workflow, now)
            ScheduledTriggerReadResult.Corrupt -> {
                // N-04/M-2: isolate the corrupt payload, then apply the SAME missed/grace decision
                // as the Found branch for every trigger kind using the original scheduled time
                // derivable from the authoritative workflow (once atMillis; daily/workdays today's
                // configured time). Never silently drop a grace-period run or a missed notification.
                store.clear(workflow.id)
                val at = configuredScheduledAt(workflow, now)
                if (at != null && at <= now) {
                    if (WorkflowMissedRunPolicy.isMissed(workflow.trigger, at, now)) {
                        val decision = WorkflowMissedRunPolicy.decide(workflow.trigger, at, now)
                        val synthetic = store.newInstance(workflow, at)
                        val next = if (decision.action == WorkflowMissedRunPolicy.Action.EXPIRE_ONCE ||
                            workflow.trigger.kind == "once"
                        ) {
                            null
                        } else {
                            decision.nextTriggerAt?.let { store.newInstance(workflow, it) }
                        }
                        if (next != null) store.record(next)
                        return ScheduledMaintenance.Missed(
                            TriggerConsumption(instance = synthetic, decision = decision, next = next),
                        )
                    }
                    // Still inside the grace window: repair with a fresh token bound to the
                    // original scheduled time so the alarm can still fire as a normal late run.
                    val repaired = store.newInstance(workflow, at)
                    store.record(repaired)
                    return ScheduledMaintenance.Replanned(repaired)
                }
                return scheduleFresh(workflow, now)
            }
            is ScheduledTriggerReadResult.Unavailable -> return ScheduledMaintenance.Deferred
        }
    }

    /**
     * M-2: original scheduled time derivable from the workflow configuration when the persisted
     * trigger payload is corrupt. once uses atMillis; daily/workdays use today's configured HH:mm
     * (workdays returns null on a weekend so fresh scheduling jumps to the next workday); interval
     * has no wall-clock anchor and falls back to scheduleFresh. M-2 residual: today's HH:mm slot
     * cannot belong to the current definition when the workflow was saved/modified at or after that
     * slot (updatedAt >= at), so fall back to scheduleFresh instead of fabricating a grace/missed run.
     */
    private fun configuredScheduledAt(workflow: WorkflowDefinition, now: Long): Long? {
        val trigger = workflow.trigger
        return when (trigger.kind) {
            "once" -> trigger.atMillis
            "daily", "workdays" -> {
                val parts = trigger.time?.split(":") ?: return null
                if (parts.size != 2) return null
                val hour = parts[0].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
                val minute = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
                val cal = Calendar.getInstance().apply {
                    timeInMillis = now
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (trigger.kind == "workdays") {
                    val day = cal.get(Calendar.DAY_OF_WEEK)
                    if (day == Calendar.SATURDAY || day == Calendar.SUNDAY) return null
                }
                val at = cal.timeInMillis
                if (workflow.updatedAt >= at) return null
                at
            }
            else -> null
        }
    }

    private fun scheduleFresh(workflow: WorkflowDefinition, now: Long): ScheduledMaintenance {
        val next = WorkflowScheduler.nextTriggerMillis(workflow.trigger, now)
        if (next == null) {
            store.clear(workflow.id)
            return ScheduledMaintenance.Cleared
        }
        val instance = store.newInstance(workflow, next)
        store.record(instance)
        return ScheduledMaintenance.Replanned(instance)
    }

    /** 正常闹钟广播：原子消费当前实例并返回是否漏跑/到点；旧/已消费广播返回 null。 */
    @Synchronized
    fun consumeFire(
        workflow: WorkflowDefinition,
        firedScheduledAt: Long,
        firedToken: String?,
        now: Long,
        graceMs: Long = WorkflowMissedRunPolicy.GRACE_MS,
    ): TriggerConsumption? = store.consumeFire(workflow, firedScheduledAt, firedToken, now, graceMs)
}
