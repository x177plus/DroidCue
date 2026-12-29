package dev.droidcue.app.workflow

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.AuditEntry
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowReadResult
import dev.droidcue.app.service.NotificationHelper
import dev.droidcue.app.task.DataClearBarrier
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

sealed interface ScheduledFireResult {
    /** 旧代次/已消费/配置版本不匹配的广播：直接忽略。 */
    data object Ignored : ScheduledFireResult
    /** 已原子认领漏跑并完成计划推进/停用、审计与通知。 */
    data object MissedHandled : ScheduledFireResult
    /** 正常到点：计划已推进（或 once 已自动停用），由调用方继续约束/锁屏/执行判断。 */
    data class Due(
        val workflow: WorkflowDefinition,
        val instance: ScheduledTriggerInstance,
        val onceAutoDisabled: Boolean,
        /** H10-01/H10-02: generation frozen before the workflow definition was read. */
        val dataEpoch: Long = 0L,
    ) : ScheduledFireResult
}

data class RetryClaim(
    val credential: ScheduledRetryCredential,
    val workflow: WorkflowDefinition,
)

/** M19-06: explicit retry credential validation outcome (temporary read failure != invalid). */
sealed interface RetryValidationResult {
    data class Valid(val claim: RetryClaim) : RetryValidationResult
    data class Invalid(val message: String) : RetryValidationResult
    data class Unavailable(val message: String) : RetryValidationResult
}

/**
 * M14-05/M14 residual: versioned durable work order for clear-all-data scheduler cleanup.
 * Persisted BEFORE any trigger / retry / notification / alarm revocation so a crash or failed
 * revocation can be retried after a process restart (the work order is removed only after all
 * resources are confirmed revoked). Corrupt/unsupported records are quarantined and rebuilt from
 * salvageable IDs plus stable trigger/retry storage keys instead of blocking scheduling forever.
 */
@Serializable
data class PersistedClearCleanup(
    val version: Int = CLEANUP_WORK_ORDER_VERSION,
    val needTriggerSnapshot: Boolean = true,
    val needRetrySnapshot: Boolean = true,
    val triggerIds: List<String> = emptyList(),
    val retryIds: List<String> = emptyList(),
    val notificationIds: List<String> = emptyList(),
    val alarmIds: List<String> = emptyList(),
    val lastError: String? = null,
) {
    companion object {
        const val CLEANUP_WORK_ORDER_VERSION = 2
        const val MIN_SUPPORTED_VERSION = 1
    }
}

/**
 * L-2: explicit delete/rollback snapshot of the persisted trigger plan. Never folds Corrupt or
 * Unavailable into Missing: a corrupt payload keeps its workflow id so rollback leaves it
 * isolated for patrol repair instead of fabricating/restoring a wrong instance.
 */
sealed interface ScheduledPlanSnapshot {
    data class Present(val instance: ScheduledTriggerInstance) : ScheduledPlanSnapshot
    data class Corrupt(val workflowId: String) : ScheduledPlanSnapshot
    data class Unavailable(val workflowId: String, val error: Throwable) : ScheduledPlanSnapshot
    data class Missing(val workflowId: String) : ScheduledPlanSnapshot
}

interface ClearCleanupWorkOrderPersistence {
    fun load(): PersistedClearCleanup?
    fun save(order: PersistedClearCleanup)
    fun clear()

    /**
     * M14-05 residual: isolate a corrupt/unsupported work order and return its best-effort
     * salvageable order (IDs persisted before corruption). Production implementations keep a
     * quarantine copy; the default removes the record for legacy test doubles.
     */
    fun recoverCorrupt(): PersistedClearCleanup? {
        clear()
        return null
    }
}

class SharedPrefsClearCleanupWorkOrderPersistence(
    context: Context,
    prefsOverride: SharedPreferences? = null,
) : ClearCleanupWorkOrderPersistence {
    private val prefs: SharedPreferences = prefsOverride
        ?: context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): PersistedClearCleanup? {
        val stored = prefs.all[KEY] ?: return null
        if (stored !is String) throw IllegalStateException("清理工单数据类型损坏")
        val decoded = AppJson.decodeFromString(PersistedClearCleanup.serializer(), stored)
        if (decoded.version !in PersistedClearCleanup.MIN_SUPPORTED_VERSION..
            PersistedClearCleanup.CLEANUP_WORK_ORDER_VERSION
        ) {
            throw IllegalStateException("不支持的清理工单版本：${decoded.version}")
        }
        return decoded
    }

    override fun save(order: PersistedClearCleanup) {
        val encoded = AppJson.encodeToString(
            PersistedClearCleanup.serializer(),
            order.copy(version = PersistedClearCleanup.CLEANUP_WORK_ORDER_VERSION),
        )
        if (!prefs.edit().putString(KEY, encoded).commit()) {
            throw IllegalStateException("调度清理工单持久化失败")
        }
    }

    override fun clear() {
        if (!prefs.contains(KEY)) return
        if (!prefs.edit().remove(KEY).commit()) {
            throw IllegalStateException("调度清理工单删除失败")
        }
    }

    /**
     * M16-04/M16-05: preserve the corrupt raw payload under [QUARANTINE_KEY] AND atomically write
     * a recoverable rebuilt work order (salvaged IDs + rescan flags) into the primary key in the
     * SAME commit, so a crash immediately after quarantine can never lose old alarm/notification
     * IDs. Each array field is parsed independently with regex/raw fallback (truncated arrays
     * included), so one damaged field never blocks other valid arrays.
     */
    override fun recoverCorrupt(): PersistedClearCleanup? {
        val stored = prefs.all[KEY] ?: return null
        val raw = stored as? String ?: stored.toString()
        val salvaged = if (stored is String) salvageCleanupOrder(raw) else null
        val rebuilt = (salvaged ?: PersistedClearCleanup()).copy(
            version = PersistedClearCleanup.CLEANUP_WORK_ORDER_VERSION,
            needTriggerSnapshot = true,
            needRetrySnapshot = true,
            lastError = "清理工单损坏或版本不兼容，已隔离并按可用记录重建",
        )
        val encoded = AppJson.encodeToString(PersistedClearCleanup.serializer(), rebuilt)
        val ok = prefs.edit()
            .putString(QUARANTINE_KEY, raw)
            .putString(KEY, encoded)
            .commit()
        if (!ok) throw IllegalStateException("损坏清理工单隔离保存失败")
        return rebuilt
    }

    private fun salvageCleanupOrder(raw: String): PersistedClearCleanup? {
        val fields = listOf("triggerIds", "retryIds", "notificationIds", "alarmIds")
        val lists = LinkedHashMap<String, List<String>>()
        val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        fields.forEach { field ->
            val parsed = obj?.get(field)?.let { element ->
                if (element !is kotlinx.serialization.json.JsonArray) {
                    null
                } else {
                    element.mapNotNull { item ->
                        val prim = item as? kotlinx.serialization.json.JsonPrimitive ?: return@mapNotNull null
                        runCatching { prim.contentOrNull }.getOrNull()
                    }
                }
            }
            lists[field] = parsed ?: recoverArrayFieldFromRaw(raw, field)
        }
        val hasIds = lists.values.any { it.isNotEmpty() }
        if (obj == null && !hasIds) return null
        return PersistedClearCleanup(
            version = PersistedClearCleanup.CLEANUP_WORK_ORDER_VERSION,
            needTriggerSnapshot = true,
            needRetrySnapshot = true,
            triggerIds = lists["triggerIds"].orEmpty().distinct(),
            retryIds = lists["retryIds"].orEmpty().distinct(),
            notificationIds = lists["notificationIds"].orEmpty().distinct(),
            alarmIds = lists["alarmIds"].orEmpty().distinct(),
            lastError = "清理工单损坏或版本不兼容，已隔离并按可用记录重建",
        )
    }

    /** M16-05: raw/truncated-array fallback for a single field (does not require closing ]). */
    private fun recoverArrayFieldFromRaw(raw: String, field: String): List<String> {
        val arrayMatch = Regex("\"$field\"\\s*:\\s*\\[([^\\]]*)(?:\\]|$)").find(raw) ?: return emptyList()
        return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(arrayMatch.groupValues[1])
            .map { match ->
                val literal = match.groupValues[1]
                runCatching {
                    Json.parseToJsonElement("\"$literal\"").jsonPrimitive.content
                }.getOrDefault(literal)
            }
            .toList()
    }

    companion object {
        const val PREFS_NAME = "droidcue_scheduler_cleanup"
        const val QUARANTINE_KEY = "quarantined_clear_cleanup"
        private const val KEY = "pending_clear_cleanup"
    }
}

class WorkflowScheduler(
    context: Context,
    private val db: AppDatabase,
    triggerPersistence: ScheduledTriggerPersistence = SharedPrefsScheduledTriggerPersistence(context),
    retryPersistence: ScheduledRetryPersistence = SharedPrefsScheduledRetryPersistence(context),
    /** H10-02: shared TaskEngine data-clear generation barrier (wired in AppContainer). */
    private val dataBarrier: DataClearBarrier? = null,
    private val cleanupPersistence: ClearCleanupWorkOrderPersistence =
        SharedPrefsClearCleanupWorkOrderPersistence(context),
) {
    private val appContext = context.applicationContext
    private val triggerStore = ScheduledTriggerStore(triggerPersistence)
    private val coordinator = ScheduledRunCoordinator(triggerStore)
    private val retryStore = ScheduledRetryStore(retryPersistence)
    /** H10-02 test hook: runs after missed-run claim/version checks and before audit/retry/notify writes. */
    @Volatile internal var beforeMissedAuditWriteHook: (() -> Unit)? = null
    /** H10-02 residual test hook: runs after freezing the data epoch and before schedule writes. */
    @Volatile internal var beforeScheduleWriteHook: (() -> Unit)? = null
    /** H10-02 residual test hook: runs after freezing the data epoch and before cancel clears. */
    @Volatile internal var beforeCancelWriteHook: (() -> Unit)? = null
    /** M12-01 residual test hooks: inject AlarmManager/notification revocation failures. */
    @Volatile internal var cancelAlarmHook: ((String) -> Unit)? = null
    @Volatile internal var cancelNotificationHook: ((String) -> Unit)? = null
    /** M16-07/M17-07 test hook: inject AlarmManager installation failures after PI creation. */
    @Volatile internal var armHook: ((String) -> Unit)? = null
    /** M17-07 test hook: force exact/inexact installation branch coverage. */
    @Volatile internal var exactAlarmCapabilityOverride: Boolean? = null
    private val alarmInstallLock = Any()
    private val pendingAlarmInstalls = LinkedHashSet<String>()
    @Volatile private var lastAlarmInstallError: String? = null

    /**
     * M12-01/M14-05: every old-generation trigger/retry/notification/alarm revocation is
     * tracked until confirmed and persisted as a work order; failed items gate all new-generation
     * scheduler entries and are retried on the next scheduler call, at startup, or explicitly.
     */
    private val clearCleanupLock = Any()
    @Volatile private var pendingClearCleanup: PendingClearCleanup? = null
    @Volatile private var cleanupLoadError: String? = null

    private class PendingClearCleanup {
        var needTriggerSnapshot: Boolean = true
        var needRetrySnapshot: Boolean = true
        val triggerIds = LinkedHashSet<String>()
        val retryIds = LinkedHashSet<String>()
        val notificationIds = LinkedHashSet<String>()
        val alarmIds = LinkedHashSet<String>()
        var lastError: String? = null

        fun toPersisted(): PersistedClearCleanup = PersistedClearCleanup(
            version = PersistedClearCleanup.CLEANUP_WORK_ORDER_VERSION,
            needTriggerSnapshot = needTriggerSnapshot,
            needRetrySnapshot = needRetrySnapshot,
            triggerIds = triggerIds.toList(),
            retryIds = retryIds.toList(),
            notificationIds = notificationIds.toList(),
            alarmIds = alarmIds.toList(),
            lastError = lastError,
        )

        companion object {
            fun fromPersisted(order: PersistedClearCleanup): PendingClearCleanup =
                PendingClearCleanup().apply {
                    needTriggerSnapshot = order.needTriggerSnapshot
                    needRetrySnapshot = order.needRetrySnapshot
                    triggerIds += order.triggerIds
                    retryIds += order.retryIds
                    notificationIds += order.notificationIds
                    alarmIds += order.alarmIds
                    lastError = order.lastError
                }
        }
    }

    init {
        loadPersistedCleanupLocked()
    }

    private data class GuardedValue<T>(val value: T)

    private fun loadPersistedCleanupLocked(): PendingClearCleanup? {
        if (pendingClearCleanup != null) return pendingClearCleanup
        return try {
            val persisted = cleanupPersistence.load()
            cleanupLoadError = null
            persisted?.let {
                PendingClearCleanup.fromPersisted(it).also { plan -> pendingClearCleanup = plan }
            }
        } catch (t: Throwable) {
            val loadMessage = t.message ?: t.javaClass.simpleName
            try {
                // M14-05 residual: isolate the corrupt/unsupported record, keep its salvageable
                // IDs, and rebuild the work order by enumerating stable trigger/retry storage keys
                // (including corrupt/empty keys) so cleanup can self-heal across restarts.
                val salvaged = cleanupPersistence.recoverCorrupt()
                val plan = PendingClearCleanup.fromPersisted(salvaged ?: PersistedClearCleanup())
                plan.needTriggerSnapshot = true
                plan.needRetrySnapshot = true
                plan.lastError = "清理工单损坏或版本不兼容，已隔离并重建待清理记录：$loadMessage"
                cleanupLoadError = null
                plan.also { pendingClearCleanup = it }
            } catch (recoverError: Throwable) {
                cleanupLoadError = "读取清理工单失败：$loadMessage；隔离损坏记录失败：" +
                    (recoverError.message ?: recoverError.javaClass.simpleName)
                null
            }
        }
    }

    fun dataClearCleanupPending(): Boolean =
        pendingClearCleanup != null || cleanupLoadError != null

    fun dataClearCleanupError(): String? =
        pendingClearCleanup?.lastError ?: cleanupLoadError

    /** M12-01/M14-05: explicit compensation retry; true once all old resources are revoked. */
    fun retryDataClearCleanup(): Boolean {
        synchronized(clearCleanupLock) {
            val plan = loadPersistedCleanupLocked() ?: return cleanupLoadError == null
            return attemptClearCleanupLocked(plan)
        }
    }

    /** M14-04: true only when cleanup is ready and [epoch] is still current. */
    fun isReadyForEpoch(epoch: Long): Boolean {
        if (!ensureDataClearCleanupReady()) return false
        return epochCurrent(epoch) && pendingClearCleanup == null && cleanupLoadError == null
    }

    private fun ensureDataClearCleanupReady(): Boolean {
        val barrier = dataBarrier
        if (barrier != null && !barrier.awaitDataClearCleanup()) return false
        synchronized(clearCleanupLock) {
            val plan = loadPersistedCleanupLocked()
            if (cleanupLoadError != null) return false
            if (plan == null) return true
            return attemptClearCleanupLocked(plan)
        }
    }

    private fun attemptClearCleanupLocked(plan: PendingClearCleanup): Boolean {
        val errors = mutableListOf<String>()
        if (plan.needTriggerSnapshot) {
            try {
                // M14-03: enumerate raw keys so corrupt/non-decodable entries are revoked too.
                val ids = triggerStore.allIds()
                plan.triggerIds += ids
                plan.notificationIds += ids
                plan.alarmIds += ids
                plan.needTriggerSnapshot = false
            } catch (t: Throwable) {
                errors += "读取触发器计划失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
        if (plan.needRetrySnapshot) {
            try {
                val ids = retryStore.allIds()
                plan.retryIds += ids
                plan.notificationIds += ids
                plan.alarmIds += ids
                plan.needRetrySnapshot = false
            } catch (t: Throwable) {
                errors += "读取补跑凭据失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
        // M14-05: persist the full work order BEFORE deleting any recoverable identity or
        // cancelling system resources so a crash/failure survives process restart.
        if (errors.isEmpty()) {
            try {
                cleanupPersistence.save(plan.toPersisted())
            } catch (t: Throwable) {
                errors += "持久化清理工单失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
        if (errors.isEmpty()) {
            plan.triggerIds.toList().forEach { id ->
                try {
                    triggerStore.clear(id)
                    plan.triggerIds.remove(id)
                } catch (t: Throwable) {
                    errors += "删除触发器计划($id)失败：${t.message ?: t.javaClass.simpleName}"
                }
            }
            plan.retryIds.toList().forEach { id ->
                try {
                    retryStore.remove(id)
                    plan.retryIds.remove(id)
                } catch (t: Throwable) {
                    errors += "删除补跑凭据($id)失败：${t.message ?: t.javaClass.simpleName}"
                }
            }
            plan.notificationIds.toList().forEach { id ->
                try {
                    cancelNotificationChecked(id)
                    plan.notificationIds.remove(id)
                } catch (t: Throwable) {
                    errors += "撤销定时通知($id)失败：${t.message ?: t.javaClass.simpleName}"
                }
            }
            plan.alarmIds.toList().forEach { id ->
                try {
                    cancelAlarmChecked(id)
                    plan.alarmIds.remove(id)
                } catch (t: Throwable) {
                    errors += "撤销系统闹钟($id)失败：${t.message ?: t.javaClass.simpleName}"
                }
            }
        }
        val complete = errors.isEmpty() &&
            !plan.needTriggerSnapshot && !plan.needRetrySnapshot &&
            plan.triggerIds.isEmpty() && plan.retryIds.isEmpty() &&
            plan.notificationIds.isEmpty() && plan.alarmIds.isEmpty()
        if (complete) {
            try {
                cleanupPersistence.clear()
            } catch (t: Throwable) {
                errors += "删除清理工单失败：${t.message ?: t.javaClass.simpleName}"
            }
            if (errors.isEmpty()) {
                plan.lastError = null
                if (pendingClearCleanup === plan) pendingClearCleanup = null
                return true
            }
        }
        plan.lastError = errors.joinToString("；").ifBlank {
            plan.lastError ?: "定时清理尚未完成"
        }
        // Best-effort error update to the persisted work order (IDs already persisted above).
        runCatching { cleanupPersistence.save(plan.toPersisted()) }
        return false
    }

    private fun currentEpoch(): Long = dataBarrier?.currentDataEpoch() ?: 0L

    private fun <T> guarded(epoch: Long, block: () -> T): T? {
        val barrier = dataBarrier ?: return block()
        return barrier.withDataEpoch(epoch, block)
    }

    private fun epochCurrent(epoch: Long): Boolean =
        dataBarrier == null || dataBarrier.currentDataEpoch() == epoch

    /**
     * M14-04: freeze a stable generation only while no data-clear cleanup is pending. Waiting is
     * done outside the write lock and interrupted waits fail closed (null).
     */
    private fun acquireStableEpoch(requestedEpoch: Long? = null): Long? {
        if (!ensureDataClearCleanupReady()) return null
        val barrier = dataBarrier
        val epoch = if (barrier != null) {
            barrier.stableDataEpoch() ?: return null
        } else {
            0L
        }
        if (requestedEpoch != null && epoch != requestedEpoch) return null
        if (pendingClearCleanup != null || cleanupLoadError != null) return null
        return epoch
    }

    /**
     * 启动 / 开机 / 时间或时区变更 / 包替换的完整重排：
     * 先做漏跑检查（必须在覆盖 scheduledAt 之前），但保留尚未到期或仍在宽限内的原触发实例/原定时间，
     * 只按原 scheduledAt 重装系统闹钟（不会把间隔闹钟不断往后推）。
     */
    @Synchronized
    fun rescheduleAll(now: Long = System.currentTimeMillis()) {
        try {
            val epoch = acquireStableEpoch() ?: return
            val listResult = guarded(epoch) { GuardedValue(db.readWorkflowList()) }?.value ?: return
            if (listResult.error != null) return
            val workflows = listResult.workflows
            if (!epochCurrent(epoch)) return
            if (guarded(epoch) {
                    // M19-05: corrupt rows keep their existing trigger plan (not treated as missing).
                    triggerStore.clearAllMissing(workflows.map { it.id }.toSet() + listResult.corruptedIds)
                    true
                } != true
            ) {
                return
            }
            workflows.forEach { wf ->
                if (!epochCurrent(epoch)) return
                if (wf.enabled && wf.trigger.type == "schedule") {
                    val action = guarded(epoch) { GuardedValue(coordinator.planReschedule(wf, now, full = true)) }?.value
                        ?: return
                    when (action) {
                        is ScheduledMaintenance.Keep -> {
                            // M18-05/M19-05: re-read the current workflow version inside the SAME
                            // epoch write barrier and revalidate the instance before arming.
                            if (revalidateAndArm(epoch, wf, action.instance) != RevalidateArmResult.ARMED) {
                                return@forEach
                            }
                        }
                        is ScheduledMaintenance.Replanned -> {
                            if (revalidateAndArm(epoch, wf, action.instance) != RevalidateArmResult.ARMED) {
                                return@forEach
                            }
                        }
                        is ScheduledMaintenance.Missed ->
                            handleMissedConsumption(wf, action.consumption, now, epoch)
                        ScheduledMaintenance.Cleared -> {
                            guarded(epoch) { clearAlarmInstallFailure(wf.id) }
                            guarded(epoch) { cancelAlarm(wf.id) }
                        }
                        // N-04: trigger payload read is temporarily unavailable; keep the plan and alarm.
                        ScheduledMaintenance.Deferred -> Unit
                    }
                } else {
                    // Clear stale plans/alarms without touching an existing not-executed notification
                    // (a once workflow auto-disabled after firing must keep its retry path).
                    guarded(epoch) {
                        triggerStore.clear(wf.id)
                        cancelAlarm(wf.id)
                    }
                }
            }
        } finally {
            runCatching { WorkflowMissedRunWorker.ensureScheduled(appContext) }
        }
    }

    /**
     * 周期巡检（WorkManager 每 15 分钟）：
     * 只做漏跑认领与缺失计划恢复；未漏跑时绝不改写触发实例/原定时间，也不取消宽限内的 once。
     */
    @Synchronized
    fun checkMissedRuns(now: Long = System.currentTimeMillis()) {
        try {
            val epoch = acquireStableEpoch() ?: return
            val listResult = guarded(epoch) { GuardedValue(db.readWorkflowList()) }?.value ?: return
            if (listResult.error != null) return
            val workflows = listResult.workflows
            if (!epochCurrent(epoch)) return
            if (guarded(epoch) {
                    // M19-05: corrupt rows retain their plans instead of being deleted as missing.
                    triggerStore.clearAllMissing(workflows.map { it.id }.toSet() + listResult.corruptedIds)
                    true
                } != true
            ) {
                return
            }
            workflows.forEach { wf ->
                if (!epochCurrent(epoch)) return
                if (!wf.enabled || wf.trigger.type != "schedule") return@forEach
                val action = guarded(epoch) { GuardedValue(coordinator.planReschedule(wf, now, full = false)) }?.value
                    ?: return
                when (action) {
                    is ScheduledMaintenance.Keep -> {
                        // M18-05/M19-05: re-read current workflow version inside the same epoch
                        // barrier and revalidate the instance before rearming; a concurrent UI
                        // save of v2 must never be followed by patrol reinstalling old v1.
                        if (revalidateAndArm(epoch, wf, action.instance) != RevalidateArmResult.ARMED) {
                            return@forEach
                        }
                    }
                    is ScheduledMaintenance.Replanned -> {
                        if (revalidateAndArm(epoch, wf, action.instance) != RevalidateArmResult.ARMED) {
                            return@forEach
                        }
                    }
                    is ScheduledMaintenance.Missed ->
                        handleMissedConsumption(wf, action.consumption, now, epoch)
                    ScheduledMaintenance.Cleared -> {
                        guarded(epoch) { clearAlarmInstallFailure(wf.id) }
                        guarded(epoch) { cancelAlarm(wf.id) }
                    }
                    // N-04: trigger payload read is temporarily unavailable; keep the plan and alarm.
                    ScheduledMaintenance.Deferred -> Unit
                }
            }
        } finally {
            runCatching { WorkflowMissedRunWorker.ensureScheduled(appContext) }
        }
    }

    /**
     * UI 保存/启用流程时的排程入口：配置变化会生成新的触发实例（新令牌），并撤销旧的「未执行」通知补跑凭据。
     * H10-02 残余：入口先冻结数据代次，触发器/闹钟/补跑通知的全部写入在同一代次屏障内完成，
     * 与清除全部数据并发时旧代次不会在清除完成后重建本地计划。
     */
    fun schedule(
        workflow: WorkflowDefinition,
        now: Long = System.currentTimeMillis(),
        /**
         * H12-01/H10-02 residual: snapshot epoch captured BEFORE the caller read the workflow
         * definition. Old snapshots must not borrow the new generation and schedule stale plans.
         * Null freezes a stable current epoch at the entry.
         */
        dataEpoch: Long? = null,
    ): Boolean {
        val epoch = acquireStableEpoch(dataEpoch) ?: return false
        // H10-02: hook runs after freezing the epoch and OUTSIDE the scheduler monitor so a paused
        // old-generation schedule can never block a real new-generation schedule from installing
        // its plan before the old one resumes.
        beforeScheduleWriteHook?.let { runCatching { it() } }
        if (!epochCurrent(epoch)) return false
        val applied = synchronized(this) {
            if (!ensureDataClearCleanupReady()) return@synchronized false
            if (!epochCurrent(epoch)) return@synchronized false
            runCatching {
                guarded(epoch) {
                    clearRetryNotificationLocked(workflow.id)
                    cancelAlarm(workflow.id)
                    if (!workflow.enabled || workflow.trigger.type != "schedule") {
                        triggerStore.clear(workflow.id)
                        clearAlarmInstallFailure(workflow.id)
                        GuardedValue(true)
                    } else {
                        val next = nextTriggerMillis(workflow.trigger, now)
                        if (next == null) {
                            // M17-08: enabled scheduled workflows need a real next trigger.
                            // Expired once is explicitly unscheduled (false), never scheduled=true.
                            triggerStore.clear(workflow.id)
                            clearAlarmInstallFailure(workflow.id)
                            GuardedValue(false)
                        } else {
                            val instance = triggerStore.newInstance(workflow, next)
                            triggerStore.record(instance)
                            GuardedValue(arm(workflow.id, instance))
                        }
                    }
                }?.value ?: false
            }.getOrDefault(false)
        }
        if (!applied || !epochCurrent(epoch)) return false
        runCatching { WorkflowMissedRunWorker.ensureScheduled(appContext) }
        return true
    }

    /**
     * UI 停用/删除/取消流程：清计划、撤销闹钟与旧补跑通知凭据。
     * H10-02 残余：冻结数据代次并在同一屏障内完成全部清理，清除完成后旧代次取消不得删除新代次计划。
     */
    fun cancel(workflowId: String, dataEpoch: Long? = null): Boolean {
        val epoch = acquireStableEpoch(dataEpoch) ?: return false
        beforeCancelWriteHook?.let { runCatching { it() } }
        if (!epochCurrent(epoch)) return false
        return synchronized(this) {
            if (!ensureDataClearCleanupReady()) return@synchronized false
            if (!epochCurrent(epoch)) return@synchronized false
            runCatching {
                guarded(epoch) {
                    clearRetryNotificationLocked(workflowId)
                    triggerStore.clear(workflowId)
                    clearAlarmInstallFailure(workflowId)
                    cancelAlarm(workflowId)
                    GuardedValue(true)
                }?.value ?: false
            }.getOrDefault(false)
        }
    }

    fun scheduledAt(workflowId: String): Long? =
        (triggerStore.read(workflowId) as? ScheduledTriggerReadResult.Found)?.instance?.scheduledAt

    /**
     * 闹钟广播入口：仅当广播携带的 scheduledAt/token 与当前持久化实例完全一致且流程未变化才消费；
     * 旧代次/已消费/取消/重排后的迟到广播直接忽略，绝不触发执行。
     */
    @Synchronized
    fun onScheduledFire(
        workflowId: String,
        firedScheduledAt: Long,
        firedToken: String?,
        now: Long = System.currentTimeMillis(),
    ): ScheduledFireResult {
        val epoch = acquireStableEpoch() ?: return ScheduledFireResult.Ignored
        // M19-05: read outcome distinguishes missing/corrupt/unavailable from a real definition.
        val workflow = when (val read = guarded(epoch) { GuardedValue(db.readWorkflow(workflowId)) }?.value) {
            is WorkflowReadResult.Found -> read.workflow
            else -> return ScheduledFireResult.Ignored
        }
        if (!workflow.enabled || workflow.trigger.type != "schedule") return ScheduledFireResult.Ignored
        val consumption = guarded(epoch) {
            GuardedValue(coordinator.consumeFire(workflow, firedScheduledAt, firedToken, now))
        }?.value ?: return ScheduledFireResult.Ignored
        if (consumption.decision.missed) {
            handleMissedConsumption(workflow, consumption, now, epoch)
            return ScheduledFireResult.MissedHandled
        }
        var onceAutoDisabled = false
        if (workflow.trigger.kind == "once") {
            val disabled = guarded(epoch) {
                val disabled = runCatching {
                    db.disableWorkflowIfUnchanged(workflow.id, workflow.version, workflow.updatedAt)
                }.getOrDefault(false)
                if (disabled) cancelAlarm(workflow.id)
                GuardedValue(disabled)
            }?.value ?: return ScheduledFireResult.Ignored
            // 用户在该瞬间修改了流程配置：不执行旧流程定义，也不覆盖新配置。
            if (!disabled) return ScheduledFireResult.Ignored
            onceAutoDisabled = true
        } else {
            val armed = guarded(epoch) {
                if (consumption.next != null) arm(workflow.id, consumption.next) else {
                    clearAlarmInstallFailure(workflow.id)
                    cancelAlarm(workflow.id)
                    true
                }
            } ?: return ScheduledFireResult.Ignored
            if (!armed) {
                // M17-07: failure is recorded in pendingAlarmInstalls for 巡检/retry; the due fire
                // itself is still consumed/returned normally.
            }
        }
        return ScheduledFireResult.Due(workflow, consumption.instance, onceAutoDisabled, dataEpoch = epoch)
    }

    /** 周期漏跑处理或迟到广播判漏跑后的统一收尾：once 条件停用、推进闹钟、审计并登记一次性补跑凭据+通知。 */
    private fun handleMissedConsumption(
        workflow: WorkflowDefinition,
        consumption: TriggerConsumption,
        now: Long,
        epoch: Long? = null,
    ) {
        if (!consumption.decision.missed) return
        val frozenEpoch = epoch ?: currentEpoch()
        // M6: never apply a stale workflow snapshot over newer user edits/disable; the UI save
        // path schedules the new definition itself.
        val latest = when (val read = guarded(frozenEpoch) { GuardedValue(db.readWorkflow(workflow.id)) }?.value) {
            is WorkflowReadResult.Found -> read.workflow
            else -> return
        }
        if (latest.version != workflow.version || latest.updatedAt != workflow.updatedAt) {
            return
        }
        val isOnce = consumption.decision.action == WorkflowMissedRunPolicy.Action.EXPIRE_ONCE ||
            workflow.trigger.kind == "once"
        val gateOk = guarded(frozenEpoch) {
            if (isOnce) {
                val disabled = runCatching {
                    db.disableWorkflowIfUnchanged(workflow.id, workflow.version, workflow.updatedAt)
                }.getOrDefault(false)
                cancelAlarm(workflow.id)
                disabled
            } else {
                val armed = if (consumption.next != null) {
                    arm(workflow.id, consumption.next)
                } else {
                    clearAlarmInstallFailure(workflow.id)
                    cancelAlarm(workflow.id)
                    true
                }
                // M17-07: record/report install failure; missed-run notification still proceeds
                // while the next alarm is retried by 巡检/retryPendingAlarmInstalls.
                if (!armed) return@guarded true
                true
            }
        } ?: return
        if (!gateOk) return
        val originalAt = consumption.decision.scheduledAt ?: consumption.instance.scheduledAt
        val timeText = WorkflowMissedRunPolicy.formatScheduledAt(originalAt)
        val summary = "定时流程「${workflow.name}」原定 $timeText 触发，本次漏跑未自动执行，已提示用户手动补跑"
        // H10-02 test hook: exact window after missed claim/version check, before any audit,
        // retry credential registration or notification publish.
        beforeMissedAuditWriteHook?.let { runCatching { it() } }
        if (!epochCurrent(frozenEpoch)) return
        // H10-02: audit write + retry credential + notification publish share ONE epoch-guarded
        // critical section; after a clear the old inspection writes/announces nothing.
        val committed = guarded(frozenEpoch) {
            runCatching {
                db.addAudit(
                    AuditEntry(
                        source = "workflow:${workflow.id}",
                        actionType = "schedule",
                        riskLevel = "none",
                        decision = "missed_notified",
                        targetApp = "systemui",
                        summary = summary,
                    )
                )
            }
            postNotExecutedLocked(
                workflow = workflow,
                scheduledAt = originalAt,
                triggerToken = consumption.instance.token,
                reason = WorkflowMissedRunPolicy.REASON_MISSED,
                kind = ScheduledRetryPolicy.KIND_MISSED,
                autoDisabledOnce = isOnce,
            )
            true
        } ?: return
        if (!committed) return
    }

    /**
     * 登记一次性补跑凭据并按 workflowId tag 发布统一「定时流程未执行」通知。
     * 新通知会替换同流程旧凭据，旧通知 action 随之失效。
     * H10-02: credential + notification are published atomically under the frozen epoch barrier.
     */
    @Synchronized
    fun postNotExecuted(
        workflow: WorkflowDefinition,
        scheduledAt: Long,
        triggerToken: String,
        reason: String,
        kind: String,
        autoDisabledOnce: Boolean,
        epoch: Long? = null,
    ) {
        val frozen = acquireStableEpoch(epoch) ?: return
        if (guarded(frozen) {
                postNotExecutedLocked(workflow, scheduledAt, triggerToken, reason, kind, autoDisabledOnce)
                true
            } != true
        ) {
            return
        }
    }

    private fun postNotExecutedLocked(
        workflow: WorkflowDefinition,
        scheduledAt: Long,
        triggerToken: String,
        reason: String,
        kind: String,
        autoDisabledOnce: Boolean,
    ) {
        val credential = ScheduledRetryCredential(
            workflowId = workflow.id,
            workflowName = workflow.name,
            scheduledAt = scheduledAt,
            triggerToken = triggerToken,
            workflowVersion = workflow.version,
            workflowUpdatedAt = workflow.updatedAt,
            kind = kind,
            autoDisabledOnce = autoDisabledOnce,
        )
        retryStore.record(credential)
        NotificationHelper.postScheduledRunNotExecuted(appContext, credential, reason)
    }

    /** M19-06: only confirmed invalid/missing/changed credentials return Invalid. */
    private fun validateRetryCheckedLocked(
        workflowId: String,
        scheduledAt: Long,
        triggerToken: String?,
        workflowVersion: Int,
        kind: String,
    ): RetryValidationResult {
        val credential = retryStore.get(workflowId)
            ?: return RetryValidationResult.Invalid("补跑凭据不存在或已消费")
        if (!ScheduledRetryPolicy.matchesIntent(credential, scheduledAt, triggerToken, workflowVersion, kind)) {
            return RetryValidationResult.Invalid("补跑凭据与通知不匹配")
        }
        return when (val read = db.readWorkflow(workflowId)) {
            is WorkflowReadResult.Found -> {
                val workflow = read.workflow
                if (!ScheduledRetryPolicy.matchesWorkflow(credential, workflow)) {
                    RetryValidationResult.Invalid("流程已修改或停用，补跑凭据已失效")
                } else {
                    RetryValidationResult.Valid(RetryClaim(credential, workflow))
                }
            }
            WorkflowReadResult.Missing -> RetryValidationResult.Invalid("流程已删除")
            WorkflowReadResult.Corrupt, is WorkflowReadResult.Unavailable ->
                RetryValidationResult.Unavailable("读取流程暂时不可用，请稍后重试")
        }
    }

    private fun validateRetryLocked(
        workflowId: String,
        scheduledAt: Long,
        triggerToken: String?,
        workflowVersion: Int,
        kind: String,
    ): RetryClaim? = (validateRetryCheckedLocked(
        workflowId, scheduledAt, triggerToken, workflowVersion, kind,
    ) as? RetryValidationResult.Valid)?.claim

    /** 校验补跑通知 action 仍有效（不消费）：原定时间/令牌/版本/类型匹配且流程未被修改/手动停用。 */
    @Synchronized
    fun validateRetry(
        workflowId: String,
        scheduledAt: Long,
        triggerToken: String?,
        workflowVersion: Int,
        kind: String,
        epoch: Long? = null,
    ): RetryClaim? = (validateRetryResult(
        workflowId, scheduledAt, triggerToken, workflowVersion, kind, epoch,
    ) as? RetryValidationResult.Valid)?.claim

    /** M19-06: structured validation so callers only delete credentials on confirmed invalid. */
    @Synchronized
    fun validateRetryResult(
        workflowId: String,
        scheduledAt: Long,
        triggerToken: String?,
        workflowVersion: Int,
        kind: String,
        epoch: Long? = null,
    ): RetryValidationResult {
        val frozen = acquireStableEpoch(epoch)
            ?: return RetryValidationResult.Unavailable("数据清除或本地存储暂时不可用，请稍后重试")
        return guarded(frozen) {
            GuardedValue(validateRetryCheckedLocked(workflowId, scheduledAt, triggerToken, workflowVersion, kind))
        }?.value ?: RetryValidationResult.Unavailable("数据代次不可用，请稍后重试")
    }

    /** 原子消费一次性补跑凭据；同一通知重复点击只有一次能成功。 */
    @Synchronized
    fun claimRetry(
        workflowId: String,
        scheduledAt: Long,
        triggerToken: String?,
        workflowVersion: Int,
        kind: String,
        epoch: Long? = null,
    ): RetryClaim? = (claimRetryResult(
        workflowId, scheduledAt, triggerToken, workflowVersion, kind, epoch,
    ) as? RetryValidationResult.Valid)?.claim

    /** M19-06: claim only after Valid; Unavailable preserves the credential for a later retry. */
    @Synchronized
    fun claimRetryResult(
        workflowId: String,
        scheduledAt: Long,
        triggerToken: String?,
        workflowVersion: Int,
        kind: String,
        epoch: Long? = null,
    ): RetryValidationResult {
        val frozen = acquireStableEpoch(epoch)
            ?: return RetryValidationResult.Unavailable("数据清除或本地存储暂时不可用，请稍后重试")
        return guarded(frozen) {
            when (val valid = validateRetryCheckedLocked(
                workflowId, scheduledAt, triggerToken, workflowVersion, kind,
            )) {
                is RetryValidationResult.Unavailable -> GuardedValue(valid)
                is RetryValidationResult.Invalid -> GuardedValue(valid)
                is RetryValidationResult.Valid -> {
                    val consumed = retryStore.consume(workflowId, valid.claim.credential.triggerToken)
                    if (consumed == null) {
                        GuardedValue(RetryValidationResult.Invalid("补跑凭据已消费或已变化"))
                    } else {
                        GuardedValue(RetryValidationResult.Valid(RetryClaim(consumed, valid.claim.workflow)))
                    }
                }
            }
        }?.value ?: RetryValidationResult.Unavailable("数据代次不可用，请稍后重试")
    }

    /** Busy 时可保留合法重试能力：仅在无更新凭据时恢复。 */
    @Synchronized
    fun restoreRetryCredential(credential: ScheduledRetryCredential, epoch: Long? = null): Boolean {
        val frozen = acquireStableEpoch(epoch) ?: return false
        return guarded(frozen) { GuardedValue(retryStore.restore(credential)) }?.value ?: false
    }

    /** H10-02: Busy 补跑在共享代次屏障内原子恢复凭据并发布未执行通知。 */
    @Synchronized
    fun restoreRetryAndNotify(
        credential: ScheduledRetryCredential,
        reason: String,
        epoch: Long? = null,
    ): Boolean {
        val frozen = acquireStableEpoch(epoch) ?: return false
        return guarded(frozen) {
            if (!retryStore.restore(credential)) {
                GuardedValue(false)
            } else {
                NotificationHelper.postScheduledRunNotExecuted(appContext, credential, reason)
                GuardedValue(true)
            }
        }?.value ?: false
    }

    /** 补跑失败/过期时仅清理与本次点击匹配的旧凭据与通知，不误删新通知。 */
    @Synchronized
    fun rejectAndClearRetry(
        workflowId: String,
        scheduledAt: Long,
        triggerToken: String?,
        workflowVersion: Int,
        kind: String,
        epoch: Long? = null,
    ) {
        val frozen = acquireStableEpoch(epoch) ?: return
        guarded(frozen) {
            val credential = retryStore.get(workflowId) ?: return@guarded
            if (credential.scheduledAt != scheduledAt ||
                credential.triggerToken != triggerToken ||
                credential.workflowVersion != workflowVersion ||
                credential.kind != kind
            ) {
                return@guarded
            }
            clearRetryNotificationLocked(workflowId)
        }
    }

    @Synchronized
    fun clearRetryNotification(workflowId: String, epoch: Long? = null) {
        val frozen = acquireStableEpoch(epoch) ?: return
        guarded(frozen) { clearRetryNotificationLocked(workflowId) }
    }

    private fun clearRetryNotificationLocked(workflowId: String) {
        retryStore.remove(workflowId)
        NotificationHelper.cancelScheduledRunNotExecuted(appContext, workflowId)
    }

    /**
     * H10-02: clear local scheduler persistence/notifications after the shared data-clear barrier
     * has released. Intentionally NOT @Synchronized: a paused missed-run inspection may still hold
     * the scheduler monitor, and clearing must never deadlock against it (the stale inspection is
     * rejected by the advanced epoch when it resumes).
     */
    fun resetAfterDataCleared(): Boolean {
        // M12-01/M14-05 residual: taskEngine keeps new-generation scheduler operations blocked
        // until this listener completes, so this snapshot contains every old trigger/retry id.
        // A previously persisted work order is merged and re-persisted BEFORE any deletion so a
        // failure or process restart can retry until all old resources are revoked.
        return synchronized(clearCleanupLock) {
            loadPersistedCleanupLocked()
            val plan = pendingClearCleanup ?: PendingClearCleanup().also {
                pendingClearCleanup = it
                cleanupLoadError = null
            }
            plan.needTriggerSnapshot = true
            plan.needRetrySnapshot = true
            // M18-05: revoke old-generation alarm install failure state together with the clear.
            synchronized(alarmInstallLock) {
                pendingAlarmInstalls.clear()
                lastAlarmInstallError = null
            }
            attemptClearCleanupLocked(plan)
        }
    }

    fun nextRunText(workflow: WorkflowDefinition): String? {
        if (!workflow.enabled || workflow.trigger.type != "schedule") return null
        val next = nextTriggerMillis(workflow.trigger, System.currentTimeMillis()) ?: return null
        return SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(next))
    }

    /**
     * M16-07/M17-07: returns the REAL AlarmManager installation result. Failure (including an
     * exception AFTER the PendingIntent existed) is recorded in a queryable pending-install path;
     * the persisted trigger plan stays for a later 巡检/reschedule retry.
     */
    private fun arm(workflowId: String, instance: ScheduledTriggerInstance): Boolean = try {
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(workflowId, instance.scheduledAt, instance.token)
        am.cancel(pi)
        val exact = exactAlarmCapabilityOverride
            ?: (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms())
        // M17-07 test seam now runs after real PendingIntent creation/cancel, immediately before
        // the system install call, so a throw leaves the same PI-existing state as production.
        armHook?.invoke(workflowId)
        if (exact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, instance.scheduledAt, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, instance.scheduledAt, pi)
        }
        clearAlarmInstallFailure(workflowId)
        true
    } catch (t: Throwable) {
        recordAlarmInstallFailure(workflowId, t)
        false
    }

    private fun recordAlarmInstallFailure(workflowId: String, error: Throwable) {
        synchronized(alarmInstallLock) {
            pendingAlarmInstalls += workflowId
            lastAlarmInstallError =
                "定时闹钟安装失败：${error.message ?: error.javaClass.simpleName}"
        }
    }

    private fun clearAlarmInstallFailure(workflowId: String) {
        synchronized(alarmInstallLock) {
            pendingAlarmInstalls.remove(workflowId)
            if (pendingAlarmInstalls.isEmpty()) lastAlarmInstallError = null
        }
    }

    /** M17-07: explicit queryable install-pending retry state. */
    fun alarmInstallPending(workflowId: String? = null): Boolean =
        synchronized(alarmInstallLock) {
            if (workflowId == null) pendingAlarmInstalls.isNotEmpty()
            else workflowId in pendingAlarmInstalls
        }

    fun alarmInstallError(): String? = synchronized(alarmInstallLock) { lastAlarmInstallError }

    /**
     * M17-07: explicit retry path (巡检 also re-arms valid instances). Uses the persisted original
     * scheduledAt/token instance; never creates a new time moving schedule.
     */
    @Synchronized
    fun retryPendingAlarmInstalls(now: Long = System.currentTimeMillis()): Boolean {
        val ids = synchronized(alarmInstallLock) { pendingAlarmInstalls.toList() }
        if (ids.isEmpty()) return true
        var allResolved = true
        ids.forEach { id ->
            val epoch = acquireStableEpoch()
            if (epoch == null) {
                allResolved = false
                return@forEach
            }
            // M19-05: read + version/instance validation + arm happen in the SAME guarded epoch
            // write barrier; Corrupt/Unavailable keep the failure registration (never treated as
            // a confirmed deletion), while a concurrent v2 definition is never rearmed with v1.
            val resolved = guarded(epoch) {
                GuardedValue(
                    when (val read = db.readWorkflow(id)) {
                        is WorkflowReadResult.Found -> {
                            val wf = read.workflow
                            if (!wf.enabled || wf.trigger.type != "schedule") {
                                triggerStore.clear(id)
                                clearAlarmInstallFailure(id)
                                cancelAlarm(id)
                                true
                            } else {
                                when (val triggerRead = triggerStore.read(id)) {
                                    is ScheduledTriggerReadResult.Found -> {
                                        val instance = triggerRead.instance
                                        if (!instance.matchesWorkflow(wf)) {
                                            triggerStore.clear(id)
                                            clearAlarmInstallFailure(id)
                                            cancelAlarm(id)
                                            true
                                        } else {
                                            arm(id, instance)
                                        }
                                    }
                                    ScheduledTriggerReadResult.Missing -> {
                                        // Confirmed deletion/missing instance: remove the obsolete plan/failure/alarm.
                                        triggerStore.clear(id)
                                        clearAlarmInstallFailure(id)
                                        cancelAlarm(id)
                                        true
                                    }
                                    ScheduledTriggerReadResult.Corrupt -> {
                                        // N-04: corrupt payload is NOT a confirmed deletion. Keep the
                                        // pending-install registration and expose a retryable error.
                                        recordAlarmInstallFailure(
                                            id,
                                            IllegalStateException("定时触发计划损坏，等待重新排程修复"),
                                        )
                                        false
                                    }
                                    is ScheduledTriggerReadResult.Unavailable -> {
                                        recordAlarmInstallFailure(id, triggerRead.error)
                                        false
                                    }
                                }
                            }
                        }
                        WorkflowReadResult.Missing -> {
                            // Confirmed deletion: remove the obsolete plan/failure/alarm.
                            triggerStore.clear(id)
                            clearAlarmInstallFailure(id)
                            cancelAlarm(id)
                            true
                        }
                        WorkflowReadResult.Corrupt -> false
                        is WorkflowReadResult.Unavailable -> {
                            recordAlarmInstallFailure(id, read.error)
                            false
                        }
                    },
                )
            }?.value
            if (resolved != true) allResolved = false
        }
        return allResolved && !alarmInstallPending()
    }

    private enum class RevalidateArmResult { ARMED, ARM_FAILED, STALE_CLEARED, DEFERRED_NO_CHANGE }

    /**
     * M19-05: re-read the current workflow definition inside the same epoch write barrier and
     * install only when version/updatedAt/instance still match. Stale plans are removed only when
     * the stored token is still the stale instance (never a newer UI-installed plan).
     */
    private fun revalidateAndArm(
        epoch: Long,
        expected: WorkflowDefinition,
        instance: ScheduledTriggerInstance,
    ): RevalidateArmResult = guarded(epoch) {
        GuardedValue(
            when (val read = db.readWorkflow(expected.id)) {
                is WorkflowReadResult.Found -> {
                    val cur = read.workflow
                    if (!cur.enabled || cur.trigger.type != "schedule" ||
                        cur.version != expected.version || cur.updatedAt != expected.updatedAt ||
                        !instance.matchesWorkflow(cur)
                    ) {
                        if (clearStaleStoredInstance(expected.id, instance.token)) {
                            RevalidateArmResult.STALE_CLEARED
                        } else {
                            RevalidateArmResult.DEFERRED_NO_CHANGE
                        }
                    } else if (arm(expected.id, instance)) {
                        RevalidateArmResult.ARMED
                    } else {
                        RevalidateArmResult.ARM_FAILED
                    }
                }
                WorkflowReadResult.Missing -> {
                    if (clearStaleStoredInstance(expected.id, instance.token)) {
                        RevalidateArmResult.STALE_CLEARED
                    } else {
                        RevalidateArmResult.DEFERRED_NO_CHANGE
                    }
                }
                WorkflowReadResult.Corrupt, is WorkflowReadResult.Unavailable ->
                    RevalidateArmResult.DEFERRED_NO_CHANGE
            },
        )
    }?.value ?: RevalidateArmResult.DEFERRED_NO_CHANGE

    /**
     * M19-07/L-2: remove a stale stored instance without folding Corrupt/Unavailable into
     * Missing. A corrupt payload cannot be matched by token, so it is isolated and its stale
     * alarm revoked; Unavailable keeps the plan/alarm untouched for a later retry.
     */
    private fun clearStaleStoredInstance(workflowId: String, expectedToken: String): Boolean =
        when (val read = triggerStore.read(workflowId)) {
            is ScheduledTriggerReadResult.Found -> {
                if (read.instance.token == expectedToken) {
                    triggerStore.clear(workflowId)
                    clearAlarmInstallFailure(workflowId)
                    cancelAlarm(workflowId)
                }
                true
            }
            ScheduledTriggerReadResult.Missing -> {
                // L-2 residual: a residual PendingIntent can survive a crash after clear/cancel;
                // cancelAlarm only needs the workflowId and is safe even when no plan exists.
                clearAlarmInstallFailure(workflowId)
                cancelAlarm(workflowId)
                true
            }
            ScheduledTriggerReadResult.Corrupt -> {
                triggerStore.clear(workflowId)
                clearAlarmInstallFailure(workflowId)
                cancelAlarm(workflowId)
                true
            }
            is ScheduledTriggerReadResult.Unavailable -> false
        }

    /** M19-07/L-2: explicit trigger plan snapshot before deleting the workflow row. */
    fun scheduledPlanSnapshot(workflowId: String): ScheduledPlanSnapshot =
        when (val read = triggerStore.read(workflowId)) {
            is ScheduledTriggerReadResult.Found -> ScheduledPlanSnapshot.Present(read.instance)
            ScheduledTriggerReadResult.Missing -> ScheduledPlanSnapshot.Missing(workflowId)
            ScheduledTriggerReadResult.Corrupt -> ScheduledPlanSnapshot.Corrupt(workflowId)
            is ScheduledTriggerReadResult.Unavailable -> ScheduledPlanSnapshot.Unavailable(workflowId, read.error)
        }

    /**
     * M19-07/L-2: rollback a failed DB delete using the explicit snapshot. Present restores the
     * exact original instance/token/scheduledAt + alarm; Corrupt carries the workflow id and is
     * left isolated for patrol planReschedule repair (never fabricates/restores a wrong instance).
     */
    fun rollbackScheduleAfterFailedDelete(
        workflow: WorkflowDefinition?,
        snapshot: ScheduledPlanSnapshot,
        dataEpoch: Long? = null,
    ): Boolean = when (snapshot) {
        is ScheduledPlanSnapshot.Present ->
            if (workflow == null) true
            else restoreScheduleAfterFailedDelete(workflow, snapshot.instance, dataEpoch)
        is ScheduledPlanSnapshot.Corrupt -> {
            // L-2 residual: a corrupt payload cannot restore a valid plan, but any residual
            // alarm/PendingIntent for this workflow must still be revoked before patrol repair.
            clearAlarmInstallFailure(snapshot.workflowId)
            synchronized(this) { cancelAlarm(snapshot.workflowId) }
            true
        }
        is ScheduledPlanSnapshot.Missing -> {
            // Low #3 residual (v0.15.25): Missing carries the workflow id, so a residual
            // PendingIntent/alarm is revoked even when the workflow row could not be read back.
            clearAlarmInstallFailure(snapshot.workflowId)
            synchronized(this) { cancelAlarm(snapshot.workflowId) }
            true
        }
        is ScheduledPlanSnapshot.Unavailable -> true
    }

    /**
     * M19-07: DB delete failed after the workflow row remained intact; restore the original
     * persisted instance/token/scheduledAt and reinstall the alarm to its exact state.
     */
    fun restoreScheduleAfterFailedDelete(
        workflow: WorkflowDefinition,
        instance: ScheduledTriggerInstance,
        dataEpoch: Long? = null,
    ): Boolean {
        val epoch = acquireStableEpoch(dataEpoch) ?: return false
        return synchronized(this) {
            if (!ensureDataClearCleanupReady()) return@synchronized false
            if (!epochCurrent(epoch)) return@synchronized false
            runCatching {
                guarded(epoch) {
                    triggerStore.record(instance)
                    val armed = if (workflow.enabled && workflow.trigger.type == "schedule") {
                        arm(workflow.id, instance)
                    } else {
                        true
                    }
                    GuardedValue(armed)
                }?.value ?: false
            }.getOrDefault(false)
        }
    }

    /**
     * M19-07: post-DB-delete scheduler cleanup. On failure a durable cleanup work order is
     * persisted so patrol/retry revokes any leftover trigger plan, notification and alarm.
     */
    @Synchronized
    fun cancelForDelete(workflowId: String, dataEpoch: Long? = null): Boolean {
        val epoch = acquireStableEpoch(dataEpoch) ?: return false
        beforeCancelWriteHook?.let { runCatching { it() } }
        if (!epochCurrent(epoch)) return false
        val ok = synchronized(this) {
            if (!ensureDataClearCleanupReady()) return@synchronized false
            if (!epochCurrent(epoch)) return@synchronized false
            runCatching {
                guarded(epoch) {
                    clearRetryNotificationLocked(workflowId)
                    triggerStore.clear(workflowId)
                    clearAlarmInstallFailure(workflowId)
                    cancelAlarm(workflowId)
                    GuardedValue(true)
                }?.value ?: false
            }.getOrDefault(false)
        }
        if (!ok) {
            synchronized(clearCleanupLock) {
                val plan = pendingClearCleanup ?: PendingClearCleanup().also {
                    pendingClearCleanup = it
                    cleanupLoadError = null
                }
                plan.triggerIds += workflowId
                plan.retryIds += workflowId
                plan.notificationIds += workflowId
                plan.alarmIds += workflowId
                runCatching { cleanupPersistence.save(plan.toPersisted()) }
                attemptClearCleanupLocked(plan)
            }
        }
        return ok
    }

    private fun cancelAlarm(workflowId: String) {
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(workflowId, 0L, null))
    }

    private fun cancelAlarmChecked(workflowId: String) {
        cancelAlarmHook?.invoke(workflowId)
        cancelAlarm(workflowId)
    }

    private fun cancelNotificationChecked(workflowId: String) {
        cancelNotificationHook?.invoke(workflowId)
        NotificationHelper.cancelScheduledRunNotExecutedOrThrow(appContext, workflowId)
    }

    private fun pendingIntent(workflowId: String, scheduledAt: Long, token: String?): PendingIntent =
        PendingIntent.getBroadcast(
            appContext,
            workflowId.hashCode(),
            scheduleIntent(workflowId, scheduledAt, token),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun scheduleIntent(workflowId: String, scheduledAt: Long, token: String?): Intent =
        Intent(appContext, ScheduleReceiver::class.java)
            .setAction(ScheduleReceiver.ACTION_RUN_WORKFLOW)
            .putExtra(ScheduleReceiver.EXTRA_WORKFLOW_ID, workflowId)
            .putExtra(ScheduleReceiver.EXTRA_SCHEDULED_AT, scheduledAt)
            .putExtra(ScheduleReceiver.EXTRA_TRIGGER_TOKEN, token)

    companion object {
        fun nextTriggerMillis(trigger: Trigger, now: Long): Long? {
            if (trigger.type != "schedule") return null
            return when (trigger.kind) {
                "once" -> trigger.atMillis?.takeIf { it > now }
                "interval" -> now + (trigger.intervalMinutes ?: 60).coerceIn(1, 10_080) * 60_000L
                "daily" -> nextDaily(trigger.time, now, workdaysOnly = false)
                "workdays" -> nextDaily(trigger.time, now, workdaysOnly = true)
                else -> null
            }
        }

        private fun nextDaily(time: String?, now: Long, workdaysOnly: Boolean): Long? {
            val parts = time?.split(":") ?: return null
            if (parts.size != 2) return null
            val hour = parts[0].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            val minute = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            val cal = Calendar.getInstance().apply {
                timeInMillis = now
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= now) add(Calendar.DAY_OF_YEAR, 1)
            }
            if (workdaysOnly) {
                while (cal.get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY || cal.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                }
            }
            return cal.timeInMillis
        }
    }
}
