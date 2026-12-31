package dev.droidcue.app.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.droidcue.app.agent.TaskMemoryCard
import dev.droidcue.app.mcp.McpIdempotencyRecord
import dev.droidcue.app.safety.AuditTargetPolicy
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal object AppDatabaseSchema {
    const val VERSION: Int = 12
    const val TASK_MEMORIES_TABLE_SQL: String =
        "CREATE TABLE IF NOT EXISTS task_memories (" +
            "id TEXT PRIMARY KEY, " +
            "task_key TEXT NOT NULL, " +
            "instruction TEXT NOT NULL, " +
            "package_name TEXT NOT NULL DEFAULT '', " +
            "payload_json TEXT NOT NULL, " +
            "created_at INTEGER NOT NULL, " +
            "updated_at INTEGER NOT NULL, " +
            "last_used_at INTEGER, " +
            "use_count INTEGER NOT NULL DEFAULT 0, " +
            "expires_at INTEGER NOT NULL DEFAULT 0)"
    const val TASK_MEMORIES_INDEX_SQL: String =
        "CREATE INDEX IF NOT EXISTS idx_task_memories_key ON task_memories(task_key)"
    const val MCP_IDEMPOTENCY_TABLE_SQL: String =
        "CREATE TABLE IF NOT EXISTS mcp_idempotency (" +
            "idem_key TEXT PRIMARY KEY, " +
            "task_id TEXT NOT NULL, " +
            "internal_id TEXT, " +
            "created_at INTEGER NOT NULL, " +
            "expires_at INTEGER NOT NULL, " +
            "terminal_status TEXT, " +
            "terminal_json TEXT)"
    const val MCP_IDEMPOTENCY_INDEX_SQL: String =
        "CREATE INDEX IF NOT EXISTS idx_mcp_idempotency_task ON mcp_idempotency(task_id)"
    const val TASK_COMPENSATIONS_TABLE_SQL: String =
        "CREATE TABLE IF NOT EXISTS task_compensations (" +
            "internal_id TEXT PRIMARY KEY, " +
            "payload_json TEXT NOT NULL)"
    const val APP_METADATA_TABLE_SQL: String =
        "CREATE TABLE IF NOT EXISTS app_metadata (" +
            "meta_key TEXT PRIMARY KEY, " +
            "meta_value TEXT NOT NULL)"
    const val CONTEXT_STATE_TABLE_SQL: String =
        "CREATE TABLE IF NOT EXISTS context_state (" +
            "id INTEGER PRIMARY KEY CHECK (id = 1), " +
            "payload_json TEXT NOT NULL, " +
            "updated_at INTEGER NOT NULL)"

    fun migrationSql(oldVersion: Int): List<String> = buildList {
        if (oldVersion < 7) {
            add(MCP_IDEMPOTENCY_TABLE_SQL)
            add(MCP_IDEMPOTENCY_INDEX_SQL)
        } else if (oldVersion < 9) {
            add("ALTER TABLE mcp_idempotency ADD COLUMN terminal_json TEXT")
        }
        if (oldVersion < 9) {
            add(TASK_COMPENSATIONS_TABLE_SQL)
        }
        if (oldVersion < 10) {
            add(APP_METADATA_TABLE_SQL)
        }
        if (oldVersion < 11) {
            add(CONTEXT_STATE_TABLE_SQL)
            add("ALTER TABLE tasks ADD COLUMN continued_from_task_id TEXT")
        }
        if (oldVersion < 12) {
            add("ALTER TABLE tasks ADD COLUMN explore_tree TEXT")
            add(TASK_MEMORIES_TABLE_SQL)
            add(TASK_MEMORIES_INDEX_SQL)
        }
    }
}

/** H19-05/M19-05: explicit workflow read outcome (never conflates corruption with deletion). */
sealed interface WorkflowReadResult {
    data class Found(val workflow: WorkflowDefinition) : WorkflowReadResult
    data object Missing : WorkflowReadResult
    data object Corrupt : WorkflowReadResult
    data class Unavailable(val error: Throwable) : WorkflowReadResult
}

/** H19-09/M19-05: workflow list read separating storage failure and corrupt rows. */
data class WorkflowListReadResult(
    val workflows: List<WorkflowDefinition> = emptyList(),
    val corruptedIds: Set<String> = emptySet(),
    val error: Throwable? = null,
)

/** N-05: strict result of disabling every workflow's allowLockedRun flag. */
data class LockedRunsDisableResult(
    val updated: Int = 0,
    val corruptedIds: Set<String> = emptySet(),
    val error: Throwable? = null,
) {
    val ok: Boolean get() = error == null && corruptedIds.isEmpty()
}

class AppDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "droidcue.db", null, AppDatabaseSchema.VERSION) {

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private fun bump() {
        _revision.value = _revision.value + 1
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE tasks (
                id TEXT PRIMARY KEY,
                source TEXT NOT NULL,
                instruction TEXT NOT NULL,
                voice_transcript_json TEXT,
                status TEXT NOT NULL,
                cancel_reason TEXT,
                created_at INTEGER NOT NULL,
                started_at INTEGER,
                finished_at INTEGER,
                result_summary TEXT,
                error TEXT,
                error_code TEXT,
                client_name TEXT,
                workflow_id TEXT,
                workflow_version INTEGER,
                handling TEXT NOT NULL DEFAULT 'ai',
                session_id TEXT,
                pending_verify INTEGER NOT NULL DEFAULT 0,
                continued_from_task_id TEXT,
                explore_tree TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE task_steps (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id TEXT NOT NULL,
                seq INTEGER NOT NULL,
                actor TEXT NOT NULL,
                iteration_path TEXT,
                action_json TEXT,
                action_summary TEXT,
                target_summary TEXT,
                precheck TEXT,
                postcheck TEXT,
                result TEXT,
                error TEXT,
                elapsed_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_task_steps_task ON task_steps(task_id, seq)")
        db.execSQL("CREATE INDEX idx_tasks_session ON tasks(session_id)")
        db.execSQL(
            """
            CREATE TABLE workflows (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                current_version INTEGER NOT NULL,
                enabled INTEGER NOT NULL,
                draft INTEGER NOT NULL,
                definition_json TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE workflow_versions (
                workflow_id TEXT NOT NULL,
                version INTEGER NOT NULL,
                definition_json TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                PRIMARY KEY(workflow_id, version)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE runs (
                id TEXT PRIMARY KEY,
                workflow_id TEXT NOT NULL,
                workflow_version INTEGER NOT NULL,
                workflow_name TEXT NOT NULL,
                trigger_type TEXT NOT NULL,
                status TEXT NOT NULL,
                cancel_reason TEXT,
                started_at INTEGER NOT NULL,
                finished_at INTEGER,
                error TEXT,
                error_code TEXT,
                summary TEXT,
                total_elapsed_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE run_steps (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                run_id TEXT NOT NULL,
                seq INTEGER NOT NULL,
                actor TEXT NOT NULL,
                iteration_path TEXT,
                action_json TEXT,
                action_summary TEXT,
                target_summary TEXT,
                precheck TEXT,
                postcheck TEXT,
                result TEXT,
                error TEXT,
                elapsed_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_run_steps_run ON run_steps(run_id, seq)")
        db.execSQL(
            """
            CREATE TABLE audit_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER NOT NULL,
                source TEXT NOT NULL,
                action_type TEXT NOT NULL,
                risk_level TEXT NOT NULL,
                decision TEXT NOT NULL,
                target_app TEXT NOT NULL,
                summary TEXT NOT NULL
            )
            """.trimIndent()
        )
        createRecordSegmentsTable(db)
        createLiveSessionsTable(db)
        createMcpTaskAliasesTable(db)
        createMcpIdempotencyTable(db)
        createTaskCompensationsTable(db)
        db.execSQL(AppDatabaseSchema.APP_METADATA_TABLE_SQL)
        createContextStateTable(db)
        createTaskMemoriesTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createRecordSegmentsTable(db)
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE tasks ADD COLUMN handling TEXT NOT NULL DEFAULT 'ai'")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE tasks ADD COLUMN session_id TEXT")
            if (oldVersion >= 2) {
                db.execSQL("ALTER TABLE record_segments ADD COLUMN session_id TEXT")
            }
            createLiveSessionsTable(db)
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_tasks_session ON tasks(session_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_record_segments_session ON record_segments(session_id)")
        }
        if (oldVersion < 5 && oldVersion >= 4) {
            db.execSQL("ALTER TABLE live_sessions ADD COLUMN title TEXT")
        }
        if (oldVersion < 6) {
            createMcpTaskAliasesTable(db)
        }
        if (oldVersion < 7) {
            createMcpIdempotencyTable(db)
        } else if (oldVersion < 9) {
            db.execSQL("ALTER TABLE mcp_idempotency ADD COLUMN terminal_json TEXT")
        }
        if (oldVersion < 8) {
            db.execSQL("ALTER TABLE tasks ADD COLUMN pending_verify INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 9) {
            createTaskCompensationsTable(db)
        }
        if (oldVersion < 10) {
            db.execSQL(AppDatabaseSchema.APP_METADATA_TABLE_SQL)
        }
        if (oldVersion < 11) {
            createContextStateTable(db)
            db.execSQL("ALTER TABLE tasks ADD COLUMN continued_from_task_id TEXT")
        }
        if (oldVersion < 12) {
            db.execSQL("ALTER TABLE tasks ADD COLUMN explore_tree TEXT")
            createTaskMemoriesTable(db)
        }
    }

    private fun createContextStateTable(db: SQLiteDatabase) {
        db.execSQL(AppDatabaseSchema.CONTEXT_STATE_TABLE_SQL)
    }

    private fun createTaskMemoriesTable(db: SQLiteDatabase) {
        db.execSQL(AppDatabaseSchema.TASK_MEMORIES_TABLE_SQL)
        db.execSQL(AppDatabaseSchema.TASK_MEMORIES_INDEX_SQL)
    }

    private fun createMcpIdempotencyTable(db: SQLiteDatabase) {
        db.execSQL(AppDatabaseSchema.MCP_IDEMPOTENCY_TABLE_SQL)
        db.execSQL(AppDatabaseSchema.MCP_IDEMPOTENCY_INDEX_SQL)
    }

    private fun createTaskCompensationsTable(db: SQLiteDatabase) {
        db.execSQL(AppDatabaseSchema.TASK_COMPENSATIONS_TABLE_SQL)
    }

    private fun createMcpTaskAliasesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS mcp_task_aliases (
                external_id TEXT PRIMARY KEY,
                internal_id TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mcp_task_aliases_internal ON mcp_task_aliases(internal_id)")
    }

    @Synchronized
    fun saveMcpTaskAlias(externalId: String, internalId: String, updatedAt: Long) {
        if (externalId.isBlank() || internalId.isBlank()) return
        val values = ContentValues().apply {
            put("external_id", externalId)
            put("internal_id", internalId)
            put("updated_at", updatedAt)
        }
        writableDatabase.insertWithOnConflict("mcp_task_aliases", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun getMcpTaskInternalId(externalId: String): String? {
        if (externalId.isBlank()) return null
        readableDatabase.rawQuery(
            "SELECT internal_id FROM mcp_task_aliases WHERE external_id = ?",
            arrayOf(externalId),
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    @Synchronized
    fun getMcpTaskExternalId(internalId: String): String? {
        if (internalId.isBlank()) return null
        readableDatabase.rawQuery(
            "SELECT external_id FROM mcp_task_aliases WHERE internal_id = ? ORDER BY updated_at DESC LIMIT 1",
            arrayOf(internalId),
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    @Synchronized
    fun clearMcpTaskAliases() {
        writableDatabase.delete("mcp_task_aliases", null, null)
    }

    @Synchronized
    fun deleteMcpTaskAlias(externalId: String) {
        if (externalId.isBlank()) return
        writableDatabase.delete("mcp_task_aliases", "external_id = ?", arrayOf(externalId))
    }

    @Synchronized
    fun loadMcpIdempotencyRecords(): List<McpIdempotencyRecord> {
        val out = mutableListOf<McpIdempotencyRecord>()
        readableDatabase.rawQuery("SELECT * FROM mcp_idempotency", null).use { c ->
            while (c.moveToNext()) {
                out += McpIdempotencyRecord(
                    key = c.getString(c.getColumnIndexOrThrow("idem_key")),
                    taskId = c.getString(c.getColumnIndexOrThrow("task_id")),
                    internalId = cursorString(c, "internal_id"),
                    createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
                    expiresAt = c.getLong(c.getColumnIndexOrThrow("expires_at")),
                    terminalStatus = cursorString(c, "terminal_status"),
                    terminalJson = cursorString(c, "terminal_json"),
                )
            }
        }
        return out
    }

    @Synchronized
    fun saveMcpIdempotencyRecord(record: McpIdempotencyRecord) {
        if (record.key.isBlank()) return
        val values = ContentValues().apply {
            put("idem_key", record.key)
            put("task_id", record.taskId)
            put("internal_id", record.internalId)
            put("created_at", record.createdAt)
            put("expires_at", record.expiresAt)
            put("terminal_status", record.terminalStatus)
            put("terminal_json", record.terminalJson)
        }
        writableDatabase.insertWithOnConflict("mcp_idempotency", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun deleteMcpIdempotencyRecord(key: String) {
        if (key.isBlank()) return
        writableDatabase.delete("mcp_idempotency", "idem_key = ?", arrayOf(key))
    }

    @Synchronized
    fun clearMcpIdempotencyRecords() {
        writableDatabase.delete("mcp_idempotency", null, null)
    }

    @Synchronized
    fun saveTaskCompensation(record: TaskCompensationRecord) {
        if (record.internalId.isBlank()) return
        val values = ContentValues().apply {
            put("internal_id", record.internalId)
            put("payload_json", AppJson.encodeToString(TaskCompensationRecord.serializer(), record))
        }
        writableDatabase.insertWithOnConflict("task_compensations", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun loadTaskCompensations(): List<TaskCompensationRecord> {
        val out = mutableListOf<TaskCompensationRecord>()
        readableDatabase.rawQuery(
            "SELECT internal_id, payload_json FROM task_compensations",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val rowId = c.getString(0)?.trim().orEmpty()
                val json = c.getString(1)
                val decoded = json?.let {
                    runCatching { AppJson.decodeFromString(TaskCompensationRecord.serializer(), it) }
                        .getOrNull()
                }
                if (decoded != null) {
                    out += if (rowId.isNotBlank() && decoded.internalId != rowId) {
                        decoded.copy(internalId = rowId)
                    } else {
                        decoded
                    }
                } else if (rowId.isNotBlank()) {
                    // H12-02: never silently drop a compensation row with an undecodable payload.
                    // Preserve the primary-key protection id; TaskEngine reconstructs cancel facts
                    // from the task row/alias/idempotency tables.
                    out += TaskCompensationRecord(
                        internalId = rowId,
                        mode = "CORRUPT_PAYLOAD",
                        lastError = "补偿载荷损坏或无法解析",
                        payloadCorrupt = true,
                    )
                }
            }
        }
        return out
    }

    @Synchronized
    fun deleteTaskCompensation(internalId: String) {
        if (internalId.isBlank()) return
        writableDatabase.delete("task_compensations", "internal_id = ?", arrayOf(internalId))
    }

    /**
     * M10-02/H12-02: durable cancellation marker for a still-active row when compensation intent
     * persistence fails or the process crashes before the intent is written. The row stays
     * non-terminal (no destructive cleanup) but cancel_reason records the accepted source so a
     * restart protects it from interrupted-FAILED recovery and can finish cancellation later.
     */
    @Synchronized
    fun markTaskCancelRequested(id: String, source: String): Boolean {
        if (id.isBlank() || source.isBlank()) return false
        val updated = writableDatabase.update(
            "tasks",
            ContentValues().apply { put("cancel_reason", source) },
            "id = ? AND status IN (?, ?, ?) AND (cancel_reason IS NULL OR cancel_reason = '')",
            arrayOf(id, TaskStatus.RUNNING.wire, TaskStatus.QUEUED.wire, TaskStatus.NEEDS_USER.wire),
        )
        if (updated > 0) bump()
        return updated > 0
    }

    @Synchronized
    fun listCancelRequestedRecoveryTasks(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        readableDatabase.rawQuery(
            "SELECT id, cancel_reason FROM tasks WHERE status IN (?, ?, ?) " +
                "AND cancel_reason IS NOT NULL AND cancel_reason != ''",
            arrayOf(TaskStatus.RUNNING.wire, TaskStatus.QUEUED.wire, TaskStatus.NEEDS_USER.wire),
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val source = c.getString(1)
                if (!id.isNullOrBlank() && !source.isNullOrBlank()) out += id to source
            }
        }
        return out
    }

    private fun createRecordSegmentsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS record_segments (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                source TEXT NOT NULL,
                instruction TEXT NOT NULL,
                started_at INTEGER NOT NULL,
                ended_at INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                actions_json TEXT NOT NULL,
                session_id TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_record_segments_session ON record_segments(session_id)")
    }

    private fun createLiveSessionsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS live_sessions (
                id TEXT PRIMARY KEY,
                source TEXT NOT NULL,
                status TEXT NOT NULL,
                started_at INTEGER NOT NULL,
                ended_at INTEGER,
                created_at INTEGER NOT NULL,
                cancel_reason TEXT,
                title TEXT
            )
            """.trimIndent()
        )
    }

    /**
     * M5-08: atomic conditional cancellation for a task row that has no live in-memory instance.
     * Only non-terminal rows (including NEEDS_USER) can be changed to CANCELLED; returns whether
     * the row was actually updated so callers never report a false success on already-terminal DB.
     */
    @Synchronized
    fun cancelTaskIfActive(
        id: String,
        source: String,
        finishedAt: Long,
        summary: String,
    ): Boolean {
        val values = ContentValues().apply {
            put("status", TaskStatus.CANCELLED.wire)
            put("cancel_reason", source)
            put("finished_at", finishedAt)
            put("result_summary", summary)
        }
        val updated = writableDatabase.update(
            "tasks",
            values,
            "id = ? AND status IN (?, ?, ?)",
            arrayOf(id, TaskStatus.QUEUED.wire, TaskStatus.RUNNING.wire, TaskStatus.NEEDS_USER.wire),
        )
        if (updated > 0) bump()
        return updated > 0
    }

    @Synchronized
    fun saveTask(task: TaskRecord) {
        saveTaskInternal(task, preservePersistedCancelled = false)
    }

    /**
     * M5-08: terminal finalize saves must never overwrite a cancellation that was already accepted
     * in SQLite (e.g. NEEDS_USER cancel racing with a stale finalize snapshot). Returns true when
     * the row was written, false when the persisted CANCELLED fact was preserved.
     */
    @Synchronized
    fun saveTaskUnlessCancelled(task: TaskRecord): Boolean =
        saveTaskInternal(task, preservePersistedCancelled = true)

    private fun saveTaskInternal(task: TaskRecord, preservePersistedCancelled: Boolean): Boolean {
        val db = writableDatabase
        var wrote = true
        db.beginTransaction()
        try {
            // H8-03: terminal/late saves are update-only. A row that no longer exists (e.g. after
            // clear-all-data) must never be recreated via CONFLICT_REPLACE with stale task/steps.
            var existingCancelReason: String? = null
            val existing = db.query(
                "tasks",
                arrayOf("status", "cancel_reason"),
                "id = ?",
                arrayOf(task.id),
                null,
                null,
                null,
            ).use { c ->
                if (c.moveToFirst()) {
                    existingCancelReason = if (c.isNull(1)) null else c.getString(1)
                    if (!c.isNull(0)) c.getString(0) else null
                } else {
                    null
                }
            }
            if (preservePersistedCancelled) {
                if (existing == null) {
                    wrote = false
                } else if (task.status != TaskStatus.CANCELLED && existing == TaskStatus.CANCELLED.wire) {
                    wrote = false
                }
            }
            if (wrote) {
                // H19-04/M19-01: never overwrite a persisted accepted-cancel reason with null on
                // a non-cancelled terminal publish.
                val persistedCancelReason = task.cancelReason ?: existingCancelReason
                    ?.takeIf { task.status != TaskStatus.CANCELLED && it.isNotBlank() }
                val values = ContentValues().apply {
                    put("id", task.id)
                    put("source", task.source)
                    put("instruction", task.instruction)
                    put("voice_transcript_json", AppJson.encodeToString(task.voiceTranscripts))
                    put("status", task.status.wire)
                    put("cancel_reason", persistedCancelReason)
                    put("created_at", task.createdAt)
                    put("started_at", task.startedAt)
                    put("finished_at", task.finishedAt)
                    put("result_summary", task.resultSummary)
                    put("error", task.error)
                    put("error_code", task.errorCode)
                    put("client_name", task.clientName)
                    put("workflow_id", task.workflowId)
                    put("workflow_version", task.workflowVersion)
                    put("handling", task.handling)
                    put("session_id", task.sessionId)
                    put("pending_verify", if (task.pendingVerify) 1 else 0)
                    put("continued_from_task_id", task.continuedFromTaskId)
                    put("explore_tree", task.exploreTree)
                }
                if (preservePersistedCancelled) {
                    val updated = db.update("tasks", values, "id = ?", arrayOf(task.id))
                    if (updated <= 0) {
                        wrote = false
                    } else {
                        db.delete("task_steps", "task_id = ?", arrayOf(task.id))
                        task.steps.forEachIndexed { index, step ->
                            insertStep(db, "task_steps", "task_id", task.id, index + 1, step)
                        }
                    }
                } else {
                    db.insertWithOnConflict("tasks", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                    db.delete("task_steps", "task_id = ?", arrayOf(task.id))
                    task.steps.forEachIndexed { index, step ->
                        insertStep(db, "task_steps", "task_id", task.id, index + 1, step)
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (wrote) bump()
        return wrote
    }

    private fun insertStep(
        db: SQLiteDatabase,
        table: String,
        parentColumn: String,
        parentId: String,
        seq: Int,
        step: TaskStepData,
    ) {
        val values = ContentValues().apply {
            put(parentColumn, parentId)
            put("seq", seq)
            put("actor", step.actor)
            put("iteration_path", step.iterationPath)
            put("action_json", step.actionJson)
            put("action_summary", step.actionSummary)
            put("target_summary", step.targetSummary)
            put("precheck", step.precheck)
            put("postcheck", step.postcheck)
            put("result", step.result)
            put("error", step.error)
            put("elapsed_ms", step.elapsedMs)
        }
        db.insert(table, null, values)
    }

    private fun cursorString(c: Cursor, name: String): String? {
        val idx = c.getColumnIndex(name)
        return if (idx < 0 || c.isNull(idx)) null else c.getString(idx)
    }

    private fun cursorLong(c: Cursor, name: String): Long? {
        val idx = c.getColumnIndex(name)
        return if (idx < 0 || c.isNull(idx)) null else c.getLong(idx)
    }

    private fun cursorInt(c: Cursor, name: String): Int {
        val idx = c.getColumnIndex(name)
        return if (idx < 0 || c.isNull(idx)) 0 else c.getInt(idx)
    }

    @Synchronized
    fun getTask(id: String): TaskRecord? {
        readableDatabase.rawQuery("SELECT * FROM tasks WHERE id = ?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) return null
            return readTask(c)
        }
    }

    private fun readTask(c: Cursor): TaskRecord {
        val id = c.getString(c.getColumnIndexOrThrow("id"))
        val transcripts = cursorString(c, "voice_transcript_json")?.let {
            runCatching { AppJson.decodeFromString<List<VoiceLine>>(it) }.getOrDefault(emptyList())
        } ?: emptyList()
        return TaskRecord(
            id = id,
            source = c.getString(c.getColumnIndexOrThrow("source")),
            instruction = c.getString(c.getColumnIndexOrThrow("instruction")),
            voiceTranscripts = transcripts,
            status = TaskStatus.from(cursorString(c, "status")),
            cancelReason = cursorString(c, "cancel_reason"),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            startedAt = cursorLong(c, "started_at"),
            finishedAt = cursorLong(c, "finished_at"),
            resultSummary = cursorString(c, "result_summary"),
            error = cursorString(c, "error"),
            errorCode = cursorString(c, "error_code"),
            clientName = cursorString(c, "client_name"),
            workflowId = cursorString(c, "workflow_id"),
            workflowVersion = cursorLong(c, "workflow_version")?.toInt(),
            steps = readSteps("task_steps", "task_id", id),
            handling = cursorString(c, "handling") ?: "ai",
            sessionId = cursorString(c, "session_id"),
            pendingVerify = cursorInt(c, "pending_verify") != 0,
            continuedFromTaskId = cursorString(c, "continued_from_task_id"),
            exploreTree = cursorString(c, "explore_tree"),
        )
    }

    private fun readSteps(table: String, parentColumn: String, parentId: String): List<TaskStepData> {
        val out = mutableListOf<TaskStepData>()
        readableDatabase.rawQuery(
            "SELECT * FROM $table WHERE $parentColumn = ? ORDER BY seq ASC",
            arrayOf(parentId),
        ).use { c ->
            while (c.moveToNext()) {
                out += TaskStepData(
                    seq = c.getInt(c.getColumnIndexOrThrow("seq")),
                    actor = cursorString(c, "actor") ?: "ai",
                    iterationPath = cursorString(c, "iteration_path"),
                    actionJson = cursorString(c, "action_json") ?: "{}",
                    actionSummary = cursorString(c, "action_summary") ?: "",
                    targetSummary = cursorString(c, "target_summary") ?: "",
                    precheck = cursorString(c, "precheck") ?: "",
                    postcheck = cursorString(c, "postcheck") ?: "",
                    result = cursorString(c, "result") ?: "success",
                    error = cursorString(c, "error"),
                    elapsedMs = cursorLong(c, "elapsed_ms") ?: 0,
                )
            }
        }
        return out
    }

    @Synchronized
    fun listTasks(limit: Int = 200): List<TaskRecord> {
        val out = mutableListOf<TaskRecord>()
        readableDatabase.rawQuery("SELECT * FROM tasks ORDER BY created_at DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) out += readTask(c)
        }
        return out
    }

    @Synchronized
    fun deleteTask(id: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("task_steps", "task_id = ?", arrayOf(id))
            db.delete("tasks", "id = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
    }

    @Synchronized
    fun saveWorkflow(workflow: WorkflowDefinition) {
        val db = writableDatabase
        val json = AppJson.encodeToString(workflow)
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("id", workflow.id)
                put("name", workflow.name)
                put("current_version", workflow.version)
                put("enabled", if (workflow.enabled) 1 else 0)
                put("draft", if (workflow.draft) 1 else 0)
                put("definition_json", json)
                put("created_at", workflow.createdAt)
                put("updated_at", workflow.updatedAt)
            }
            db.insertWithOnConflict("workflows", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            val versionValues = ContentValues().apply {
                put("workflow_id", workflow.id)
                put("version", workflow.version)
                put("definition_json", json)
                put("created_at", workflow.updatedAt)
            }
            db.insertWithOnConflict("workflow_versions", null, versionValues, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
    }

    /**
     * Conditionally disables a workflow only if it is still the exact version/update seen by the
     * caller. The definition's updatedAt/version are preserved so a once auto-disable remains
     * distinguishable from a user-initiated disable and never overwrites newer user edits.
     */
    @Synchronized
    fun disableWorkflowIfUnchanged(
        workflowId: String,
        expectedVersion: Int,
        expectedUpdatedAt: Long,
    ): Boolean {
        val current = getWorkflow(workflowId) ?: return false
        if (!current.enabled || current.version != expectedVersion || current.updatedAt != expectedUpdatedAt) {
            return false
        }
        val updated = current.copy(enabled = false)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("enabled", 0)
                put("definition_json", AppJson.encodeToString(updated))
            }
            val rows = db.update(
                "workflows",
                values,
                "id = ? AND current_version = ? AND updated_at = ? AND enabled = 1",
                arrayOf(workflowId, expectedVersion.toString(), expectedUpdatedAt.toString()),
            )
            if (rows <= 0) return false
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
        return true
    }

    @Synchronized
    fun listWorkflows(): List<WorkflowDefinition> = readWorkflowList().workflows

    /** H19-09/M19-05: strict workflow list read (errors and corrupt rows are explicit). */
    @Synchronized
    fun readWorkflowList(): WorkflowListReadResult = try {
        val out = mutableListOf<WorkflowDefinition>()
        val corrupted = linkedSetOf<String>()
        readableDatabase.rawQuery("SELECT id, definition_json FROM workflows ORDER BY updated_at DESC", null).use { c ->
            while (c.moveToNext()) {
                val id = if (c.isNull(0)) "" else c.getString(0)
                val json = if (c.isNull(1)) null else c.getString(1)
                val decoded = json?.let {
                    runCatching { AppJson.decodeFromString<WorkflowDefinition>(it) }.getOrNull()
                }
                if (decoded != null) {
                    out += decoded
                } else {
                    corrupted += id
                }
            }
        }
        WorkflowListReadResult(workflows = out, corruptedIds = corrupted)
    } catch (t: Throwable) {
        WorkflowListReadResult(error = t)
    }

    /** H19-05/M19-05: read outcome differentiating Found/Missing/Corrupt/Unavailable. */
    @Synchronized
    fun readWorkflow(id: String): WorkflowReadResult = try {
        readableDatabase.rawQuery("SELECT definition_json FROM workflows WHERE id = ?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) {
                WorkflowReadResult.Missing
            } else {
                val json = if (c.isNull(0)) null else c.getString(0)
                val decoded = json?.let {
                    runCatching { AppJson.decodeFromString<WorkflowDefinition>(it) }.getOrNull()
                }
                if (decoded == null) WorkflowReadResult.Corrupt else WorkflowReadResult.Found(decoded)
            }
        }
    } catch (t: Throwable) {
        WorkflowReadResult.Unavailable(t)
    }

    @Synchronized
    fun getWorkflow(id: String): WorkflowDefinition? = when (val read = readWorkflow(id)) {
        is WorkflowReadResult.Found -> read.workflow
        else -> null
    }

    @Synchronized
    fun readWorkflowVersion(id: String, version: Int): WorkflowReadResult = try {
        readableDatabase.rawQuery(
            "SELECT definition_json FROM workflow_versions WHERE workflow_id = ? AND version = ?",
            arrayOf(id, version.toString()),
        ).use { c ->
            if (!c.moveToFirst()) {
                WorkflowReadResult.Missing
            } else {
                val json = if (c.isNull(0)) null else c.getString(0)
                val decoded = json?.let {
                    runCatching { AppJson.decodeFromString<WorkflowDefinition>(it) }.getOrNull()
                }
                if (decoded == null) WorkflowReadResult.Corrupt else WorkflowReadResult.Found(decoded)
            }
        }
    } catch (t: Throwable) {
        WorkflowReadResult.Unavailable(t)
    }

    @Synchronized
    fun getWorkflowVersion(id: String, version: Int): WorkflowDefinition? =
        when (val read = readWorkflowVersion(id, version)) {
            is WorkflowReadResult.Found -> read.workflow
            else -> null
        }

    @Synchronized
    fun deleteWorkflow(id: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("workflow_versions", "workflow_id = ?", arrayOf(id))
            db.delete("workflows", "id = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
    }

    /**
     * N-05: strict reader (never silently treats a failed/corrupt read as an empty list).
     * Readable workflows are updated to allowLockedRun=false; storage failure or corrupt rows
     * return a non-ok result so callers can keep the credential / retry instead of claiming success.
     */
    @Synchronized
    fun disableAllLockedRuns(): LockedRunsDisableResult {
        val read = readWorkflowList()
        read.error?.let { return LockedRunsDisableResult(error = it) }
        val targets = read.workflows
            .filter { it.policy.allowLockedRun }
            .map { wf -> wf.copy(policy = wf.policy.copy(allowLockedRun = false)) }
        return try {
            if (targets.isNotEmpty()) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    targets.forEach { wf ->
                        val values = ContentValues().apply {
                            put("definition_json", AppJson.encodeToString(wf))
                            put("updated_at", wf.updatedAt)
                        }
                        db.update("workflows", values, "id = ?", arrayOf(wf.id))
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                bump()
            }
            LockedRunsDisableResult(
                updated = targets.size,
                corruptedIds = read.corruptedIds,
            )
        } catch (t: Throwable) {
            LockedRunsDisableResult(
                updated = 0,
                corruptedIds = read.corruptedIds,
                error = t,
            )
        }
    }

    @Synchronized
    fun saveRun(run: RunRecord) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("id", run.id)
                put("workflow_id", run.workflowId)
                put("workflow_version", run.workflowVersion)
                put("workflow_name", run.workflowName)
                put("trigger_type", run.triggerType)
                put("status", run.status.wire)
                put("cancel_reason", run.cancelReason)
                put("started_at", run.startedAt)
                put("finished_at", run.finishedAt)
                put("error", run.error)
                put("error_code", run.errorCode)
                put("summary", run.summary)
                put("total_elapsed_ms", run.totalElapsedMs)
            }
            db.insertWithOnConflict("runs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.delete("run_steps", "run_id = ?", arrayOf(run.id))
            run.steps.forEachIndexed { index, step ->
                insertStep(db, "run_steps", "run_id", run.id, index + 1, step)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
    }

    private fun readRun(c: Cursor): RunRecord {
        val id = c.getString(c.getColumnIndexOrThrow("id"))
        return RunRecord(
            id = id,
            workflowId = c.getString(c.getColumnIndexOrThrow("workflow_id")),
            workflowVersion = c.getInt(c.getColumnIndexOrThrow("workflow_version")),
            workflowName = c.getString(c.getColumnIndexOrThrow("workflow_name")),
            triggerType = c.getString(c.getColumnIndexOrThrow("trigger_type")),
            status = TaskStatus.from(cursorString(c, "status")),
            cancelReason = cursorString(c, "cancel_reason"),
            startedAt = c.getLong(c.getColumnIndexOrThrow("started_at")),
            finishedAt = cursorLong(c, "finished_at"),
            error = cursorString(c, "error"),
            errorCode = cursorString(c, "error_code"),
            summary = cursorString(c, "summary"),
            totalElapsedMs = cursorLong(c, "total_elapsed_ms") ?: 0,
            steps = readSteps("run_steps", "run_id", id),
        )
    }

    @Synchronized
    fun listRuns(limit: Int = 200): List<RunRecord> {
        val out = mutableListOf<RunRecord>()
        readableDatabase.rawQuery("SELECT * FROM runs ORDER BY started_at DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) out += readRun(c)
        }
        return out
    }

    @Synchronized
    fun getRun(id: String): RunRecord? {
        readableDatabase.rawQuery("SELECT * FROM runs WHERE id = ?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) return null
            return readRun(c)
        }
    }

    @Synchronized
    fun deleteRun(id: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("run_steps", "run_id = ?", arrayOf(id))
            db.delete("runs", "id = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
    }

    @Synchronized
    fun saveSegment(segment: RecordedSegment) {
        val values = ContentValues().apply {
            put("id", segment.id)
            put("title", segment.title)
            put("source", segment.source)
            put("instruction", segment.instruction)
            put("started_at", segment.startedAt)
            put("ended_at", segment.endedAt)
            put("created_at", segment.createdAt)
            put("actions_json", AppJson.encodeToString(segment.actions))
            put("session_id", segment.sessionId)
        }
        writableDatabase.insertWithOnConflict("record_segments", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        bump()
    }

    @Synchronized
    fun getSegment(id: String): RecordedSegment? {
        readableDatabase.rawQuery("SELECT * FROM record_segments WHERE id = ?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) return null
            return readSegment(c)
        }
    }

    @Synchronized
    fun listSegments(limit: Int = 200): List<RecordedSegment> {
        val out = mutableListOf<RecordedSegment>()
        readableDatabase.rawQuery(
            "SELECT * FROM record_segments ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) out += readSegment(c)
        }
        return out
    }

    private fun readSegment(c: Cursor): RecordedSegment {
        val actionsJson = cursorString(c, "actions_json").orEmpty()
        val actions = runCatching { AppJson.decodeFromString<List<RecordedAction>>(actionsJson) }.getOrDefault(emptyList())
        return RecordedSegment(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            title = cursorString(c, "title") ?: "",
            source = cursorString(c, "source") ?: "phone",
            instruction = cursorString(c, "instruction") ?: "",
            startedAt = cursorLong(c, "started_at") ?: 0,
            endedAt = cursorLong(c, "ended_at") ?: 0,
            createdAt = cursorLong(c, "created_at") ?: 0,
            actions = actions,
            sessionId = cursorString(c, "session_id"),
        )
    }

    @Synchronized
    fun deleteSegment(id: String) {
        writableDatabase.delete("record_segments", "id = ?", arrayOf(id))
        bump()
    }

    @Synchronized
    fun listTasksBySession(sessionId: String): List<TaskRecord> {
        val out = mutableListOf<TaskRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM tasks WHERE session_id = ? ORDER BY created_at ASC",
            arrayOf(sessionId),
        ).use { c ->
            while (c.moveToNext()) out += readTask(c)
        }
        return out
    }

    @Synchronized
    fun listSegmentsBySession(sessionId: String): List<RecordedSegment> {
        val out = mutableListOf<RecordedSegment>()
        readableDatabase.rawQuery(
            "SELECT * FROM record_segments WHERE session_id = ? ORDER BY created_at ASC",
            arrayOf(sessionId),
        ).use { c ->
            while (c.moveToNext()) out += readSegment(c)
        }
        return out
    }

    @Synchronized
    fun saveLiveSession(session: LiveSessionRecord) {
        val values = ContentValues().apply {
            put("id", session.id)
            put("source", session.source)
            put("status", session.status.wire)
            put("started_at", session.startedAt)
            put("ended_at", session.endedAt)
            put("created_at", session.createdAt)
            put("cancel_reason", session.cancelReason)
            put("title", session.title)
        }
        writableDatabase.insertWithOnConflict("live_sessions", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        bump()
    }

    /** Returns true when the session still exists and the title was updated. */
    @Synchronized
    fun updateLiveSessionTitle(id: String, title: String): Boolean {
        val values = ContentValues().apply { put("title", title) }
        val updated = writableDatabase.update("live_sessions", values, "id = ?", arrayOf(id))
        if (updated > 0) bump()
        return updated > 0
    }

    @Synchronized
    fun getLiveSession(id: String): LiveSessionRecord? {
        readableDatabase.rawQuery("SELECT * FROM live_sessions WHERE id = ?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) return null
            return readLiveSession(c)
        }
    }

    @Synchronized
    fun listLiveSessions(limit: Int = 200): List<LiveSessionRecord> {
        val out = mutableListOf<LiveSessionRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM live_sessions ORDER BY started_at DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) out += readLiveSession(c)
        }
        return out
    }

    private fun readLiveSession(c: Cursor): LiveSessionRecord = LiveSessionRecord(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        source = cursorString(c, "source") ?: "phone",
        status = TaskStatus.from(cursorString(c, "status")),
        startedAt = cursorLong(c, "started_at") ?: 0,
        endedAt = cursorLong(c, "ended_at"),
        createdAt = cursorLong(c, "created_at") ?: 0,
        cancelReason = cursorString(c, "cancel_reason"),
        title = cursorString(c, "title"),
    )

    @Synchronized
    fun deleteLiveSession(id: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("task_steps", "task_id IN (SELECT id FROM tasks WHERE session_id = ?)", arrayOf(id))
            db.delete("tasks", "session_id = ?", arrayOf(id))
            db.delete("record_segments", "session_id = ?", arrayOf(id))
            db.delete("live_sessions", "id = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
    }

    /** M6-01: old-process active task ids captured once at startup before any new task can start. */
    @Synchronized
    fun listRecoveryTaskIds(): List<String> = mutableListOf<String>().also { out ->
        readableDatabase.rawQuery(
            "SELECT id FROM tasks WHERE status IN (?, ?, ?)",
            arrayOf(TaskStatus.RUNNING.wire, TaskStatus.QUEUED.wire, TaskStatus.NEEDS_USER.wire),
        ).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
    }

    /** M6-01: old-process running run ids captured once at startup. */
    @Synchronized
    fun listRecoveryRunIds(): List<String> = mutableListOf<String>().also { out ->
        readableDatabase.rawQuery(
            "SELECT id FROM runs WHERE status = ?",
            arrayOf(TaskStatus.RUNNING.wire),
        ).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
    }

    /**
     * M-09/N4-M01/M6-01: a new process has no live coroutines for tasks/runs persisted as running
     * or queued by a previous process. Close those orphans with an explicit terminal status so
     * status queries and idempotent retries observe a terminal interrupted result instead of a
     * forever-running row. When [taskIds]/[runIds] are supplied (TaskEngine passes the fixed
     * startup snapshot), only those old-process instances are terminalized so newly started
     * in-process tasks are never clobbered by a retry. Persistent idempotency occupancy is preserved.
     */
    @Synchronized
    fun recoverInterruptedTasks(
        now: Long = System.currentTimeMillis(),
        taskIds: List<String>? = null,
        runIds: List<String>? = null,
    ): Int {
        val db = writableDatabase
        var changed = 0
        db.beginTransaction()
        try {
            val taskValues = ContentValues().apply {
                put("status", TaskStatus.FAILED.wire)
                put("finished_at", now)
                put("error", "应用进程重启，任务执行被中断")
                put("error_code", "interrupted")
                put("result_summary", "执行被中断")
            }
            val taskStatusPlaceholders = "?, ?, ?"
            if (taskIds == null) {
                changed += db.update(
                    "tasks",
                    taskValues,
                    "status IN ($taskStatusPlaceholders)",
                    arrayOf(TaskStatus.RUNNING.wire, TaskStatus.QUEUED.wire, TaskStatus.NEEDS_USER.wire),
                )
            } else if (taskIds.isNotEmpty()) {
                val placeholders = taskIds.joinToString(",") { "?" }
                changed += db.update(
                    "tasks",
                    taskValues,
                    "status IN ($taskStatusPlaceholders) AND id IN ($placeholders)",
                    arrayOf(
                        TaskStatus.RUNNING.wire, TaskStatus.QUEUED.wire, TaskStatus.NEEDS_USER.wire,
                    ) + taskIds,
                )
            }
            val runValues = ContentValues().apply {
                put("status", TaskStatus.FAILED.wire)
                put("finished_at", now)
                put("error", "应用进程重启，流程执行被中断")
                put("error_code", "interrupted")
                put("summary", "执行被中断")
            }
            if (runIds == null) {
                changed += db.update(
                    "runs",
                    runValues,
                    "status = ?",
                    arrayOf(TaskStatus.RUNNING.wire),
                )
            } else if (runIds.isNotEmpty()) {
                val placeholders = runIds.joinToString(",") { "?" }
                changed += db.update(
                    "runs",
                    runValues,
                    "status = ? AND id IN ($placeholders)",
                    arrayOf(TaskStatus.RUNNING.wire) + runIds,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (changed > 0) bump()
        return changed
    }

    /**
     * Closes live sessions left as running after an app process restart.
     * M19-04: [excludeIds] contains sessions created by THIS process while startup recovery was
     * delayed (e.g. epoch load failure retry), so they are never mistaken for stale orphans.
     */
    @Synchronized
    fun recoverInterruptedLiveSessions(
        now: Long = System.currentTimeMillis(),
        excludeIds: Set<String> = emptySet(),
    ) {
        val db = writableDatabase
        val interrupted = mutableListOf<LiveSessionRecord>()
        db.rawQuery("SELECT * FROM live_sessions WHERE status = ?", arrayOf(TaskStatus.RUNNING.wire)).use { c ->
            while (c.moveToNext()) {
                val session = readLiveSession(c)
                if (session.id !in excludeIds) interrupted += session
            }
        }
        if (interrupted.isEmpty()) return
        db.beginTransaction()
        try {
            interrupted.forEach { session ->
                val hasTasks = db.rawQuery(
                    "SELECT 1 FROM tasks WHERE session_id = ? LIMIT 1",
                    arrayOf(session.id),
                ).use { it.moveToFirst() }
                val hasSegments = db.rawQuery(
                    "SELECT 1 FROM record_segments WHERE session_id = ? LIMIT 1",
                    arrayOf(session.id),
                ).use { it.moveToFirst() }
                if (!hasTasks && !hasSegments) {
                    db.delete("live_sessions", "id = ?", arrayOf(session.id))
                } else {
                    val values = ContentValues().apply {
                        put("status", TaskStatus.CANCELLED.wire)
                        put("ended_at", now)
                        put("cancel_reason", "app_restarted")
                    }
                    db.update("live_sessions", values, "id = ?", arrayOf(session.id))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
    }

    @Synchronized
    fun listHistory(): List<RecordItem> = buildHistoryItems(
        sessions = listLiveSessions(),
        tasks = listTasks(),
        runs = listRuns(),
        segments = listSegments(),
    )

    @Synchronized
    fun addAudit(entry: AuditEntry) {
        val values = ContentValues().apply {
            put("ts", entry.ts)
            put("source", entry.source)
            put("action_type", entry.actionType)
            put("risk_level", entry.riskLevel)
            put("decision", entry.decision)
            // M-07: DB audit sink only persists verified/system-read targets; blanks become unknown.
            put("target_app", AuditTargetPolicy.forStorage(entry.actionType, entry.targetApp))
            put("summary", entry.summary)
        }
        writableDatabase.insert("audit_logs", null, values)
    }

    @Synchronized
    fun listAudit(limit: Int = 100): List<AuditEntry> {
        val out = mutableListOf<AuditEntry>()
        readableDatabase.rawQuery("SELECT * FROM audit_logs ORDER BY ts DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) {
                out += AuditEntry(
                    ts = c.getLong(c.getColumnIndexOrThrow("ts")),
                    source = c.getString(c.getColumnIndexOrThrow("source")),
                    actionType = c.getString(c.getColumnIndexOrThrow("action_type")),
                    riskLevel = c.getString(c.getColumnIndexOrThrow("risk_level")),
                    decision = c.getString(c.getColumnIndexOrThrow("decision")),
                    targetApp = c.getString(c.getColumnIndexOrThrow("target_app")),
                    summary = c.getString(c.getColumnIndexOrThrow("summary")),
                )
            }
        }
        return out
    }

    /**
     * H17-04: returns the persisted data generation, or null only when the metadata row truly
     * does not exist (fresh/migrated database). A read failure or invalid stored value throws so
     * TaskEngine keeps startup recovery/new writes fail-closed instead of falling back to 0.
     */
    @Synchronized
    fun readPersistedDataEpoch(): Long? {
        val db = writableDatabase
        return db.rawQuery(
            "SELECT meta_value FROM app_metadata WHERE meta_key = ?",
            arrayOf(DATA_EPOCH_KEY),
        ).use { c ->
            if (!c.moveToFirst()) return null
            parsePersistedEpoch(c.getString(0))
        }
    }

    private fun parsePersistedEpoch(raw: String?): Long {
        val value = raw?.trim()?.toLongOrNull()
            ?: throw IllegalStateException("数据代次元数据损坏：${raw ?: "(null)"}")
        if (value < 0L) throw IllegalStateException("数据代次元数据非法：$value")
        return value
    }

    /** Persisted data generation advanced atomically with every clear-all-data transaction. */
    @Synchronized
    fun currentDataEpoch(): Long = readPersistedDataEpoch() ?: 0L

    /** Persists the single fused context snapshot row (bounded JSON, overwritten each update). */
    @Synchronized
    fun saveContextState(payloadJson: String, updatedAt: Long) {
        val values = ContentValues().apply {
            put("id", 1)
            put("payload_json", payloadJson)
            put("updated_at", updatedAt)
        }
        writableDatabase.insertWithOnConflict("context_state", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun loadContextState(): Pair<String, Long>? {
        readableDatabase.rawQuery(
            "SELECT payload_json, updated_at FROM context_state WHERE id = 1",
            null,
        ).use { c ->
            if (!c.moveToFirst()) return null
            val payload = if (c.isNull(0)) null else c.getString(0)
            if (payload.isNullOrBlank()) return null
            return payload to c.getLong(1)
        }
    }

    @Synchronized
    fun clearContextState() {
        writableDatabase.delete("context_state", "id = 1", null)
    }

    private fun pruneExpiredTaskMemoriesLocked(db: SQLiteDatabase, now: Long) {
        db.delete("task_memories", "expires_at > 0 AND expires_at < ?", arrayOf(now.toString()))
    }

    /** P2: lightweight non-expired task-memory metadata (no payload_json decode). */
    @Synchronized
    fun listTaskMemorySummaries(now: Long = System.currentTimeMillis()): List<TaskMemorySummary> {
        val db = writableDatabase
        pruneExpiredTaskMemoriesLocked(db, now)
        val out = mutableListOf<TaskMemorySummary>()
        db.rawQuery(
            "SELECT id, instruction, package_name, expires_at, updated_at, last_used_at, use_count " +
                "FROM task_memories WHERE expires_at = 0 OR expires_at >= ? " +
                "ORDER BY COALESCE(last_used_at, updated_at) DESC LIMIT 80",
            arrayOf(now.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out += TaskMemorySummary(
                    id = c.getString(0) ?: continue,
                    instruction = c.getString(1).orEmpty(),
                    packageName = c.getString(2).orEmpty(),
                    expiresAt = c.getLong(3),
                    updatedAt = c.getLong(4),
                    lastUsedAt = if (c.isNull(5)) null else c.getLong(5),
                    useCount = c.getInt(6),
                )
            }
        }
        return out
    }

    /** Loads one memory card's full payload (only for the already-matched card). */
    @Synchronized
    fun getTaskMemory(id: String): TaskMemoryCard? {
        val payload = readableDatabase.rawQuery(
            "SELECT payload_json FROM task_memories WHERE id = ?",
            arrayOf(id),
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: return null
        return runCatching { AppJson.decodeFromString(TaskMemoryCard.serializer(), payload) }.getOrNull()
    }

    /** P2: active (non-expired) task memory cards, most recently used first; expired rows are pruned. */
    @Synchronized
    fun listTaskMemories(now: Long = System.currentTimeMillis()): List<TaskMemoryCard> {
        val db = writableDatabase
        pruneExpiredTaskMemoriesLocked(db, now)
        val out = mutableListOf<TaskMemoryCard>()
        db.rawQuery(
            "SELECT payload_json FROM task_memories WHERE expires_at = 0 OR expires_at >= ? " +
                "ORDER BY COALESCE(last_used_at, updated_at) DESC LIMIT 80",
            arrayOf(now.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val payload = c.getString(0) ?: continue
                runCatching { AppJson.decodeFromString(TaskMemoryCard.serializer(), payload) }
                    .getOrNull()
                    ?.let { out += it }
            }
        }
        return out
    }

    /** P2: upsert one memory card per normalized task key, preserving identity and usage stats. */
    @Synchronized
    fun saveTaskMemory(card: TaskMemoryCard) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            var merged = card
            db.rawQuery(
                "SELECT id, created_at, last_used_at, use_count FROM task_memories WHERE task_key = ? " +
                    "ORDER BY updated_at DESC LIMIT 1",
                arrayOf(card.taskKey),
            ).use { c ->
                if (c.moveToFirst()) {
                    merged = merged.copy(
                        id = c.getString(0),
                        createdAt = c.getLong(1),
                        lastUsedAt = if (c.isNull(2)) null else c.getLong(2),
                        useCount = c.getInt(3),
                    )
                }
            }
            pruneExpiredTaskMemoriesLocked(
                db,
                merged.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
            )
            db.delete("task_memories", "task_key = ?", arrayOf(card.taskKey))
            val values = ContentValues().apply {
                put("id", merged.id)
                put("task_key", merged.taskKey)
                put("instruction", merged.instruction)
                put("package_name", merged.packageName)
                put("payload_json", AppJson.encodeToString(TaskMemoryCard.serializer(), merged))
                put("created_at", merged.createdAt)
                put("updated_at", merged.updatedAt)
                put("last_used_at", merged.lastUsedAt)
                put("use_count", merged.useCount)
                put("expires_at", merged.expiresAt)
            }
            db.insertWithOnConflict("task_memories", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
    }

    @Synchronized
    fun touchTaskMemory(id: String, now: Long) {
        val db = writableDatabase
        val payload = db.rawQuery("SELECT payload_json FROM task_memories WHERE id = ?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: return
        val card = runCatching { AppJson.decodeFromString(TaskMemoryCard.serializer(), payload) }.getOrNull() ?: return
        val updated = card.copy(lastUsedAt = now, useCount = card.useCount + 1)
        val values = ContentValues().apply {
            put("payload_json", AppJson.encodeToString(TaskMemoryCard.serializer(), updated))
            put("last_used_at", now)
            put("use_count", updated.useCount)
        }
        db.update("task_memories", values, "id = ?", arrayOf(id))
        bump()
    }

    private fun readMetaLongLocked(db: SQLiteDatabase, key: String): Long? =
        db.rawQuery(
            "SELECT meta_value FROM app_metadata WHERE meta_key = ?",
            arrayOf(key),
        ).use { c -> if (c.moveToFirst()) parsePersistedEpoch(c.getString(0)) else null }

    @Synchronized
    fun clearAllData(): Long {
        val db = writableDatabase
        var newEpoch = 0L
        db.beginTransaction()
        try {
            listOf("tasks", "task_steps", "workflows", "workflow_versions", "runs", "run_steps", "audit_logs", "record_segments", "live_sessions", "mcp_task_aliases", "mcp_idempotency", "task_compensations", "context_state", "task_memories").forEach {
                db.delete(it, null, null)
            }
            newEpoch = (readMetaLongLocked(db, DATA_EPOCH_KEY) ?: 0L) + 1L
            val values = ContentValues().apply {
                put("meta_key", DATA_EPOCH_KEY)
                put("meta_value", newEpoch.toString())
            }
            db.insertWithOnConflict("app_metadata", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
        return newEpoch
    }

    /**
     * M16-01: persist a CANCELLED task placeholder/terminal fact together with its external MCP
     * alias in ONE SQLite transaction, then verify both facts. Existing CANCELLED rows also get
     * missing alias / cancel_reason repaired; terminal non-cancel rows are never overwritten.
     */
    @Synchronized
    fun ensureCancelledTaskFact(
        internalId: String,
        externalId: String?,
        source: String,
        instruction: String,
        finishedAt: Long,
        summary: String,
    ) {
        if (internalId.isBlank()) throw IllegalStateException("cancelled_task_id_blank")
        val db = writableDatabase
        val normalizedExternal = externalId?.trim()?.takeIf { it.isNotEmpty() && it != internalId }
        val safeSource = source.ifBlank { "cancelled_before_start" }
        db.beginTransaction()
        try {
            val existing = db.rawQuery(
                "SELECT status, cancel_reason, result_summary, finished_at FROM tasks WHERE id = ?",
                arrayOf(internalId),
            ).use { c ->
                if (!c.moveToFirst()) null else listOf(
                    c.getString(0).orEmpty(),
                    if (c.isNull(1)) null else c.getString(1),
                    if (c.isNull(2)) null else c.getString(2),
                    if (c.isNull(3)) null else c.getLong(3),
                )
            }
            if (existing == null) {
                val values = ContentValues().apply {
                    put("id", internalId)
                    put("source", if (normalizedExternal?.startsWith("t_") == true) TaskSource.MCP.wire else TaskSource.APP.wire)
                    put("instruction", instruction)
                    put("voice_transcript_json", AppJson.encodeToString(emptyList<VoiceLine>()))
                    put("status", TaskStatus.CANCELLED.wire)
                    put("cancel_reason", safeSource)
                    put("created_at", finishedAt)
                    put("started_at", finishedAt)
                    put("finished_at", finishedAt)
                    put("result_summary", summary)
                    put("handling", "ai")
                    put("pending_verify", 0)
                }
                db.insertOrThrow("tasks", null, values)
            } else {
                val status = existing[0]
                val rowCancelReason = existing[1] as String?
                val rowSummary = existing[2] as String?
                val rowFinishedAt = existing[3] as Long?
                when {
                    status == TaskStatus.CANCELLED.wire -> {
                        if (rowCancelReason.isNullOrBlank() || rowFinishedAt == null) {
                            val values = ContentValues().apply {
                                if (rowCancelReason.isNullOrBlank()) put("cancel_reason", safeSource)
                                if (rowFinishedAt == null) put("finished_at", finishedAt)
                                if (rowSummary.isNullOrBlank()) put("result_summary", summary)
                            }
                            if (values.size() > 0) db.update("tasks", values, "id = ?", arrayOf(internalId))
                        }
                    }
                    status == TaskStatus.QUEUED.wire || status == TaskStatus.RUNNING.wire ||
                        status == TaskStatus.NEEDS_USER.wire -> {
                        val values = ContentValues().apply {
                            put("status", TaskStatus.CANCELLED.wire)
                            put("cancel_reason", safeSource)
                            put("finished_at", finishedAt)
                            put("result_summary", summary)
                        }
                        db.update("tasks", values, "id = ?", arrayOf(internalId))
                    }
                    else -> throw IllegalStateException("cancelled_task_row_missing_or_not_cancelled")
                }
            }
            if (normalizedExternal != null) {
                val current = db.rawQuery(
                    "SELECT internal_id FROM mcp_task_aliases WHERE external_id = ?",
                    arrayOf(normalizedExternal),
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
                if (current != internalId) {
                    val aliasValues = ContentValues().apply {
                        put("external_id", normalizedExternal)
                        put("internal_id", internalId)
                        put("updated_at", finishedAt)
                    }
                    db.insertWithOnConflict("mcp_task_aliases", null, aliasValues, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            val verifiedStatus = db.rawQuery(
                "SELECT status FROM tasks WHERE id = ?",
                arrayOf(internalId),
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            if (verifiedStatus != TaskStatus.CANCELLED.wire) {
                throw IllegalStateException("cancelled_task_row_missing_or_not_cancelled")
            }
            if (normalizedExternal != null) {
                val verifiedAlias = db.rawQuery(
                    "SELECT internal_id FROM mcp_task_aliases WHERE external_id = ?",
                    arrayOf(normalizedExternal),
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
                if (verifiedAlias != internalId) {
                    throw IllegalStateException("cancelled_alias_missing_after_write")
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
    }

    companion object {
        private const val DATA_EPOCH_KEY = "data_clear_epoch"
    }
}
