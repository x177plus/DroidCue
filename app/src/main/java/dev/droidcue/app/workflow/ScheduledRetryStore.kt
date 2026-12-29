package dev.droidcue.app.workflow

import android.content.Context
import android.content.SharedPreferences
import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.WorkflowDefinition
import kotlinx.serialization.Serializable

/**
 * 一次性补跑凭据：绑定流程版本/更新时间与原触发实例（原定时间 + 触发令牌）。
 * 同一流程仅保留最新一条；通知 action 携带原定时间/令牌/版本，必须与凭据完全一致才可补跑。
 */
@Serializable
data class ScheduledRetryCredential(
    val workflowId: String,
    val workflowName: String,
    val scheduledAt: Long,
    val triggerToken: String,
    val workflowVersion: Int,
    val workflowUpdatedAt: Long,
    val kind: String,
    val autoDisabledOnce: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

interface ScheduledRetryPersistence {
    fun read(workflowId: String): ScheduledRetryCredential?
    fun write(credential: ScheduledRetryCredential)
    fun remove(workflowId: String)
    fun snapshot(): Map<String, ScheduledRetryCredential>

    /** M14-03: raw persisted workflow ids including corrupt/non-decodable entries. */
    fun snapshotIds(): Set<String> = snapshot().keys
}

class SharedPrefsScheduledRetryPersistence(
    context: Context,
    prefsOverride: SharedPreferences? = null,
) : ScheduledRetryPersistence {
    private val prefs: SharedPreferences = prefsOverride
        ?: context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(workflowId: String): ScheduledRetryCredential? {
        val raw = prefs.getString(key(workflowId), null) ?: return null
        return runCatching { AppJson.decodeFromString(ScheduledRetryCredential.serializer(), raw) }.getOrNull()
    }

    override fun write(credential: ScheduledRetryCredential) {
        val encoded = AppJson.encodeToString(ScheduledRetryCredential.serializer(), credential)
        val written = prefs.edit().putString(key(credential.workflowId), encoded).commit()
        if (!written) throw IllegalStateException("补跑凭据写入失败")
    }

    override fun remove(workflowId: String) {
        val removed = prefs.edit().remove(key(workflowId)).commit()
        if (!removed) throw IllegalStateException("补跑凭据删除失败：$workflowId")
    }

    override fun snapshotIds(): Set<String> {
        val out = LinkedHashSet<String>()
        prefs.all.keys.forEach { k ->
            if (k.startsWith(KEY_PREFIX)) {
                // M14-03 residual: include empty/blank workflow ids too so illegal keys like
                // "retry_credential:" are revoked and removed instead of left behind.
                out += k.removePrefix(KEY_PREFIX)
            }
        }
        return out
    }

    override fun snapshot(): Map<String, ScheduledRetryCredential> {
        val out = LinkedHashMap<String, ScheduledRetryCredential>()
        prefs.all.forEach { (k, v) ->
            if (k.startsWith(KEY_PREFIX) && v is String) {
                val workflowId = k.removePrefix(KEY_PREFIX)
                runCatching { AppJson.decodeFromString(ScheduledRetryCredential.serializer(), v) }
                    .getOrNull()
                    ?.let { out[workflowId] = it }
            }
        }
        return out
    }

    companion object {
        const val PREFS_NAME = "droidcue_scheduled_retry"
        private const val KEY_PREFIX = "retry_credential:"
        private fun key(workflowId: String) = "$KEY_PREFIX$workflowId"
    }
}

/** 一次性补跑凭据的同步存取；消费是移除，Busy 时仅在无更新凭据时恢复。 */
class ScheduledRetryStore(
    private val persistence: ScheduledRetryPersistence,
) {
    @Synchronized
    fun record(credential: ScheduledRetryCredential) {
        persistence.write(credential)
    }

    @Synchronized
    fun get(workflowId: String): ScheduledRetryCredential? = persistence.read(workflowId)

    @Synchronized
    fun snapshot(): Map<String, ScheduledRetryCredential> = persistence.snapshot()

    /** M14-03: raw stored ids including corrupt entries. */
    @Synchronized
    fun allIds(): Set<String> = persistence.snapshotIds()

    @Synchronized
    fun remove(workflowId: String) {
        persistence.remove(workflowId)
    }

    /** 移除并返回匹配 [token] 的凭据；令牌已变化（已被新通知替换）时不误删。 */
    @Synchronized
    fun consume(workflowId: String, token: String): ScheduledRetryCredential? {
        val current = persistence.read(workflowId) ?: return null
        if (current.triggerToken != token) return null
        persistence.remove(workflowId)
        return current
    }

    /** Busy 重试：仅当该流程没有更新的凭据时恢复原凭据。 */
    @Synchronized
    fun restore(credential: ScheduledRetryCredential): Boolean {
        val current = persistence.read(credential.workflowId)
        if (current != null && current.triggerToken != credential.triggerToken) return false
        persistence.write(credential)
        return true
    }

    @Synchronized
    fun clearAll() {
        persistence.snapshotIds().forEach { persistence.remove(it) }
    }
}

object ScheduledRetryPolicy {
    const val KIND_MISSED = "missed"
    const val KIND_CONSTRAINT = "constraint"

    /** 广播 action 携带的字段必须与原触发实例/流程版本完全一致。 */
    fun matchesIntent(
        credential: ScheduledRetryCredential,
        scheduledAt: Long,
        triggerToken: String?,
        workflowVersion: Int,
        kind: String,
    ): Boolean = credential.scheduledAt == scheduledAt &&
        triggerToken != null && credential.triggerToken == triggerToken &&
        credential.workflowVersion == workflowVersion &&
        credential.kind == kind

    /**
     * 当前流程定义仍对应原通知：
     * - 版本或更新时间变化（编辑/手动启停/策略修改）一律失效；
     * - 仅 once 自动停用（保留原 updatedAt/version）允许补跑；用户主动停用因更新时间变化而失效。
     */
    fun matchesWorkflow(credential: ScheduledRetryCredential, workflow: WorkflowDefinition?): Boolean {
        if (workflow == null) return false
        if (workflow.id != credential.workflowId) return false
        if (workflow.trigger.type != "schedule") return false
        if (workflow.version != credential.workflowVersion ||
            workflow.updatedAt != credential.workflowUpdatedAt
        ) {
            return false
        }
        if (workflow.enabled) return true
        if (!credential.autoDisabledOnce) return false
        if (workflow.trigger.kind != "once") return false
        return workflow.trigger.atMillis == credential.scheduledAt
    }
}
