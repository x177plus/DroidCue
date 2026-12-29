package dev.droidcue.app.task

import android.content.Context
import android.content.SharedPreferences
import dev.droidcue.app.data.AppJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * H12-03/H14-04: durable cancellation request marker outside the main SQLite tables. Used as the
 * last-resort atomic persistence location when both the compensation-intent INSERT and the
 * task-row cancel_reason UPDATE fail, so a process crash cannot make a new process rewrite the
 * accepted-cancel RUNNING/QUEUED/NEEDS_USER row as FAILED(interrupted).
 *
 * The journal never stores the raw instruction text (only the task identity and cancel source).
 * Damaged entries keep the primary-key protection and are explicitly marked so recovery can
 * attempt to restore the real source from the task row / alias / idempotency tables.
 */
@Serializable
data class DurableCancelMarker(
    val taskId: String,
    val source: String,
    val externalId: String? = null,
    /** Legacy field kept for decoding old journals only; new writes always persist it blank. */
    val instruction: String = "",
    /** True when the persisted payload/key-value was damaged and source may be incomplete. */
    val payloadDamaged: Boolean = false,
    /** True when [source] could not be trusted/recovered from the persisted payload. */
    val sourceDamaged: Boolean = false,
    /**
     * H16-03: persisted data generation this marker belongs to. A marker from an older cleared
     * generation must never resurrect a cleared task or touch the current generation.
     */
    val dataEpoch: Long = 0L,
    /**
     * H17-05: true when neither the payload nor the independent epoch key can recover the data
     * generation. Unknown-epoch markers are never deleted as clearly stale; recovery inspects
     * task facts or keeps them as an explicit diagnostic.
     */
    val epochUnknown: Boolean = false,
)

interface CancelMarkerJournal {
    fun snapshot(): List<DurableCancelMarker>
    fun put(marker: DurableCancelMarker)
    fun remove(taskId: String)
    fun clear()

    /**
     * H14-04: checked removal. Production implementations must report a failed synchronous
     * commit as false (or throw); TaskEngine records a retryable cleanup fault instead of
     * reporting success. The default keeps legacy test implementations source-compatible.
     */
    fun removeChecked(taskId: String): Boolean =
        try {
            remove(taskId)
            true
        } catch (_: Throwable) {
            false
        }

    /** H14-04: checked clear-all. Reports commit/exception failures instead of swallowing them. */
    fun clearChecked(): Boolean =
        try {
            clear()
            true
        } catch (_: Throwable) {
            false
        }

    /**
     * H16-03: epoch-aware checked removal. Removes the marker only when the stored marker still
     * belongs to [expectedEpoch]; a marker overwritten by a newer generation is left untouched.
     */
    fun removeChecked(taskId: String, expectedEpoch: Long): Boolean {
        val existing = snapshot().firstOrNull { it.taskId == taskId } ?: return true
        if (existing.epochUnknown) {
            if (expectedEpoch >= 0L) return true
            return removeChecked(taskId)
        }
        if (existing.dataEpoch != expectedEpoch) return true
        return removeChecked(taskId)
    }

    /**
     * H16-03: remove only markers of cleared generations (dataEpoch < [epoch]) in one checked
     * operation. Current/newer generation markers are never deleted by an old clear retry.
     */
    fun clearOlderThan(epoch: Long): Boolean {
        val stale = snapshot().filter { !it.epochUnknown && it.dataEpoch < epoch }
        var ok = true
        stale.forEach { marker ->
            if (!removeChecked(marker.taskId, marker.dataEpoch)) ok = false
        }
        return ok
    }
}

class SharedPrefsCancelMarkerJournal(
    context: Context,
    /** H14-04 test seam: lets tests inject a SharedPreferences whose commit() returns false. */
    private val prefsOverride: SharedPreferences? = null,
) : CancelMarkerJournal {
    private val prefs: SharedPreferences = prefsOverride
        ?: context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * H14-01 residual: never skip a persisted cancellation key. Every `cancel_marker:` key is
     * returned, including damaged values and an empty/blank task-key suffix, so recovery can keep
     * protection or expose a diagnostic instead of silently dropping the cancellation fact.
     */
    @Synchronized
    override fun snapshot(): List<DurableCancelMarker> {
        val out = mutableListOf<DurableCancelMarker>()
        prefs.all.forEach { (key, value) ->
            if (!key.startsWith(KEY_PREFIX)) return@forEach
            val taskId = key.removePrefix(KEY_PREFIX)
            val raw = value as? String
            val decoded = raw?.let {
                runCatching { AppJson.decodeFromString(DurableCancelMarker.serializer(), it) }.getOrNull()
            }
            val outerEpoch = readEpochKey(prefs, taskId)
            val payloadEpoch = raw?.let { inspectPayloadEpoch(it) }
            val payloadKnown = (payloadEpoch as? PayloadEpoch.Present)?.value
            val knownEpoch = outerEpoch ?: payloadKnown
            out += when {
                decoded != null && decoded.taskId == taskId && taskId.isNotBlank() -> {
                    // H17-05/H18-05: the independent epoch key is authoritative when present; a
                    // serialization default (0) can never prove an absent/damaged payload epoch.
                    decoded.copy(
                        instruction = "",
                        dataEpoch = knownEpoch ?: 0L,
                        epochUnknown = knownEpoch == null,
                    )
                }
                else -> {
                    // H14-04/H14-01/H17-05: preserve the primary-key protection, recover what is
                    // available from the raw payload/epoch key, and explicitly flag unknown epochs.
                    val recovered = decoded?.source?.takeIf { it.isNotBlank() && !decoded.sourceDamaged }
                        ?: raw?.let { recoverSourceFromDamagedPayload(it) }.orEmpty()
                    DurableCancelMarker(
                        taskId = taskId,
                        source = recovered,
                        externalId = decoded?.externalId?.takeIf { it.isNotBlank() && it != taskId },
                        instruction = "",
                        payloadDamaged = true,
                        sourceDamaged = decoded?.sourceDamaged == true || recovered.isBlank(),
                        dataEpoch = knownEpoch ?: 0L,
                        epochUnknown = knownEpoch == null,
                    )
                }
            }
        }
        return out
    }

    @Synchronized
    override fun put(marker: DurableCancelMarker) {
        if (marker.taskId.isBlank()) return
        // H14-04: strip raw instruction text before persisting; recovery relies on task row data.
        val safe = marker.copy(instruction = "", epochUnknown = false)
        val encoded = AppJson.encodeToString(DurableCancelMarker.serializer(), safe)
        // H17-05: persist the generation in a separate key in the same atomic commit so a
        // truncated/damaged JSON payload can still be attributed to the exact generation.
        val written = prefs.edit()
            .putString(key(marker.taskId), encoded)
            .putLong(epochKey(marker.taskId), marker.dataEpoch)
            .commit()
        if (!written) throw IllegalStateException("取消保护日志写入失败")
    }

    @Synchronized
    override fun remove(taskId: String) {
        // H14-01: allow removing the empty/blank key suffix so unassociated marker entries can
        // be explicitly cleaned instead of remaining unaddressable forever.
        val removed = prefs.edit()
            .remove(key(taskId))
            .remove(epochKey(taskId))
            .commit()
        if (!removed) throw IllegalStateException("取消保护日志删除失败")
    }

    @Synchronized
    override fun clear() {
        val keys = prefs.all.keys.filter {
            it.startsWith(KEY_PREFIX) || it.startsWith(EPOCH_KEY_PREFIX)
        }
        if (keys.isEmpty()) return
        val edit = prefs.edit()
        keys.forEach { edit.remove(it) }
        if (!edit.commit()) throw IllegalStateException("取消保护日志清除失败")
    }

    @Synchronized
    override fun removeChecked(taskId: String, expectedEpoch: Long): Boolean {
        val storedKey = key(taskId)
        val stored = prefs.all[storedKey] ?: return true
        val knownEpoch = markerEpochFromStore(taskId, stored)
        if (knownEpoch == null) {
            if (expectedEpoch >= 0L) return true
        } else if (knownEpoch != expectedEpoch) {
            return true
        }
        return try {
            val removed = prefs.edit()
                .remove(storedKey)
                .remove(epochKey(taskId))
                .commit()
            if (!removed) throw IllegalStateException("取消保护日志删除失败")
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    override fun clearOlderThan(epoch: Long): Boolean {
        val staleKeys = prefs.all.entries.mapNotNull { (key, value) ->
            if (!key.startsWith(KEY_PREFIX)) return@mapNotNull null
            val taskId = key.removePrefix(KEY_PREFIX)
            val knownEpoch = markerEpochFromStore(taskId, value)
            if (knownEpoch != null && knownEpoch < epoch) key else null
        }
        if (staleKeys.isEmpty()) return true
        return try {
            val edit = prefs.edit()
            staleKeys.forEach {
                edit.remove(it)
                edit.remove(epochKey(it.removePrefix(KEY_PREFIX)))
            }
            if (!edit.commit()) throw IllegalStateException("取消保护日志清除失败")
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun markerEpochFromStore(taskId: String, value: Any?): Long? {
        val outer = readEpochKey(prefs, taskId)
        if (outer != null) return outer
        val raw = (value as? String) ?: return null
        // H18-05: never trust the serialization default when the payload lacks a complete epoch.
        return (inspectPayloadEpoch(raw) as? PayloadEpoch.Present)?.value
    }

    private sealed interface PayloadEpoch {
        data class Present(val value: Long) : PayloadEpoch
        data object Absent : PayloadEpoch
        data object Damaged : PayloadEpoch
    }

    /**
     * H18-05: determine whether the raw payload carries a complete, explicit `dataEpoch` field.
     * Valid JSON is inspected structurally (missing key != default 0); damaged/truncated JSON only
     * accepts a complete non-negative number followed by a real delimiter (so `12` truncating to
     * `1` at EOF is never accepted as a known generation).
     */
    private fun inspectPayloadEpoch(raw: String): PayloadEpoch {
        val element = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
        if (element != null) {
            val obj = element as? JsonObject ?: return PayloadEpoch.Damaged
            val field = obj["dataEpoch"] ?: return PayloadEpoch.Absent
            val prim = field as? JsonPrimitive ?: return PayloadEpoch.Damaged
            if (prim.isString) return PayloadEpoch.Damaged
            val value = prim.content.toLongOrNull()?.takeIf { it >= 0L }
                ?: return PayloadEpoch.Damaged
            return PayloadEpoch.Present(value)
        }
        val match = EPOCH_REGEX.find(raw) ?: return PayloadEpoch.Absent
        val value = match.groupValues[1].toLongOrNull()?.takeIf { it >= 0L }
            ?: return PayloadEpoch.Damaged
        return PayloadEpoch.Present(value)
    }

    private fun readEpochKey(prefs: SharedPreferences, taskId: String): Long? {
        val stored = prefs.all[epochKey(taskId)] ?: return null
        val parsed = when (stored) {
            is Long -> stored
            is Int -> stored.toLong()
            is String -> stored.trim().toLongOrNull()
            else -> null
        }
        return parsed?.takeIf { it >= 0L }
    }

    companion object {
        const val PREFS_NAME = "droidcue_cancel_markers"
        private const val KEY_PREFIX = "cancel_marker:"
        private const val EPOCH_KEY_PREFIX = "cancel_epoch:"
        private fun key(taskId: String) = "$KEY_PREFIX$taskId"
        private fun epochKey(taskId: String) = "$EPOCH_KEY_PREFIX$taskId"

        private val SOURCE_REGEX = Regex("\"source\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        /** H18-05: complete number + real delimiter; end-of-string/EOF truncation is rejected. */
        private val EPOCH_REGEX = Regex("\"dataEpoch\"\\s*:\\s*(\\d+)(?=\\s*[,}\\]])")

        /** Best-effort recovery of the data generation from a damaged JSON payload. */
        internal fun recoverEpochFromDamagedPayload(raw: String): Long =
            (inspectPayloadEpochStatic(raw) as? PayloadEpochValue)?.value ?: 0L

        private data class PayloadEpochValue(val value: Long)

        private fun inspectPayloadEpochStatic(raw: String): PayloadEpochValue? {
            val element = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
            if (element != null) {
                val obj = element as? JsonObject ?: return null
                val prim = obj["dataEpoch"] as? JsonPrimitive ?: return null
                if (prim.isString) return null
                return prim.content.toLongOrNull()?.takeIf { it >= 0L }?.let(::PayloadEpochValue)
            }
            val match = EPOCH_REGEX.find(raw) ?: return null
            return match.groupValues[1].toLongOrNull()?.takeIf { it >= 0L }?.let(::PayloadEpochValue)
        }

        /** Best-effort recovery of a source field from a damaged JSON payload. */
        internal fun recoverSourceFromDamagedPayload(raw: String): String {
            val match = SOURCE_REGEX.find(raw) ?: return ""
            val escaped = match.groupValues[1]
            val out = StringBuilder()
            var i = 0
            while (i < escaped.length) {
                val ch = escaped[i]
                if (ch == '\\' && i + 1 < escaped.length) {
                    val next = escaped[i + 1]
                    out.append(
                        when (next) {
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            '"' -> '"'
                            '\\' -> '\\'
                            else -> next
                        }
                    )
                    i += 2
                } else {
                    out.append(ch)
                    i++
                }
            }
            return out.toString().trim()
        }
    }
}
