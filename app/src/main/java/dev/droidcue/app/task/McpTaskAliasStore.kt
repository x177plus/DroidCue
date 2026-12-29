package dev.droidcue.app.task

import dev.droidcue.app.data.AppDatabase

/**
 * M-09: persistent mapping between the external MCP task id (`t_*` returned to callers) and the
 * internal run/database id (`r_*`). Production uses [DbMcpTaskAliasStore]; unit tests share an
 * [InMemoryMcpTaskAliasStore] across queue instances to simulate a process restart.
 */
interface McpTaskAliasStore {
    fun saveAlias(externalId: String, internalId: String, updatedAt: Long)
    fun resolveInternalId(externalId: String): String?
    fun resolveExternalId(internalId: String): String?
    fun deleteAlias(externalId: String)
    fun clear()
}

class InMemoryMcpTaskAliasStore : McpTaskAliasStore {
    private val lock = Any()
    private val forward = LinkedHashMap<String, String>()
    private val reverse = LinkedHashMap<String, String>()

    override fun saveAlias(externalId: String, internalId: String, updatedAt: Long) {
        if (externalId.isBlank() || internalId.isBlank()) return
        synchronized(lock) {
            forward[externalId] = internalId
            reverse[internalId] = externalId
        }
    }

    override fun resolveInternalId(externalId: String): String? =
        synchronized(lock) { forward[externalId] }

    override fun resolveExternalId(internalId: String): String? =
        synchronized(lock) { reverse[internalId] }

    override fun deleteAlias(externalId: String) {
        if (externalId.isBlank()) return
        synchronized(lock) {
            val internal = forward.remove(externalId)
            if (internal != null && reverse[internal] == externalId) {
                reverse.remove(internal)
            }
        }
    }

    override fun clear() {
        synchronized(lock) {
            forward.clear()
            reverse.clear()
        }
    }
}

/** DB-backed alias store (SQLiteOpenHelper in AppDatabase, schema v6). */
class DbMcpTaskAliasStore(private val db: AppDatabase) : McpTaskAliasStore {
    override fun saveAlias(externalId: String, internalId: String, updatedAt: Long) =
        db.saveMcpTaskAlias(externalId, internalId, updatedAt)

    override fun resolveInternalId(externalId: String): String? =
        db.getMcpTaskInternalId(externalId)

    override fun resolveExternalId(internalId: String): String? =
        db.getMcpTaskExternalId(internalId)

    override fun deleteAlias(externalId: String) = db.deleteMcpTaskAlias(externalId)

    override fun clear() = db.clearMcpTaskAliases()
}
